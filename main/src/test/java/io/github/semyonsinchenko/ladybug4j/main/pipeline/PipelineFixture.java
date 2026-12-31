package io.github.semyonsinchenko.ladybug4j.main.pipeline;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.catalog.Catalog;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenBackend;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.codegen.StatementStages;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatReader;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.main.PlannerStatisticsCollector;
import io.github.semyonsinchenko.ladybug4j.main.binder.BinderFixtures;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.CanonicalRetention;
import io.github.semyonsinchenko.ladybug4j.planner.JoinOrderEnumerator;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Intersect;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalMapper;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatches;
import io.github.semyonsinchenko.ladybug4j.processor.StageBindings;
import io.github.semyonsinchenko.ladybug4j.processor.TaskScheduler;
import io.github.semyonsinchenko.ladybug4j.processor.scan.StorageView;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.processor.testing.TestConstants;
import io.github.semyonsinchenko.ladybug4j.storage.BufferManager;
import io.github.semyonsinchenko.ladybug4j.storage.CatalogReader;
import io.github.semyonsinchenko.ladybug4j.storage.DatabaseHeader;
import io.github.semyonsinchenko.ladybug4j.storage.IndexStore;
import io.github.semyonsinchenko.ladybug4j.storage.NodeTable;
import io.github.semyonsinchenko.ladybug4j.storage.PageFile;
import io.github.semyonsinchenko.ladybug4j.storage.RelGroup;
import io.github.semyonsinchenko.ladybug4j.storage.StorageMetadata;
import io.github.semyonsinchenko.ladybug4j.storage.StorageMetadataReader;
import io.github.semyonsinchenko.ladybug4j.storage.transaction.ReadOnlyTransaction;
import io.github.semyonsinchenko.ladybug4j.storage.transaction.Transaction;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The optimizer fixture database opened for pipeline execution tests: binds and optimizes queries
 * with its collected statistics, maps them, and executes physical plans with a given worker count,
 * returning typed rows and the profile. Every execution uses a fresh read-only transaction and
 * query scope and closes both, then checks the scope reported no leak.
 */
public final class PipelineFixture implements AutoCloseable {

  public final MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
  public final MemoryScope scope = MemoryScope.create("pipeline-fixture", ScopeRole.QUERY);
  public final PageFile file;
  public final BufferManager pageCache;
  public final CatalogSnapshot snapshot;
  public final Map<Long, NodeTable> nodeTables;
  public final Map<Long, RelGroup> relGroups;
  public final IndexStore indexes;
  public final PlannerStatisticsCollector collector;
  public final StorageView storage;

  /** The in-memory tables of {@link #inMemory}, or null for a native file. */
  public final InMemoryStorage memory;

  private final PlannerStatistics memoryStatistics;

  /**
   * A fixture over in-memory tables: every native field ({@link #file}, {@link #pageCache}, {@link
   * #nodeTables}, {@link #relGroups}, {@link #indexes}, {@link #collector}) is null, queries
   * optimize with {@code statistics}, and executions read the tables through their own transaction.
   */
  private PipelineFixture(InMemoryStorage memory, PlannerStatistics statistics) {
    this.file = null;
    this.pageCache = null;
    this.snapshot = memory.catalog();
    this.nodeTables = null;
    this.relGroups = null;
    this.indexes = null;
    this.collector = null;
    this.storage = memory.view();
    this.memory = memory;
    this.memoryStatistics = statistics;
  }

  /** A fixture over {@code memory} that optimizes with its exact in-memory statistics. */
  public static PipelineFixture inMemory(InMemoryStorage memory) {
    return new PipelineFixture(
        memory, io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics.of(memory));
  }

  private PlannerStatistics statistics(BoundStatement statement) {
    return memory != null ? memoryStatistics : collector.collect(statement);
  }

  private Transaction openTransaction() {
    return memory != null
        ? memory.transaction()
        : ReadOnlyTransaction.open(file.acquireQuerySnapshot());
  }

  private PipelineFixture(Path path) {
    PageFile opened = PageFile.open(path);
    BufferManager cache = null;
    try {
      cache =
          new BufferManager(opened, new MemoryManager(1L << 30, 1L << 30, Duration.ofSeconds(30)));
      byte[] pageZero;
      try (PageFile.Lease lease = opened.leaseHeaderPage()) {
        pageZero = lease.readPage(0);
      }
      DatabaseHeader header =
          DatabaseHeader.decode(FormatReader.over(pageZero, 0, DatabaseHeader.NATIVE_BYTE_WIDTH));
      CatalogSnapshot catalogSnapshot = CatalogReader.readSnapshot(opened, header);
      Catalog catalog = catalogSnapshot.catalog();
      StorageMetadata metadata = StorageMetadataReader.read(opened, header, catalog);
      Map<Long, Long> nodeRows = new LinkedHashMap<>();
      Map<Long, NodeTable> tables = new LinkedHashMap<>();
      for (StorageMetadata.NodeTableStorage table : metadata.nodeTables()) {
        CatalogEntry entry = catalog.tableEntriesById().get(table.tableId());
        tables.put(table.tableId(), NodeTable.open(entry, table, cache));
        nodeRows.put(table.tableId(), table.declaredCardinality());
      }
      Map<Long, RelGroup> groups = new LinkedHashMap<>();
      for (StorageMetadata.RelGroupStorage group : metadata.relGroups()) {
        CatalogEntry entry = catalog.tableEntriesById().get(group.groupId());
        groups.put(
            group.groupId(),
            RelGroup.open(entry, group, cache, nodeRows, catalog.tableEntriesById()));
      }
      this.indexes =
          IndexStore.open(opened.acquireReadSnapshot(), catalog, metadata, tables, governor, scope);
      this.file = opened;
      this.pageCache = cache;
      this.snapshot = catalogSnapshot;
      this.nodeTables = tables;
      this.relGroups = groups;
      this.collector =
          new PlannerStatisticsCollector(
              opened,
              catalog,
              metadata,
              tables,
              groups,
              PlannerStatisticsCollector.snapshotIdOf(header),
              governor,
              scope);
      this.storage = StorageView.of(catalog, tables, groups);
      this.memory = null;
      this.memoryStatistics = null;
    } catch (RuntimeException failure) {
      if (cache != null) {
        cache.close();
      }
      opened.close();
      throw failure;
    }
  }

  /** Any native fixture database file. */
  public static PipelineFixture open(Path path) {
    return new PipelineFixture(path);
  }

  public BoundStatement bind(String query) {
    return Binder.bind(
        BinderFixtures.parse(query),
        snapshot,
        FunctionRegistry.builtIn(),
        TestConstants.evaluator());
  }

  /** One execution's outcome: rows in result order, column types, and the profile. */
  public record Run(List<List<Object>> rows, List<LogicalTypeId> types, QueryProfile profile) {}

  public static String benchmarkQuery(int number) {
    try {
      return Files.readString(
          BinderFixtures.repositoryRoot()
              .resolve("benchmark/harness/workload/queries/q%02d.cypher".formatted(number)));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** The query bound and optimized with this database's statistics. */
  public LogicalPlan optimize(String query) {
    return optimize(query, PassSequence.nativeOrder());
  }

  /** {@code query} optimized with {@code sequence}. */
  public LogicalPlan optimize(String query, PassSequence sequence) {
    BoundStatement statement = bind(query);
    PlannerStatistics statistics = statistics(statement);
    return Optimizer.optimize(statement, Optional.of(statistics), statistics.snapshotId(), sequence)
        .plan();
  }

  /**
   * {@code query} optimized with the first statistics-free join order of its only query graph that
   * holds a worst-case optimal intersection, so a test runs an intersection whatever the cost model
   * chooses.
   */
  public LogicalPlan optimizeWithIntersection(String query) {
    BoundStatement statement = bind(query);
    PlannerStatistics statistics = statistics(statement);
    LogicalOperator graphPlan = null;
    for (LogicalOperator plan :
        JoinOrderEnumerator.enumerate(statement, new CanonicalRetention()).getFirst().plans()) {
      if (PhysicalMappingTest.find(plan, operator -> operator instanceof Intersect) != null) {
        graphPlan = plan;
        break;
      }
    }
    if (graphPlan == null) {
      throw new AssertionError("no enumerated plan of " + query + " holds an intersection");
    }
    List<LogicalOperator> forced = List.of(graphPlan);
    OptimizerRule joinOrder =
        new OptimizerRule() {
          @Override
          public String name() {
            return "JoinOrder";
          }

          @Override
          public LogicalOperator apply(LogicalOperator root, RuleContext context) {
            return Planner.assemble(context.statement(), forced).root();
          }
        };
    return Optimizer.optimize(
            statement,
            Optional.of(statistics),
            statistics.snapshotId(),
            PassSequence.nativeOrder().replace("JoinOrder", joinOrder))
        .plan();
  }

  public PhysicalPlan map(String query) {
    return PhysicalMapper.map(optimize(query), storage);
  }

  /** {@code query} optimized with {@code sequence}, then mapped. */
  public PhysicalPlan map(String query, PassSequence sequence) {
    return PhysicalMapper.map(optimize(query, sequence), storage);
  }

  /**
   * The default sequence with {@code EmptyLimitFolding} a no-op, so a limit of 0 reaches execution
   * and the operators that handle it (a top-k storing nothing, an uncapped distinct) can be tested.
   */
  public static PassSequence keepingZeroLimits() {
    return PassSequence.nativeOrder()
        .replace(
            "EmptyLimitFolding",
            new OptimizerRule() {
              @Override
              public String name() {
                return "EmptyLimitFolding";
              }

              @Override
              public LogicalOperator apply(LogicalOperator root, RuleContext context) {
                return root;
              }
            });
  }

  /** Maps a subtree rooted at a collector over the root's in-scope expressions. */
  public PhysicalPlan mapFragment(LogicalOperator root) {
    List<BoundExpression> outputs = root.schema().expressionsInScope();
    List<String> names = new ArrayList<>();
    for (BoundExpression output : outputs) {
      names.add(output.uniqueName());
    }
    return PhysicalMapper.map(root, names, outputs, storage);
  }

  public Run execute(PhysicalPlan plan, int threads) {
    return execute(plan, ExecutionOptions.withThreads(threads));
  }

  public Run execute(PhysicalPlan plan, ExecutionOptions options) {
    return execute(plan, options, governor);
  }

  /** Executes with {@code executionGovernor} as the query governor. */
  public Run execute(
      PhysicalPlan plan, ExecutionOptions options, MemoryGovernor executionGovernor) {
    try (TaskScheduler scheduler = TaskScheduler.create(options.maxThreads())) {
      return execute(plan, options, executionGovernor, scheduler);
    }
  }

  Run execute(
      PhysicalPlan plan,
      ExecutionOptions options,
      MemoryGovernor executionGovernor,
      TaskScheduler scheduler) {
    return execute(plan, options, executionGovernor, scheduler, StageBindings.NONE);
  }

  Run execute(
      PhysicalPlan plan,
      ExecutionOptions options,
      MemoryGovernor executionGovernor,
      TaskScheduler scheduler,
      StageBindings bindings) {
    try (Transaction transaction = openTransaction()) {
      MemoryScope queryScope = MemoryScope.create("query", ScopeRole.QUERY);
      ExecutionContext context =
          ExecutionContext.create(transaction, executionGovernor, queryScope, options, bindings);
      ResultBatches.Drained table;
      try {
        // The result batches are limited like the execution, so a test's small governor bounds
        // the whole query.
        table = ResultBatches.execute(scheduler, plan, context, executionGovernor.limitBytes());
      } finally {
        queryScope.close();
      }
      try (table) {
        List<LogicalTypeId> types = new ArrayList<>();
        for (int column = 0; column < table.columnCount(); column++) {
          types.add(table.columnType(column));
        }
        return new Run(rows(table), types, context.profile());
      }
    }
  }

  /** The code generation modes acceptance tests execute every plan in. */
  private final CodegenBackend eager =
      new CodegenBackend(CodegenOptions.defaults().withMode(CodegenOptions.Mode.EAGER));

  private final CodegenBackend verifying =
      new CodegenBackend(
          CodegenOptions.defaults().withMode(CodegenOptions.Mode.EAGER).withVerify(true));

  /** The region statuses of every plan run in all modes, by plan explanation. */
  public final Map<String, Map<Integer, String>> codegenStatus = new LinkedHashMap<>();

  /**
   * Executes {@code plan} on the scalar evaluators, with the vector internal-ID hash switched, with
   * eagerly generated stages, and in verification mode, and asserts that the generated runs return
   * the scalar rows and the same per-operator output and selected row counts and early completions,
   * and with one worker the same early-completion stops. Every region must be generated, evaluate
   * no expression, or report a fallback for an ineligible node or shape; a compilation failure
   * fails the test. Returns the scalar run.
   */
  public Run executeInAllModes(PhysicalPlan plan, int threads) {
    return executeInAllModes(plan, ExecutionOptions.withThreads(threads));
  }

  private static boolean completesEarly(PhysicalPlan plan) {
    for (int id = 0; id < plan.operatorCount(); id++) {
      if (plan.operator(id).type() == PhysicalOperatorType.LIMIT) {
        return true;
      }
    }
    return false;
  }

  /**
   * Whether two runs of {@code plan} agree: the same rows, or with several workers and a skip,
   * limit or top-k the same row count, since which of the rows tied at a cut's boundary are kept
   * depends on which worker gets there first; the caller checks those rows against the tie
   * contract.
   */
  private static boolean sameRows(PhysicalPlan plan, ExecutionOptions options, Run a, Run b) {
    if (options.maxThreads() > 1 && cutsRows(plan)) {
      return a.rows().size() == b.rows().size();
    }
    return sortedRows(a).equals(sortedRows(b));
  }

  /** Whether {@code plan} keeps only some of its rows: a skip, a limit or a top-k. */
  private static boolean cutsRows(PhysicalPlan plan) {
    for (int id = 0; id < plan.operatorCount(); id++) {
      PhysicalOperatorType type = plan.operator(id).type();
      if (type == PhysicalOperatorType.LIMIT
          || type == PhysicalOperatorType.SKIP
          || type == PhysicalOperatorType.TOP_K) {
        return true;
      }
    }
    return false;
  }

  /** See {@link #executeInAllModes(PhysicalPlan, int)}. */
  public Run executeInAllModes(PhysicalPlan plan, ExecutionOptions options) {
    Run scalar = execute(plan, options);
    // The vector internal-ID hash path gives the same joins switched on or off.
    Run hashed = execute(plan, options.withVectorIdHash(!options.vectorIdHash()));
    if (!sameRows(plan, options, scalar, hashed)) {
      throw new AssertionError("the vector ID hash changed the result\n" + plan.explain());
    }
    // Which worker observes an early completion, and so the stop count, varies with several
    // workers, and so does how many rows the operators below a limit produce before the stop
    // reaches them; whether a limit completes does not.
    List<QueryProfile.Metric> comparedMetrics;
    if (options.maxThreads() == 1) {
      comparedMetrics =
          List.of(
              QueryProfile.Metric.OUTPUT_ROWS,
              QueryProfile.Metric.SELECTED_ROWS,
              QueryProfile.Metric.EARLY_COMPLETIONS,
              QueryProfile.Metric.EARLY_COMPLETION_STOPS);
    } else if (completesEarly(plan)) {
      comparedMetrics = List.of(QueryProfile.Metric.EARLY_COMPLETIONS);
    } else {
      comparedMetrics =
          List.of(
              QueryProfile.Metric.OUTPUT_ROWS,
              QueryProfile.Metric.SELECTED_ROWS,
              QueryProfile.Metric.EARLY_COMPLETIONS);
    }
    for (CodegenBackend backend : List.of(eager, verifying)) {
      StatementStages stages = backend.prepare(plan);
      Map<Integer, String> status = stages.regionStatus();
      for (Map.Entry<Integer, String> region : status.entrySet()) {
        String value = region.getValue();
        if (!value.equals("GENERATED")
            && !value.equals("INELIGIBLE")
            && !value.equals("UNSUPPORTED_NODE")
            && !value.equals("EMPTY")) {
          throw new AssertionError(
              "region #" + region.getKey() + " is " + value + "\n" + stages.explain());
        }
        if (value.equals("INELIGIBLE") && stages.explain().contains("invariant violated")) {
          throw new AssertionError("a region failed to lower\n" + stages.explain());
        }
      }
      codegenStatus.put(plan.explain(), status);
      Run generated;
      try (TaskScheduler scheduler = TaskScheduler.create(options.maxThreads())) {
        generated = execute(plan, options, governor, scheduler, stages.bindingsForExecution());
      }
      if (!sameRows(plan, options, scalar, generated)) {
        throw new AssertionError(
            "generated rows differ from scalar\n" + plan.explain() + stages.explain());
      }
      for (int operator = 0; operator < plan.operatorCount(); operator++) {
        for (QueryProfile.Metric metric : comparedMetrics) {
          long expected = scalar.profile().get(metric, operator);
          long actual = generated.profile().get(metric, operator);
          if (expected != actual) {
            throw new AssertionError(
                metric
                    + " of #"
                    + operator
                    + ": scalar "
                    + expected
                    + ", generated "
                    + actual
                    + "\n"
                    + plan.explain()
                    + stages.explain());
          }
        }
      }
    }
    return scalar;
  }

  private static List<String> sortedRows(Run run) {
    List<String> rows = new ArrayList<>();
    for (List<Object> row : run.rows()) {
      rows.add(String.valueOf(row));
    }
    rows.sort(null);
    return rows;
  }

  /** One measured single-worker execution after warm-up runs on the same worker thread. */
  public record Measured(long workerBytes, long ownersAllocated, Run run) {}

  public Measured measure(PhysicalPlan plan, int warmups) {
    // Pins the default capacity: callers difference per-batch costs over batches of the default.
    return measure(
        plan,
        warmups,
        ExecutionOptions.withThreads(1).withVectorCapacity(Limits.DEFAULT_VECTOR_CAPACITY));
  }

  /** {@link #measure(PhysicalPlan, int)} with single-worker {@code options}. */
  public Measured measure(PhysicalPlan plan, int warmups, ExecutionOptions options) {
    try (TaskScheduler scheduler = TaskScheduler.create(1)) {
      for (int i = 0; i < warmups; i++) {
        execute(plan, options, governor, scheduler);
      }
      long owners = governor.metrics().snapshot().ownersAllocated();
      long before = scheduler.workerAllocatedBytes();
      Run run = execute(plan, options, governor, scheduler);
      long bytes = scheduler.workerAllocatedBytes() - before;
      return new Measured(bytes, governor.metrics().snapshot().ownersAllocated() - owners, run);
    }
  }

  /**
   * Stops a test-owned backend's adaptive compile threads; call it once the plans it prepared are
   * drained. A backend that is never closed keeps its compile threads alive for the rest of the
   * test JVM, and {@code CompileThreadLeakExtension} fails the class that leaked them.
   */
  public static void closeBackend(CodegenBackend backend) {
    if (!backend.close(Duration.ofSeconds(10))) {
      throw new AssertionError("the compile threads did not stop within 10 s");
    }
  }

  public static List<List<Object>> rows(ResultBatches.Drained table) {
    List<List<Object>> rows = new ArrayList<>();
    for (long row = 0; row < table.rowCount(); row++) {
      List<Object> values = new ArrayList<>();
      for (int column = 0; column < table.columnCount(); column++) {
        values.add(value(table, row, column));
      }
      rows.add(values);
    }
    return rows;
  }

  public static Object value(ResultBatches.Drained table, long row, int column) {
    if (table.isNull(row, column)) {
      return null;
    }
    return switch (table.columnType(column)) {
      case LIST, ARRAY, STRUCT, MAP, UNION, NODE, REL, RECURSIVE_REL -> nested(table, row, column);
      case INTERNAL_ID -> table.getInternalId(row, column);
      case STRING -> table.getString(row, column);
      case BOOL -> table.getBoolean(row, column);
      case DOUBLE, FLOAT -> table.getDouble(row, column);
      case INT128 -> table.getBigInteger(row, column);
      // The three raw fields, so a spelling difference fails.
      case INTERVAL -> {
        java.math.BigInteger words = table.getBigInteger(row, column);
        long word0 = words.longValue();
        yield new io.github.semyonsinchenko.ladybug4j.processor.testing.RowReferenceEvaluator
            .Interval(
            io.github.semyonsinchenko.ladybug4j.common.types.internal.IntervalMath.months(word0),
            io.github.semyonsinchenko.ladybug4j.common.types.internal.IntervalMath.days(word0),
            words.shiftRight(64).longValue());
      }
      // UINT128 as its unsigned value, a decimal at its scale.
      case UINT128 -> {
        java.math.BigInteger words = table.getBigInteger(row, column);
        yield words.signum() < 0 ? words.add(java.math.BigInteger.ONE.shiftLeft(128)) : words;
      }
      case DECIMAL -> {
        io.github.semyonsinchenko.ladybug4j.common.types.LogicalType type =
            table.stream().columnLogicalType(column);
        java.math.BigInteger unscaled =
            type.physicalType().width() == 16
                ? table.getBigInteger(row, column)
                : java.math.BigInteger.valueOf(table.getLong(row, column));
        yield new java.math.BigDecimal(
            unscaled,
            ((io.github.semyonsinchenko.ladybug4j.common.types.LogicalType.DecimalTypeInfo)
                    type.extraTypeInfo())
                .scale());
      }
      default -> table.getLong(row, column);
    };
  }

  /**
   * A nested value in the {@code NestedTestValues} form, read from the batch holding {@code row}.
   */
  private static Object nested(ResultBatches.Drained table, long row, int column) {
    long first = 0;
    for (io.github.semyonsinchenko.ladybug4j.processor.result.ResultBatch batch : table.batches()) {
      if (row < first + batch.rowCount()) {
        return io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues.read(
            batch.nestedView(column), (int) (row - first));
      }
      first += batch.rowCount();
    }
    throw new IndexOutOfBoundsException("row " + row);
  }

  /** Drops every unpinned page-cache frame, so the next execution reads its pages cold. */
  public void coldStart() {
    pageCache.evict(MemoryPool.PAGE_CACHE, Long.MAX_VALUE);
  }

  @Override
  public void close() {
    if (memory == null) {
      indexes.close();
      pageCache.close();
      file.close();
    }
    scope.close();
  }
}
