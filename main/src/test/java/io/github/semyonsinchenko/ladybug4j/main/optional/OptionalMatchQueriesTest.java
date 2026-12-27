package io.github.semyonsinchenko.ladybug4j.main.optional;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenBackend;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.codegen.StatementStages;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.main.pipeline.PipelineFixture;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.Pipeline;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatches;
import io.github.semyonsinchenko.ladybug4j.processor.TaskScheduler;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.processor.testing.QuiescentFile;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import io.github.semyonsinchenko.ladybug4j.storage.transaction.Transaction;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * {@code OPTIONAL MATCH} over an in-memory graph returns hand-derived results with 1 and 3 workers
 * in interpreted, eager and adaptive execution.
 *
 * <p>Graph: {@code N} persons {@code P(id, grp = id % 4)}; person {@code i} knows {@code i + 1}
 * (mod {@code N}) unless {@code i % 3 == 2}, and studies at organisation {@code i % 2} of {@code
 * O(id, name = "o" + id)} when {@code i % 3 == 0}. {@code N} is a multiple of 6, so the pattern
 * wraps around evenly.
 */
@Timeout(300)
class OptionalMatchQueriesTest {

  private static final int N = 3000;
  private static final List<CodegenOptions.Mode> MODES =
      List.of(
          CodegenOptions.Mode.INTERPRETED, CodegenOptions.Mode.EAGER, CodegenOptions.Mode.ADAPTIVE);

  private static InMemoryTables tables;
  private static InMemoryStorage storage;

  @BeforeAll
  static void createTables() {
    CatalogSnapshot catalog =
        new TestCatalog()
            .node(
                "P",
                "id",
                property("id", LogicalTypeId.INT64),
                property("grp", LogicalTypeId.INT64))
            .node(
                "O",
                "id",
                property("id", LogicalTypeId.INT64),
                property("name", LogicalTypeId.STRING))
            .rel("K", "P", "P")
            .rel("S", "P", "O")
            .build();
    InMemoryTables.Builder builder = InMemoryTables.builder(catalog);
    Object[] ids = new Object[N];
    Object[] groups = new Object[N];
    for (int i = 0; i < N; i++) {
      ids[i] = (long) i;
      groups[i] = (long) (i % 4);
    }
    builder.column("P", "id", ids).column("P", "grp", groups);
    builder.column("O", "id", 0L, 1L).column("O", "name", "o0", "o1");
    for (int i = 0; i < N; i++) {
      if (i % 3 != 2) {
        builder.edge("K", i, (i + 1) % N);
      }
      if (i % 3 == 0) {
        builder.edge("S", i, i % 2);
      }
    }
    tables = builder.build();
    storage = InMemoryStorage.of(tables);
  }

  @AfterAll
  static void closeTables() {
    tables.close();
  }

  static PhysicalPlan map(String query) {
    return InMemoryQueries.map(storage, InMemoryStatistics.of(storage), query);
  }

  /** Rows of {@code query} in {@code mode} with {@code threads} workers. */
  static List<List<Object>> run(String query, CodegenOptions.Mode mode, int threads) {
    return run(map(query), query, mode, threads, profile -> {});
  }

  /**
   * Rows of {@code plan} in {@code mode} with {@code threads} workers; {@code profile} receives the
   * execution's profile.
   */
  static List<List<Object>> run(
      PhysicalPlan plan,
      String query,
      CodegenOptions.Mode mode,
      int threads,
      Consumer<QueryProfile> profile) {
    CodegenBackend backend =
        new CodegenBackend(
            CodegenOptions.defaults()
                .withMode(mode)
                .withAdaptiveTimeBudget(java.time.Duration.ZERO));
    try {
      StatementStages stages = backend.prepare(plan);
      MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
      try (TaskScheduler scheduler = TaskScheduler.create(threads);
          Transaction transaction = storage.transaction()) {
        MemoryScope scope = MemoryScope.create("optional queries", ScopeRole.QUERY);
        ExecutionContext context =
            ExecutionContext.create(
                transaction,
                governor,
                scope,
                ExecutionOptions.withThreads(threads),
                stages.bindingsForExecution());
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
        assertEquals(0, governor.outstandingBytes(), query);
        governor.close();
      }
    } finally {
      PipelineFixture.closeBackend(backend);
    }
  }

  /** The pipelines of a correlated expressions-scan optional leg, found by structure. */
  record LegPipelines(
      Pipeline collector, Pipeline expressions, Pipeline leftBuild, Pipeline probe) {}

  /**
   * The leg of {@code plan}: the pipeline ending in the outer accumulate's collector, the two
   * pipelines starting at a scan of its table (the one ending at the plan root is the left join's
   * probe pipeline, the other the build pipeline starting at the expressions scan), and the
   * pipeline ending in the build sink of the probe pipeline's left join.
   */
  static LegPipelines legPipelines(PhysicalPlan plan) {
    String explain = plan.explain();
    List<Pipeline> collectors =
        plan.pipelines().stream()
            .filter(
                p ->
                    p.sink().type() == PhysicalOperatorType.RESULT_COLLECTOR
                        && p.sink() != plan.root())
            .toList();
    assertEquals(1, collectors.size(), explain);
    Pipeline collector = collectors.getFirst();
    List<Pipeline> readers =
        plan.pipelines().stream()
            .filter(
                p ->
                    p.source().type() == PhysicalOperatorType.TABLE_FUNCTION_CALL
                        && p.source().children().getFirst() == collector.sink())
            .toList();
    assertEquals(2, readers.size(), explain);
    Pipeline probe =
        readers.stream().filter(p -> p.sink() == plan.root()).findFirst().orElseThrow();
    Pipeline expressions =
        readers.stream().filter(p -> p != probe).findFirst().orElseThrow(AssertionError::new);
    List<PhysicalOperator> leftProbes =
        probe.operators().stream()
            .filter(
                o ->
                    o.type() == PhysicalOperatorType.HASH_JOIN_PROBE
                        && o.describe().contains("join=LEFT"))
            .toList();
    assertEquals(1, leftProbes.size(), explain);
    PhysicalOperator leftBuildSink = leftProbes.getFirst().children().get(1);
    assertEquals(PhysicalOperatorType.HASH_JOIN_BUILD, leftBuildSink.type(), explain);
    Pipeline leftBuild =
        plan.pipelines().stream()
            .filter(p -> p.sink() == leftBuildSink)
            .findFirst()
            .orElseThrow(() -> new AssertionError(explain));
    return new LegPipelines(collector, expressions, leftBuild, probe);
  }

  /** Whether {@code pipeline} depends on {@code dependency}, directly or transitively. */
  static boolean dependsOn(Pipeline pipeline, Pipeline dependency) {
    for (Pipeline direct : pipeline.dependencies()) {
      if (direct == dependency || dependsOn(direct, dependency)) {
        return true;
      }
    }
    return false;
  }

  /** Every tier and worker count returns {@code expected} as a multiset of rendered rows. */
  static void assertRows(String query, List<String> expected) {
    List<String> sortedExpected = new ArrayList<>(expected);
    sortedExpected.sort(null);
    for (CodegenOptions.Mode mode : MODES) {
      for (int threads : new int[] {1, 3}) {
        List<String> actual = new ArrayList<>();
        for (List<Object> row : run(query, mode, threads)) {
          actual.add(row.toString());
        }
        actual.sort(null);
        assertEquals(sortedExpected, actual, mode + ", " + threads + " workers: " + query);
      }
    }
  }

  static String row(Object... values) {
    return Arrays.asList(values).toString();
  }

  private static Long knows(int i) {
    return i % 3 == 2 ? null : (long) ((i + 1) % N);
  }

  @Test
  void firstClauseOptionalMatchFindsNothing() {
    assertRows(
        "OPTIONAL MATCH (a:P) WHERE a.id < 0 RETURN COUNT(*), COUNT(a.id)", List.of(row(1L, 0L)));
  }

  @Test
  void firstClauseOptionalMatchFindsRows() {
    assertRows(
        "OPTIONAL MATCH (a:P) WHERE a.id < 3 RETURN a.id", List.of(row(0L), row(1L), row(2L)));
  }

  @Test
  void correlatedLegNullExtends() {
    String query = "MATCH (a:P) OPTIONAL MATCH (a)-[:K]->(b:P) RETURN a.id, b.id";
    PhysicalPlan plan = map(query);
    assertTrue(plan.explain().contains("join=LEFT"), plan.explain());
    List<String> expected = new ArrayList<>();
    for (int i = 0; i < N; i++) {
      expected.add(row((long) i, knows(i)));
    }
    assertRows(query, expected);
  }

  /**
   * Scenario "Correlated optional leg order", on the mapped dependency edges. The build pipeline
   * starting at the expressions scan depends directly on the pipeline ending in the outer
   * accumulate's collector, and ends in the distinct over the outer node IDs; the left join's build
   * sink ends a later pipeline (the distinct's scan probing the leg's inner join), which depends on
   * the expressions-scan pipeline. The probe pipeline starting at the accumulate's scan depends
   * directly on the collector pipeline and on the left join's build pipeline, and so transitively
   * on the expressions-scan pipeline: the mapper memoizes each sink's pipeline draft, so it adds no
   * direct edge to a pipeline that a direct dependency already orders.
   */
  @Test
  void correlatedOptionalLegOrder() {
    PhysicalPlan plan = map(CORRELATED);
    String explain = plan.explain();
    LegPipelines leg = legPipelines(plan);
    assertTrue(leg.expressions().dependencies().contains(leg.collector()), explain);
    assertEquals(PhysicalOperatorType.AGGREGATE, leg.expressions().sink().type(), explain);
    assertTrue(dependsOn(leg.leftBuild(), leg.expressions()), explain);
    assertTrue(leg.probe().dependencies().contains(leg.collector()), explain);
    assertTrue(leg.probe().dependencies().contains(leg.leftBuild()), explain);
    assertTrue(dependsOn(leg.probe(), leg.expressions()), explain);
    assertTrue(!dependsOn(leg.collector(), leg.expressions()), explain);
    assertTrue(!dependsOn(leg.expressions(), leg.probe()), explain);
    // Every pipeline runs after the pipelines it depends on.
    for (Pipeline pipeline : plan.pipelines()) {
      for (Pipeline dependency : pipeline.dependencies()) {
        assertTrue(
            plan.pipelines().indexOf(dependency) < plan.pipelines().indexOf(pipeline), explain);
      }
    }
  }

  /**
   * Scenario "Build side sees every outer value": over exactly 2,500 outer nodes, the expressions
   * scan emits every accumulated tuple once and the distinct above it holds each outer node ID
   * once, in every tier with 1 and 3 workers.
   */
  @Test
  void buildSideSeesEveryOuterValue() {
    int outer = 2500;
    String query =
        "MATCH (a:P) WHERE a.id < " + outer + " OPTIONAL MATCH (a)-[:K]->(b:P) RETURN a.id, b.id";
    PhysicalPlan plan = map(query);
    String explain = plan.explain();
    LegPipelines leg = legPipelines(plan);
    int expressionsScan = leg.expressions().source().id();
    int distinct = leg.expressions().sink().id();
    List<PhysicalOperator> distinctScans =
        plan.pipelines().stream()
            .map(Pipeline::source)
            .filter(o -> o.children().size() == 1 && o.children().getFirst().id() == distinct)
            .toList();
    assertEquals(1, distinctScans.size(), explain);
    int distinctScan = distinctScans.getFirst().id();
    List<String> expected = new ArrayList<>();
    for (int i = 0; i < outer; i++) {
      expected.add(row((long) i, knows(i)));
    }
    expected.sort(null);
    for (CodegenOptions.Mode mode : MODES) {
      for (int threads : new int[] {1, 3}) {
        String label = mode + ", " + threads + " workers";
        QueryProfile[] profile = new QueryProfile[1];
        List<String> actual = new ArrayList<>();
        for (List<Object> row : run(plan, query, mode, threads, p -> profile[0] = p)) {
          actual.add(row.toString());
        }
        actual.sort(null);
        assertEquals(expected, actual, label);
        assertEquals(
            outer,
            profile[0].get(QueryProfile.Metric.OUTPUT_ROWS, expressionsScan),
            label + ": the expressions scan emits every accumulated tuple once");
        assertEquals(
            outer,
            profile[0].get(QueryProfile.Metric.AGGREGATE_INPUT_ROWS, distinct),
            label + ": the distinct consumes every emitted tuple");
        assertEquals(
            outer,
            profile[0].get(QueryProfile.Metric.AGGREGATE_GROUPS, distinctScan),
            label + ": the distinct holds each outer node ID once");
      }
    }
  }

  @Test
  void whereInsideTheLeg() {
    List<String> expected = new ArrayList<>();
    for (int i = 0; i < N; i++) {
      Long b = knows(i);
      expected.add(row((long) i, b != null && b % 4 == 1 ? b : null));
    }
    assertRows(
        "MATCH (a:P) OPTIONAL MATCH (a)-[:K]->(b:P) WHERE b.grp = 1 RETURN a.id, b.id", expected);
  }

  @Test
  void unnestedLeg() {
    List<String> expected = new ArrayList<>();
    for (int i = 0; i < N; i++) {
      expected.add(row((long) i, i == 6 ? 7L : null));
    }
    assertRows(
        "MATCH (a:P) OPTIONAL MATCH (a)-[:K]->(b:P) WHERE a.id = 6 RETURN a.id, b.id", expected);
  }

  @Test
  void chainedLegs() {
    List<String> expected = new ArrayList<>();
    for (int i = 0; i < N; i++) {
      Long b = knows(i);
      Long c = b == null ? null : knows(b.intValue());
      expected.add(row((long) i, b, c));
    }
    assertRows(
        "MATCH (a:P) OPTIONAL MATCH (a)-[:K]->(b:P) OPTIONAL MATCH (b)-[:K]->(c:P) RETURN a.id,"
            + " b.id, c.id",
        expected);
  }

  /**
   * A correlated leg's distinct keeps the null group of a null-extended outer node null. Writing
   * its key as a valid internal ID once made it node offset 0, so the outer row whose node is
   * person 0 (here {@code a = 1}) matched twice.
   */
  @Test
  void chainedLegsKeepTheNullGroupNull() {
    List<String> expected = new ArrayList<>();
    for (int i = 0; i < N; i++) {
      int predecessor = (i - 1 + N) % N;
      Long b = predecessor % 3 == 2 ? null : (long) predecessor;
      Long o = b != null && b % 3 == 0 ? b % 2 : null;
      expected.add(row((long) i, b, o));
    }
    assertRows(
        "MATCH (a:P) OPTIONAL MATCH (a)<-[:K]-(b:P) OPTIONAL MATCH (b)-[:S]->(o:O) RETURN a.id,"
            + " b.id, o.id",
        expected);
  }

  @Test
  void matchOverAnOptionalVariable() {
    List<String> expected = new ArrayList<>();
    for (int i = 0; i < N; i++) {
      Long b = knows(i);
      Long c = b == null ? null : knows(b.intValue());
      if (c != null) {
        expected.add(row((long) i, c));
      }
    }
    assertRows(
        "MATCH (a:P) OPTIONAL MATCH (a)-[:K]->(b:P) MATCH (b)-[:K]->(c:P) RETURN a.id, c.id",
        expected);
  }

  @Test
  void aggregateOverNullExtendedRows() {
    long matched = 0;
    for (int i = 0; i < N; i++) {
      matched += knows(i) == null ? 0 : 1;
    }
    assertRows(
        "MATCH (a:P) OPTIONAL MATCH (a)-[:K]->(b:P) RETURN COUNT(*), COUNT(b.id)",
        List.of(row((long) N, matched)));
  }

  @Test
  void withBetweenLegs() {
    List<String> expected = new ArrayList<>();
    for (int i = 0; i < N; i++) {
      Long b = knows(i);
      String name = b != null && b % 3 == 0 ? "o" + (b % 2) : null;
      expected.add(row((long) i, name));
    }
    assertRows(
        "MATCH (a:P) OPTIONAL MATCH (a)-[:K]->(b:P) WITH a, b OPTIONAL MATCH (b)-[:S]->(o:O)"
            + " RETURN a.id, o.name",
        expected);
  }

  @Test
  void nullNodeValues() {
    for (CodegenOptions.Mode mode : MODES) {
      for (int threads : new int[] {1, 3}) {
        String label = mode + ", " + threads + " workers";
        List<List<Object>> rows =
            run(
                "MATCH (a:P) WHERE a.id < 2 OPTIONAL MATCH (a)-[:S]->(o:O) RETURN a.id, o",
                mode,
                threads);
        assertEquals(2, rows.size(), label);
        for (List<Object> row : rows) {
          if (row.get(0).equals(1L)) {
            assertNull(row.get(1), label + ": a null-extended node value is null as a whole");
          } else {
            assertTrue(row.get(1) != null, label + ": " + rows);
          }
        }
      }
    }
  }

  private static final String CORRELATED =
      "MATCH (a:P) OPTIONAL MATCH (a)-[:K]->(b:P) RETURN a.id, b.id";

  /**
   * Scenario "Cancel in a correlated optional leg": a cancellation, a memory denial, and an
   * evaluation error while the leg's build side scans the outer accumulate's table. Each fails the
   * query with its diagnostic and leaves native bytes, owners and leases at their baseline.
   *
   * <p>The cancellation and the denial are aimed at the build pipeline starting at the expressions
   * scan through memory (see {@link #expressionsPipelineThreshold}): the budget or limit lies above
   * the peak of every pipeline before the expressions-scan pipeline and below that pipeline's own
   * peak, which adds the distinct's table over the outer node IDs. The leg filters b, so the leg's
   * inner build, which runs first, stays small. Under the budget the expressions-scan pipeline
   * waits for memory, the test cancels while it waits, and the cancellation names that pipeline;
   * under the limit it is denied there. The evaluation error comes from the leg's {@code WHERE},
   * which the build side evaluates.
   */
  @Test
  void cancelInACorrelatedOptionalLeg() throws Exception {
    PhysicalPlan plan = map(MEMORY_LEG);
    Pipeline expressions = legPipelines(plan).expressions();
    for (int threads : new int[] {1, 3}) {
      long threshold = expressionsPipelineThreshold(plan, expressions, threads);
      String label = threads + " workers, budget " + threshold;
      MemoryManager budget = new MemoryManager(threshold, Long.MAX_VALUE, Duration.ofSeconds(60));
      MemoryGovernor governor =
          MemoryGovernor.child(
              budget, MemoryPool.EXECUTION, "optional cancel", 1L << 30, 0, new MemoryMetrics());
      try (TaskScheduler scheduler = TaskScheduler.create(threads);
          Transaction transaction = storage.transaction()) {
        MemoryScope scope = MemoryScope.create("optional cancel", ScopeRole.QUERY);
        try {
          ExecutionContext context =
              ExecutionContext.create(
                  transaction, governor, scope, ExecutionOptions.withThreads(threads));
          CompletableFuture<Throwable> outcome =
              CompletableFuture.supplyAsync(
                  () -> {
                    try {
                      ResultBatches.execute(scheduler, plan, context).close();
                      return null;
                    } catch (RuntimeException failure) {
                      return failure;
                    }
                  });
          long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
          while (budget.status().pool(MemoryPool.EXECUTION).waitCount() == 0) {
            if (outcome.isDone()) {
              throw new AssertionError(
                  label + ": the query ended without waiting for memory", outcome.get());
            }
            assertTrue(System.nanoTime() < deadline, label + ": no reservation started waiting");
            Thread.sleep(2);
          }
          context.cancel();
          Throwable failure = outcome.get(30, TimeUnit.SECONDS);
          QueryExecutionException cancelled =
              assertInstanceOf(QueryExecutionException.class, failure, label);
          assertEquals(QueryExecutionException.CANCELLED, cancelled.diagnosticId(), label);
          assertEquals(
              expressions.id(),
              cancelled.pipelineId(),
              label + ": cancelled in the expressions-scan pipeline: " + cancelled.getMessage());
        } finally {
          scope.close();
        }
      }
      assertBaseline(governor, label + ", cancelled");
      assertEquals(List.of(), budget.close(), label + ": no holder keeps budget bytes");
    }
    for (int threads : new int[] {1, 3}) {
      long threshold = expressionsPipelineThreshold(plan, expressions, threads);
      String label = threads + " workers, limit " + threshold;
      MemoryGovernor governor = new MemoryGovernor(threshold, new MemoryMetrics());
      try (TaskScheduler scheduler = TaskScheduler.create(threads);
          Transaction transaction = storage.transaction()) {
        MemoryScope scope = MemoryScope.create("optional denial", ScopeRole.QUERY);
        try {
          ExecutionContext context =
              ExecutionContext.create(
                  transaction, governor, scope, ExecutionOptions.withThreads(threads));
          QueryExecutionException failure =
              assertThrows(
                  QueryExecutionException.class,
                  () -> ResultBatches.execute(scheduler, plan, context).close(),
                  label);
          assertEquals(QueryExecutionException.MEMORY_LIMIT, failure.diagnosticId(), label);
          assertEquals(
              expressions.id(),
              failure.pipelineId(),
              label + ": denied in the expressions-scan pipeline: " + failure.getMessage());
        } finally {
          scope.close();
        }
      }
      assertBaseline(governor, label + ", memory denied");
    }
    // The predicate reads the outer node's ID, which only the expressions scan provides on the
    // build side, so it runs after the leg's inner join and not in the scan of b. Every b there
    // has an ID of at least 1 and the first failing b.id is above 2, so the message does not
    // depend on which row fails first.
    String failing =
        "MATCH (a:P) OPTIONAL MATCH (a)-[:K]->(b:P) WHERE list_extract([1, 2], b.id) ="
            + " size([ID(a)]) RETURN a.id";
    PhysicalPlan failingPlan = map(failing);
    LegPipelines failingLeg = legPipelines(failingPlan);
    for (int threads : new int[] {1, 3}) {
      MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
      try (TaskScheduler scheduler = TaskScheduler.create(threads);
          Transaction transaction = storage.transaction()) {
        MemoryScope scope = MemoryScope.create("optional error", ScopeRole.QUERY);
        try {
          ExecutionContext context =
              ExecutionContext.create(
                  transaction, governor, scope, ExecutionOptions.withThreads(threads));
          QueryExecutionException failure =
              assertThrows(
                  QueryExecutionException.class,
                  () -> ResultBatches.execute(scheduler, failingPlan, context).close());
          assertTrue(hasMessage(failure, "is out of range"), String.valueOf(failure));
          Pipeline failed =
              failingPlan.pipelines().stream()
                  .filter(p -> p.id() == failure.pipelineId())
                  .findFirst()
                  .orElseThrow(() -> new AssertionError(failure));
          assertTrue(
              failed != failingLeg.probe()
                  && (failed == failingLeg.expressions()
                      || dependsOn(failed, failingLeg.expressions())),
              "failed in the leg's build side, downstream of the expressions scan: "
                  + failure.getMessage()
                  + "\n"
                  + failingPlan.explain());
        } finally {
          scope.close();
        }
      }
      assertBaseline(governor, threads + " workers, evaluation error");
    }
  }

  /** A correlated leg whose inner build is small, for the memory-aimed cases. */
  private static final String MEMORY_LEG =
      "MATCH (a:P) OPTIONAL MATCH (a)-[:K]->(b:P) WHERE b.id < 30 RETURN a.id, b.id";

  /**
   * A memory bound above the peak of every pipeline that runs before {@code expressions} and below
   * the peak of {@code expressions}, from unconstrained calibration runs: the highest earlier peak
   * in five runs with {@code threads} workers, plus half of what the expressions-scan pipeline adds
   * with one worker. With one worker the peaks do not vary; with more, the expressions-scan
   * pipeline holds one distinct table per worker that took a morsel, so one worker's increment is
   * the least it adds. That increment must be large, or the bound could not aim at that pipeline.
   */
  private static long expressionsPipelineThreshold(
      PhysicalPlan plan, Pipeline expressions, int threads) {
    long increment = expressionsPeak(plan, expressions, 1) - earlierPeak(plan, expressions, 1);
    assertTrue(
        increment >= 256 * 1024,
        "with one worker the expressions-scan pipeline adds only " + increment + " bytes");
    long before = 0;
    for (int round = 0; round < 5; round++) {
      before = Math.max(before, earlierPeak(plan, expressions, threads));
    }
    return before + increment / 2;
  }

  private static QueryProfile calibrationProfile(PhysicalPlan plan, int threads) {
    QueryProfile[] profile = new QueryProfile[1];
    run(plan, MEMORY_LEG, CodegenOptions.Mode.INTERPRETED, threads, p -> profile[0] = p);
    return profile[0];
  }

  private static long expressionsPeak(PhysicalPlan plan, Pipeline expressions, int threads) {
    return calibrationProfile(plan, threads).pipelineMemoryHighWater(expressions.id());
  }

  /** The highest peak of the pipelines that run before {@code expressions}, in one run. */
  private static long earlierPeak(PhysicalPlan plan, Pipeline expressions, int threads) {
    QueryProfile profile = calibrationProfile(plan, threads);
    long peak = 0;
    for (Pipeline pipeline : plan.pipelines().subList(0, plan.pipelines().indexOf(expressions))) {
      peak = Math.max(peak, profile.pipelineMemoryHighWater(pipeline.id()));
    }
    return peak;
  }

  private static boolean hasMessage(Throwable failure, String text) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (String.valueOf(cause.getMessage()).contains(text)) {
        return true;
      }
      if (cause.getCause() == cause) {
        break;
      }
    }
    return false;
  }

  private static void assertBaseline(MemoryGovernor governor, String label) {
    assertEquals(0, governor.outstandingBytes(), label + ": native bytes at baseline");
    MemoryMetrics.Snapshot snapshot = governor.metrics().snapshot();
    assertEquals(0, snapshot.ownersOutstanding(), label + ": owners released");
    assertEquals(0, snapshot.leasesOutstanding(), label + ": leases released");
    governor.close();
  }

  /**
   * Executes {@code query} as {@link #run} does, expecting mapping to reject it with {@code
   * diagnostic}: the query's governor holds no reservation, owner or lease afterwards, and no read
   * snapshot of the transactions' file was acquired. The planner statistics are collected first:
   * collecting them reads the in-memory tables under a snapshot of their own.
   */
  private static UnsupportedFeatureException assertRejectedBeforeSideEffects(
      String query, String diagnostic) {
    PlannerStatistics statistics = InMemoryStatistics.of(storage);
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    long snapshots = QuiescentFile.file().snapshotChecks();
    UnsupportedFeatureException failure;
    try (TaskScheduler scheduler = TaskScheduler.create(1)) {
      failure =
          assertThrows(
              UnsupportedFeatureException.class,
              () -> {
                PhysicalPlan plan = InMemoryQueries.map(storage, statistics, query);
                try (Transaction transaction = storage.transaction()) {
                  MemoryScope scope = MemoryScope.create("rejected", ScopeRole.QUERY);
                  try {
                    ResultBatches.execute(
                            scheduler,
                            plan,
                            ExecutionContext.create(
                                transaction, governor, scope, ExecutionOptions.withThreads(1)))
                        .close();
                  } finally {
                    scope.close();
                  }
                }
              });
    }
    assertEquals(diagnostic, failure.diagnosticId());
    assertEquals(snapshots, QuiescentFile.file().snapshotChecks(), "no snapshot acquired");
    assertEquals(0, governor.metrics().snapshot().reservedBytes(), "no governor reservation");
    assertBaseline(governor, query);
    return failure;
  }

  /**
   * An uncorrelated optional leg is an optional cross product; over an empty build every outer row
   * keeps a row of nulls.
   */
  @Test
  void uncorrelatedOptionalLeg() {
    List<String> matched = new ArrayList<>();
    List<String> unmatched = new ArrayList<>();
    for (long i = 0; i < N; i++) {
      matched.add(row(i, 1L));
      unmatched.add(row(i, null));
    }
    assertRows("MATCH (a:P) OPTIONAL MATCH (b:O) WHERE b.id = 1 RETURN a.id, b.id", matched);
    assertRows("MATCH (a:P) OPTIONAL MATCH (b:O) WHERE b.id = 7 RETURN a.id, b.id", unmatched);
  }

  /** A leg correlated through a property: the left join is keyed on the outer value. */
  @Test
  void legsCorrelatedThroughAPropertyJoinOnItsValue() {
    List<String> expected = new ArrayList<>();
    for (int i = 0; i < N; i++) {
      Long b = knows(i);
      // b's group exceeds a's unless a's group is 3 (b = a + 1; N is a multiple of 4).
      expected.add(row((long) i, b != null && i % 4 != 3 ? b : null));
    }
    assertRows(
        "MATCH (a:P) OPTIONAL MATCH (a)-[:K]->(b:P) WHERE b.grp > a.grp RETURN a.id, b.id",
        expected);
    // A leg correlated only through an outer property shares no node, and an equality between
    // the outer and the inner property unnests into the join key itself.
    List<String> greater = new ArrayList<>();
    List<String> equal = new ArrayList<>();
    for (long a = 0; a < 8; a++) {
      boolean any = false;
      for (long b = 0; b < 8; b++) {
        if (b % 4 > a % 4) {
          greater.add(row(a, b));
          any = true;
        }
        if (b % 4 == a % 4) {
          equal.add(row(a, b));
        }
      }
      if (!any) {
        greater.add(row(a, null));
      }
    }
    assertRows(
        "MATCH (a:P) WHERE a.id < 8 OPTIONAL MATCH (b:P) WHERE b.grp > a.grp AND b.id < 8"
            + " RETURN a.id, b.id",
        greater);
    assertRows(
        "MATCH (a:P) WHERE a.id < 8 OPTIONAL MATCH (b:P) WHERE b.grp = a.grp AND b.id < 8"
            + " RETURN a.id, b.id",
        equal);
    // A STRING key, and an outer value no build row has.
    assertRows(
        "MATCH (o:O) OPTIONAL MATCH (p:O) WHERE p.name = o.name RETURN o.id, p.id",
        List.of(row(0L, 0L), row(1L, 1L)));
    assertRows(
        "MATCH (o:O) OPTIONAL MATCH (p:O) WHERE p.name = concat(o.name, 'x') RETURN o.id, p.id",
        List.of(row(0L, null), row(1L, null)));
  }
}
