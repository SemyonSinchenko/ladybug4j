package io.github.semyonsinchenko.ladybug4j.main.planner;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.binder.ParameterValues;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenBackend;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.codegen.StatementStages;
import io.github.semyonsinchenko.ladybug4j.common.memory.ExecutionRegion;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.memory.SegmentLifetimeMode;
import io.github.semyonsinchenko.ladybug4j.common.spill.MemoryPlanner;
import io.github.semyonsinchenko.ladybug4j.common.spill.QueryMemoryPlan;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillManager;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillOptions;
import io.github.semyonsinchenko.ladybug4j.expression.ExecutionParameters;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.main.pipeline.PipelineFixture;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerPass;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassContext;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence;
import io.github.semyonsinchenko.ladybug4j.optimizer.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.parser.Parser;
import io.github.semyonsinchenko.ladybug4j.parser.Statement;
import io.github.semyonsinchenko.ladybug4j.parser.query.RegularQuery;
import io.github.semyonsinchenko.ladybug4j.planner.CanonicalRetention;
import io.github.semyonsinchenko.ladybug4j.planner.JoinOrderEnumerator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.ExpressionMapper;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalMapper;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatches;
import io.github.semyonsinchenko.ladybug4j.processor.StageBindings;
import io.github.semyonsinchenko.ladybug4j.processor.TaskScheduler;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.processor.testing.TestConstants;
import io.github.semyonsinchenko.ladybug4j.transaction.Transaction;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * One Cypher read over {@link InMemoryStorage}, through the stages {@code Connection.prepare}
 * chains: parse, bind, plan, optimize with the given statistics, map, code-generation preparation
 * in a given mode, and execution. Arrow export is skipped; it has its own native-backed tests. A
 * drift test keeps this chain equal to {@code Connection} on one query in every mode.
 */
public final class InMemoryQueries {

  private InMemoryQueries() {}

  /** The default sequence with the opt-in rule {@code GeneratedTopK}: top-k sinks get a stage. */
  public static PassSequence generatedTopK() {
    return io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerRules.of(
            List.of("GeneratedTopK"), List.of())
        .sequence();
  }

  /** The physical plan of {@code cypher}, mapped over the in-memory view. */
  public static PhysicalPlan map(
      InMemoryStorage storage, PlannerStatistics statistics, String cypher) {
    return map(storage, statistics, cypher, ParameterValues.empty());
  }

  /** The physical plan of {@code cypher} bound with the parameter values {@code values}. */
  public static PhysicalPlan map(
      InMemoryStorage storage,
      PlannerStatistics statistics,
      String cypher,
      ParameterValues values) {
    return map(storage, statistics, cypher, values, "UTC");
  }

  /**
   * The physical plan of {@code cypher} bound with {@code values} in the session zone {@code zone}.
   */
  public static PhysicalPlan map(
      InMemoryStorage storage,
      PlannerStatistics statistics,
      String cypher,
      ParameterValues values,
      String zone) {
    return map(storage, statistics, cypher, values, zone, PassSequence.nativeOrder());
  }

  /**
   * {@link #map(InMemoryStorage, PlannerStatistics, String, ParameterValues, String)} optimized
   * with {@code sequence}, such as a database's configured sequence.
   */
  public static PhysicalPlan map(
      InMemoryStorage storage,
      PlannerStatistics statistics,
      String cypher,
      ParameterValues values,
      String zone,
      PassSequence sequence) {
    List<Statement> statements = Parser.parseQuery(cypher);
    if (statements.size() != 1) {
      throw new IllegalArgumentException("one statement, got " + statements.size());
    }
    BoundStatement bound =
        Binder.bind(
            statements.getFirst(),
            storage.catalog(),
            FunctionRegistry.builtIn(),
            TestConstants.evaluator(),
            values,
            zone);
    LogicalPlan reference = Planner.plan(bound);
    LogicalPlan plan =
        Optimizer.optimize(
                bound, reference, Optional.of(statistics), statistics.snapshotId(), sequence)
            .plan();
    return PhysicalMapper.map(plan, storage.view());
  }

  /** The planner's reference plan of {@code cypher}, before optimization. */
  public static LogicalPlan plan(InMemoryStorage storage, String cypher) {
    List<Statement> statements = Parser.parseQuery(cypher);
    BoundStatement bound =
        Binder.bind(
            statements.getFirst(),
            storage.catalog(),
            FunctionRegistry.builtIn(),
            TestConstants.evaluator(),
            ParameterValues.empty(),
            "UTC");
    return Planner.plan(bound);
  }

  /**
   * The physical plan of {@code cypher} optimized with the first statistics-free join order of its
   * only query graph that {@code choose} accepts, such as one holding an intersection or none: a
   * test then runs a plan shape whatever the cost model prefers.
   */
  public static PhysicalPlan mapJoinOrder(
      InMemoryStorage storage,
      PlannerStatistics statistics,
      String cypher,
      Predicate<LogicalOperator> choose) {
    return mapJoinOrder(storage, statistics, cypher, choose, true);
  }

  /**
   * {@link #mapJoinOrder(InMemoryStorage, PlannerStatistics, String, Predicate)}, without semi-mask
   * SIP unless {@code sip}: a test of a join's own memory then sees no accumulate below it.
   */
  public static PhysicalPlan mapJoinOrder(
      InMemoryStorage storage,
      PlannerStatistics statistics,
      String cypher,
      Predicate<LogicalOperator> choose,
      boolean sip) {
    BoundStatement bound =
        Binder.bind(
            Parser.parseQuery(cypher).getFirst(),
            storage.catalog(),
            FunctionRegistry.builtIn(),
            TestConstants.evaluator(),
            ParameterValues.empty(),
            "UTC");
    LogicalOperator chosen = null;
    for (LogicalOperator plan :
        JoinOrderEnumerator.enumerate(bound, new CanonicalRetention()).getFirst().plans()) {
      if (choose.test(plan)) {
        chosen = plan;
        break;
      }
    }
    if (chosen == null) {
      throw new AssertionError("no enumerated join order of " + cypher + " is accepted");
    }
    List<LogicalOperator> forced = List.of(chosen);
    OptimizerPass joinOrder =
        new OptimizerPass() {
          @Override
          public String nativeName() {
            return "JoinOrder";
          }

          @Override
          public boolean isNative() {
            return false;
          }

          @Override
          public Status status() {
            return Status.IMPLEMENTED;
          }

          @Override
          public LogicalOperator apply(LogicalOperator root, PassContext context) {
            return Planner.assemble(context.statement(), forced).root();
          }
        };
    LogicalPlan plan =
        Optimizer.optimize(
                bound,
                Optional.of(statistics),
                statistics.snapshotId(),
                sip
                    ? PassSequence.nativeOrder().replace("JoinOrder", joinOrder)
                    : PassSequence.nativeOrder()
                        .replace("JoinOrder", joinOrder)
                        .replace("HashJoinSIPOptimizer", unchanged("HashJoinSIPOptimizer")))
            .plan();
    return PhysicalMapper.map(plan, storage.view());
  }

  /** A pass named {@code name} that returns its input unchanged. */
  private static OptimizerPass unchanged(String name) {
    return new OptimizerPass() {
      @Override
      public String nativeName() {
        return name;
      }

      @Override
      public boolean isNative() {
        return true;
      }

      @Override
      public Status status() {
        return Status.PLACEHOLDER;
      }

      @Override
      public LogicalOperator apply(LogicalOperator root, PassContext context) {
        return root;
      }
    };
  }

  /**
   * Executes {@code plan} under {@code spilling}, handing over the profile; every spill byte and
   * file of the query has returned afterwards.
   */
  public static List<List<Object>> executeSpilling(
      InMemoryStorage storage,
      PhysicalPlan plan,
      ExecutionOptions options,
      Spilling spilling,
      java.util.function.Consumer<QueryProfile> profile) {
    return executeSpilling(
        storage, plan, options, null, ExecutionParameters.NONE, profile, spilling);
  }

  /**
   * One execution's rows, each region's code generation status by its first operator ID after the
   * execution, the profile, whose generated and interpreted batch counts show which stages ran, the
   * mapped plan (its column names and types), and the code generation report of {@code
   * PreparedStatement.explainCodegen}.
   */
  public record Outcome(
      List<List<Object>> rows,
      Map<Integer, String> codegenStatus,
      QueryProfile profile,
      PhysicalPlan plan,
      String codegenReport) {}

  /**
   * Executes {@code cypher} with {@code options}, its stages prepared under {@code codegen} as
   * {@code Connection.prepare} does; an adaptive statement attaches its compile executor as {@code
   * Connection.execute} does.
   */
  public static Outcome execute(
      InMemoryStorage storage,
      PlannerStatistics statistics,
      String cypher,
      ExecutionOptions options,
      CodegenOptions codegen) {
    return executeRepeatedly(
            storage, statistics, cypher, ParameterValues.empty(), options, codegen, 1)
        .getFirst();
  }

  /**
   * {@link #execute(InMemoryStorage, PlannerStatistics, String, ExecutionOptions, CodegenOptions)}
   * optimized with {@code sequence}.
   */
  public static Outcome execute(
      InMemoryStorage storage,
      PlannerStatistics statistics,
      String cypher,
      ExecutionOptions options,
      CodegenOptions codegen,
      PassSequence sequence) {
    PhysicalPlan plan = map(storage, statistics, cypher, ParameterValues.empty(), "UTC", sequence);
    CodegenBackend backend = new CodegenBackend(codegen);
    Prepared statement;
    try {
      statement =
          new Prepared(storage, plan, ExecutionParameters.NONE, backend, backend.prepare(plan));
    } catch (RuntimeException | Error failure) {
      PipelineFixture.closeBackend(backend);
      throw failure;
    }
    try (statement) {
      return statement.execute(options);
    }
  }

  /**
   * Executes {@code cypher}, bound with {@code values}, {@code runs} times in a row over one
   * prepared statement, as repeated {@code Connection.execute} calls of one {@code
   * PreparedStatement} do: an adaptive or tiered statement counts its batches across the runs.
   */
  public static List<Outcome> executeRepeatedly(
      InMemoryStorage storage,
      PlannerStatistics statistics,
      String cypher,
      ParameterValues values,
      ExecutionOptions options,
      CodegenOptions codegen,
      int runs) {
    return executeRepeatedly(storage, statistics, cypher, values, "UTC", options, codegen, runs);
  }

  /**
   * {@link #executeRepeatedly}, bound in the session zone {@code zone} as {@code Connection} binds.
   */
  public static List<Outcome> executeRepeatedly(
      InMemoryStorage storage,
      PlannerStatistics statistics,
      String cypher,
      ParameterValues values,
      String zone,
      ExecutionOptions options,
      CodegenOptions codegen,
      int runs) {
    try (Prepared statement = prepare(storage, statistics, cypher, values, zone, codegen)) {
      List<Outcome> outcomes = new java.util.ArrayList<>();
      for (int run = 0; run < runs; run++) {
        outcomes.add(statement.execute(options));
      }
      return outcomes;
    }
  }

  /**
   * Prepares {@code cypher} as {@code Connection.prepare} does, with its own code generation
   * backend: the statement executes any number of times, and a test may wait for an adaptive
   * compile between executions. Closing it closes the backend.
   */
  public static Prepared prepare(
      InMemoryStorage storage,
      PlannerStatistics statistics,
      String cypher,
      ParameterValues values,
      String zone,
      CodegenOptions codegen) {
    PhysicalPlan plan = map(storage, statistics, cypher, values, zone);
    ExecutionParameters parameters =
        ExpressionMapper.executionParameters(
            ((RegularQuery) Parser.parseQuery(cypher).getFirst()).parameterNames(), values);
    CodegenBackend backend = new CodegenBackend(codegen);
    try {
      return new Prepared(storage, plan, parameters, backend, backend.prepare(plan));
    } catch (RuntimeException | Error failure) {
      PipelineFixture.closeBackend(backend);
      throw failure;
    }
  }

  /** {@link #prepare} without parameters in the UTC session zone. */
  public static Prepared prepare(
      InMemoryStorage storage,
      PlannerStatistics statistics,
      String cypher,
      CodegenOptions codegen) {
    return prepare(storage, statistics, cypher, ParameterValues.empty(), "UTC", codegen);
  }

  /**
   * The spill setup of one execution: a memory manager whose budget is the query limit plus {@code
   * headroomBytes}, a spill manager in {@code directory} with {@code quotaBytes} (0 for none), the
   * database planner over both, and a query governor of {@code limitBytes}, in the execution-region
   * mode when {@code region} is set.
   */
  public record Spilling(
      java.nio.file.Path directory,
      long limitBytes,
      long headroomBytes,
      long quotaBytes,
      boolean region,
      java.util.function.Consumer<ExecutionContext> started) {

    public Spilling(
        java.nio.file.Path directory,
        long limitBytes,
        long headroomBytes,
        long quotaBytes,
        boolean region) {
      this(directory, limitBytes, headroomBytes, quotaBytes, region, context -> {});
    }

    /** {@code limitBytes} with 64 MiB of headroom, no quota, and the execution region. */
    public static Spilling of(java.nio.file.Path directory, long limitBytes) {
      return new Spilling(directory, limitBytes, 64L << 20, 0, true);
    }

    /** This setup, handing the execution's context to {@code hook} before it starts. */
    public Spilling onStart(java.util.function.Consumer<ExecutionContext> hook) {
      return new Spilling(directory, limitBytes, headroomBytes, quotaBytes, region, hook);
    }
  }

  /**
   * Executes {@code cypher} as {@link #execute(InMemoryStorage, PlannerStatistics, String,
   * ExecutionOptions, CodegenOptions)} does, under {@code spilling}. After the execution, every
   * spill byte, file and native byte of the query has returned.
   */
  public static Outcome executeSpilling(
      InMemoryStorage storage,
      PlannerStatistics statistics,
      String cypher,
      ExecutionOptions options,
      CodegenOptions codegen,
      Spilling spilling) {
    try (Prepared statement =
        prepare(storage, statistics, cypher, ParameterValues.empty(), "UTC", codegen)) {
      return statement.execute(options, spilling);
    }
  }

  /** One prepared in-memory statement and the code generation backend its stages belong to. */
  public static final class Prepared implements AutoCloseable {
    private final InMemoryStorage storage;
    private final PhysicalPlan plan;
    private final ExecutionParameters parameters;
    private final CodegenBackend backend;
    private final StatementStages stages;

    private Prepared(
        InMemoryStorage storage,
        PhysicalPlan plan,
        ExecutionParameters parameters,
        CodegenBackend backend,
        StatementStages stages) {
      this.storage = storage;
      this.plan = plan;
      this.parameters = parameters;
      this.backend = backend;
      this.stages = stages;
    }

    public PhysicalPlan plan() {
      return plan;
    }

    /** Each region's current status, as {@code PreparedStatement.codegenStatus} reports it. */
    public Map<Integer, String> codegenStatus() {
      return stages.regionStatus();
    }

    /** The current report, as {@code PreparedStatement.explainCodegen} returns it. */
    public String codegenReport() {
      return stages.explain();
    }

    /** One execution with {@code options}. */
    public Outcome execute(ExecutionOptions options) {
      return execute(options, null);
    }

    /** One execution with {@code options} under {@code spilling}, or without spilling for null. */
    public Outcome execute(ExecutionOptions options, Spilling spilling) {
      QueryProfile[] profile = new QueryProfile[1];
      List<List<Object>> rows =
          spilling == null
              ? InMemoryQueries.execute(
                  storage, plan, options, stages, parameters, done -> profile[0] = done)
              : InMemoryQueries.executeSpilling(
                  storage, plan, options, stages, parameters, done -> profile[0] = done, spilling);
      return new Outcome(rows, stages.regionStatus(), profile[0], plan, stages.explain());
    }

    @Override
    public void close() {
      PipelineFixture.closeBackend(backend);
    }
  }

  /** Executes {@code cypher} with one worker and returns its rows as Java values. */
  public static List<List<Object>> execute(
      InMemoryStorage storage, PlannerStatistics statistics, String cypher) {
    return execute(storage, map(storage, statistics, cypher), ExecutionOptions.withThreads(1));
  }

  /** Executes {@code plan} and returns its rows, in the value forms of {@link PipelineFixture}. */
  public static List<List<Object>> execute(
      InMemoryStorage storage, PhysicalPlan plan, ExecutionOptions options) {
    return execute(storage, plan, options, profile -> {});
  }

  /**
   * {@link #execute(InMemoryStorage, PhysicalPlan, ExecutionOptions)}, handing over the profile.
   */
  public static List<List<Object>> execute(
      InMemoryStorage storage,
      PhysicalPlan plan,
      ExecutionOptions options,
      java.util.function.Consumer<QueryProfile> profile) {
    return execute(storage, plan, options, null, ExecutionParameters.NONE, profile);
  }

  /**
   * {@link #execute(InMemoryStorage, PhysicalPlan, ExecutionOptions, java.util.function.Consumer)}
   * under a query memory limit of {@code limitBytes}.
   */
  public static List<List<Object>> executeWithLimit(
      InMemoryStorage storage,
      PhysicalPlan plan,
      ExecutionOptions options,
      long limitBytes,
      java.util.function.Consumer<QueryProfile> profile) {
    return execute(storage, plan, options, null, ExecutionParameters.NONE, profile, limitBytes);
  }

  private static List<List<Object>> execute(
      InMemoryStorage storage,
      PhysicalPlan plan,
      ExecutionOptions options,
      StatementStages stages,
      ExecutionParameters parameters,
      java.util.function.Consumer<QueryProfile> profile) {
    return execute(storage, plan, options, stages, parameters, profile, 1L << 30);
  }

  private static List<List<Object>> executeSpilling(
      InMemoryStorage storage,
      PhysicalPlan plan,
      ExecutionOptions options,
      StatementStages stages,
      ExecutionParameters parameters,
      java.util.function.Consumer<QueryProfile> profile,
      Spilling spilling) {
    long limit = spilling.limitBytes();
    MemoryManager manager =
        new MemoryManager(
            limit + spilling.headroomBytes(), limit, java.time.Duration.ofSeconds(10));
    SpillManager spill =
        SpillManager.open(new SpillOptions(spilling.directory(), spilling.quotaBytes()));
    Throwable primary = null;
    try {
      MemoryPlanner planner = new MemoryPlanner(manager, spill, MemoryPlanner.Settings.defaults());
      MemoryGovernor governor =
          MemoryGovernor.child(
              manager,
              MemoryPool.EXECUTION,
              "spilling query",
              limit,
              0,
              new MemoryMetrics(),
              spilling.region() ? SegmentLifetimeMode.EXECUTION_REGION : SegmentLifetimeMode.OWNER,
              spilling.region() ? ExecutionRegion.Settings.defaults(limit) : null);
      QueryMemoryPlan memoryPlan = planner.openQuery(governor, 1);
      try (TaskScheduler scheduler = TaskScheduler.create(options.maxThreads());
          Transaction transaction = storage.transaction()) {
        MemoryScope scope = MemoryScope.create("in-memory query", ScopeRole.QUERY);
        StageBindings bindings =
            stages == null ? StageBindings.NONE : stages.bindingsForExecution();
        ExecutionContext context =
            ExecutionContext.create(transaction, governor, scope, options, bindings, 0, parameters);
        context.useMemoryPlan(memoryPlan);
        spilling.started().accept(context);
        if (stages != null) {
          stages.attachExecutor(context);
        }
        ResultBatches.Drained table;
        try {
          table = ResultBatches.execute(scheduler, plan, context);
        } finally {
          try {
            scope.close();
          } finally {
            memoryPlan.close();
          }
        }
        try (table) {
          profile.accept(context.profile());
          return PipelineFixture.rows(table);
        }
      } finally {
        memoryPlan.close();
        governor.close();
      }
    } catch (RuntimeException | Error failure) {
      primary = failure;
      throw failure;
    } finally {
      long left = spill.usedBytes();
      spill.close();
      if (left != 0) {
        // Never hide the query's own failure behind the files it left.
        AssertionError leftover = new AssertionError("spill bytes left after the query: " + left);
        if (primary == null) {
          throw leftover;
        }
        primary.addSuppressed(leftover);
      }
    }
  }

  private static List<List<Object>> execute(
      InMemoryStorage storage,
      PhysicalPlan plan,
      ExecutionOptions options,
      StatementStages stages,
      ExecutionParameters parameters,
      java.util.function.Consumer<QueryProfile> profile,
      long limitBytes) {
    MemoryGovernor governor = new MemoryGovernor(limitBytes, new MemoryMetrics());
    try (TaskScheduler scheduler = TaskScheduler.create(options.maxThreads());
        Transaction transaction = storage.transaction()) {
      MemoryScope scope = MemoryScope.create("in-memory query", ScopeRole.QUERY);
      StageBindings bindings = stages == null ? StageBindings.NONE : stages.bindingsForExecution();
      ExecutionContext context =
          ExecutionContext.create(transaction, governor, scope, options, bindings, 0, parameters);
      if (stages != null) {
        stages.attachExecutor(context);
      }
      ResultBatches.Drained table;
      try {
        table = ResultBatches.execute(scheduler, plan, context);
      } finally {
        scope.close();
      }
      try (table) {
        profile.accept(context.profile());
        return PipelineFixture.rows(table);
      }
    } finally {
      governor.close();
    }
  }
}
