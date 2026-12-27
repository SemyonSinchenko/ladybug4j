package io.github.semyonsinchenko.ladybug4j.main.subquery;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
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
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.main.pipeline.PipelineFixture;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizedPlan;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.parser.Parser;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import io.github.semyonsinchenko.ladybug4j.planner.plan.JoinType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SemiMaskPosition;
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
import io.github.semyonsinchenko.ladybug4j.processor.testing.TestConstants;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import io.github.semyonsinchenko.ladybug4j.storage.transaction.Transaction;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * {@code EXISTS} and {@code COUNT} subqueries and pattern expressions over an in-memory graph
 * return hand-derived results with 1 and 3 workers in interpreted, eager and adaptive execution.
 *
 * <p>Graph: {@code N} persons {@code P(id, grp = id % 4)}; person {@code i} knows {@code i + 1}
 * (mod {@code N}) unless {@code i % 3 == 2}, and {@code i + 1} knows {@code i} back when {@code i %
 * 5 == 0} as well. {@code N} is a multiple of 15, so the pattern wraps around evenly.
 */
@Timeout(300)
class SubqueryQueriesTest {

  static final int N = 3000;
  private static final List<CodegenOptions.Mode> MODES =
      List.of(
          CodegenOptions.Mode.INTERPRETED, CodegenOptions.Mode.EAGER, CodegenOptions.Mode.ADAPTIVE);

  private static InMemoryTables tables;
  static InMemoryStorage storage;

  /** Out-neighbours of every person, in edge order. */
  private static List<List<Integer>> outs;

  private static Set<Long> edges;

  @BeforeAll
  static void createTables() {
    CatalogSnapshot catalog =
        new TestCatalog()
            .node(
                "P",
                "id",
                property("id", LogicalTypeId.INT64),
                property("grp", LogicalTypeId.INT64))
            .rel("K", "P", "P")
            .build();
    InMemoryTables.Builder builder = InMemoryTables.builder(catalog);
    Object[] ids = new Object[N];
    Object[] groups = new Object[N];
    for (int i = 0; i < N; i++) {
      ids[i] = (long) i;
      groups[i] = (long) (i % 4);
    }
    builder.column("P", "id", ids).column("P", "grp", groups);
    outs = new ArrayList<>();
    for (int i = 0; i < N; i++) {
      outs.add(new ArrayList<>());
    }
    edges = new HashSet<>();
    for (int i = 0; i < N; i++) {
      if (i % 3 != 2) {
        edge(builder, i, (i + 1) % N);
        if (i % 5 == 0) {
          edge(builder, (i + 1) % N, i);
        }
      }
    }
    tables = builder.build();
    storage = InMemoryStorage.of(tables);
  }

  private static void edge(InMemoryTables.Builder builder, int from, int to) {
    builder.edge("K", from, to);
    outs.get(from).add(to);
    edges.add((long) from * N + to);
  }

  private static boolean hasEdge(int from, int to) {
    return edges.contains((long) from * N + to);
  }

  @AfterAll
  static void closeTables() {
    tables.close();
  }

  static PhysicalPlan map(String query) {
    return InMemoryQueries.map(storage, InMemoryStatistics.of(storage), query);
  }

  /** Rows of {@code plan} in {@code mode} with {@code threads} workers. */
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
        MemoryScope scope = MemoryScope.create("subquery queries", ScopeRole.QUERY);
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

  /** Every tier and worker count returns {@code expected} as a multiset of rendered rows. */
  static void assertRows(String query, List<String> expected) {
    List<String> sortedExpected = new ArrayList<>(expected);
    sortedExpected.sort(null);
    PhysicalPlan plan = map(query);
    for (CodegenOptions.Mode mode : MODES) {
      for (int threads : new int[] {1, 3}) {
        List<String> actual = new ArrayList<>();
        for (List<Object> row : run(plan, query, mode, threads, profile -> {})) {
          actual.add(row.toString());
        }
        actual.sort(null);
        assertEquals(
            sortedExpected,
            actual,
            mode + ", " + threads + " workers: " + query + "\n" + plan.explain());
      }
    }
  }

  static String row(Object... values) {
    return Arrays.asList(values).toString();
  }

  @Test
  void emptySubquery() {
    List<String> expected = new ArrayList<>();
    for (int i = 0; i < N; i++) {
      expected.add(row((long) i, false, 0L));
    }
    assertRows(
        "MATCH (a:P) RETURN a.id, EXISTS { MATCH (a)-[:K]->(b:P) WHERE b.id < 0 }, COUNT { MATCH"
            + " (a)-[:K]->(b:P) WHERE b.id < 0 }",
        expected);
  }

  /**
   * Scenario "Negated pattern expression", a two-key mark join. An edge whose head has an out-edge
   * to another person matches on the first key only ("Partial key match on a mark join") and is
   * counted.
   */
  @Test
  void negatedPatternExpression() {
    long count = 0;
    boolean partial = false;
    for (int a = 0; a < N; a++) {
      for (int b : outs.get(a)) {
        if (!hasEdge(b, a)) {
          count++;
          partial |= !outs.get(b).isEmpty();
        }
      }
    }
    assertTrue(partial, "some unreversed edge's head has another out-edge");
    assertRows(
        "MATCH (a:P)-[:K]->(b:P) WHERE NOT (b)-[:K]->(a) RETURN COUNT(*)", List.of(row(count)));
  }

  @Test
  void plainPatternExpression() {
    List<String> expected = new ArrayList<>();
    for (int i = 0; i < N; i++) {
      if (!outs.get(i).isEmpty()) {
        expected.add(row((long) i));
      }
    }
    assertRows("MATCH (a:P) WHERE (a)-[:K]->() RETURN a.id", expected);
  }

  @Test
  void existsInAWhere() {
    List<String> expected = new ArrayList<>();
    for (int i = 0; i < N; i++) {
      if (outs.get(i).stream().anyMatch(b -> b % 4 == 1)) {
        expected.add(row((long) i));
      }
    }
    String query = "MATCH (a:P) WHERE EXISTS { MATCH (a)-[:K]->(b:P) WHERE b.grp = 1 } RETURN a.id";
    // Scenario "Mark and count joins map": a mark probe writes its mark over a build sink that
    // carries no payload.
    PhysicalPlan plan = map(query);
    PhysicalOperator probe =
        plan.pipelines().stream()
            .flatMap(pipeline -> pipeline.operators().stream())
            .filter(
                o ->
                    o.type() == PhysicalOperatorType.HASH_JOIN_PROBE
                        && o.describe().contains("join=MARK"))
            .findFirst()
            .orElseThrow(() -> new AssertionError(plan.explain()));
    assertTrue(probe.describe().contains("mark->"), plan.explain());
    PhysicalOperator build = probe.children().get(1);
    assertEquals(PhysicalOperatorType.HASH_JOIN_BUILD, build.type(), plan.explain());
    assertTrue(build.describe().contains("payloads=[]"), build.describe());
    assertRows(query, expected);
  }

  @Test
  void countInAProjectionAndAWithPredicate() {
    List<String> all = new ArrayList<>();
    List<String> several = new ArrayList<>();
    for (int i = 0; i < N; i++) {
      long degree = outs.get(i).size();
      all.add(row((long) i, degree));
      if (degree > 1) {
        several.add(row((long) i, degree));
      }
    }
    assertRows("MATCH (a:P) RETURN a.id, COUNT { MATCH (a)-[:K]->(b:P) }", all);
    assertRows(
        "MATCH (a:P) WITH a, COUNT { MATCH (a)-[:K]->(b:P) } AS n WHERE n > 1 RETURN a.id, n",
        several);
  }

  @Test
  void nestedExists() {
    List<String> expected = new ArrayList<>();
    for (int i = 0; i < N; i++) {
      if (outs.get(i).stream().anyMatch(b -> !outs.get(b).isEmpty())) {
        expected.add(row((long) i));
      }
    }
    assertRows(
        "MATCH (a:P) WHERE EXISTS { MATCH (a)-[:K]->(b:P) WHERE EXISTS { MATCH (b)-[:K]->(c:P) } }"
            + " RETURN a.id",
        expected);
  }

  static final String CORRELATED_COUNT =
      "MATCH (a:P) RETURN a.id, COUNT { MATCH (a)-[:K]->(b:P)-[:K]->(c:P) WHERE id(c) <> id(a) }";

  /** A subquery correlated only through node IDs plans an expressions-scan build side. */
  @Test
  void correlatedExpressionsScanSubquery() {
    PhysicalPlan plan = map(CORRELATED_COUNT);
    assertTrue(plan.explain().contains("join=COUNT"), plan.explain());
    List<String> expected = new ArrayList<>();
    for (int a = 0; a < N; a++) {
      long count = 0;
      for (int b : outs.get(a)) {
        for (int c : outs.get(b)) {
          count += c == a ? 0 : 1;
        }
      }
      expected.add(row((long) a, count));
    }
    assertRows(CORRELATED_COUNT, expected);
  }

  /**
   * Scenario "Null correlated node" over in-memory data: a node an optional match null-extended
   * gets {@code false} and {@code 0}.
   */
  @Test
  void subqueryOverANullExtendedNode() {
    List<String> expected = new ArrayList<>();
    for (int a = 0; a < N; a++) {
      boolean any = false;
      for (int b : outs.get(a)) {
        if (b % 4 == 0) {
          any = true;
          long degree = outs.get(b).size();
          expected.add(row((long) a, (long) b, degree > 0, degree));
        }
      }
      if (!any) {
        expected.add(row((long) a, null, false, 0L));
      }
    }
    assertRows(
        "MATCH (a:P) OPTIONAL MATCH (a)-[:K]->(b:P) WHERE b.grp = 0 RETURN a.id, b.id, EXISTS {"
            + " MATCH (b)-[:K]->(c:P) }, COUNT { MATCH (b)-[:K]->(c:P) }",
        expected);
  }

  /**
   * The "1 and 3 workers" half of the optimizer scenario "Mark and count joins with a small probe
   * side": a filtered probe side over the whole build side.
   */
  @Test
  void smallProbeSide() {
    List<String> exists = new ArrayList<>();
    List<String> counts = new ArrayList<>();
    for (int i = 0; i < 20; i++) {
      if (!outs.get(i).isEmpty()) {
        exists.add(row((long) i));
      }
      counts.add(row((long) i, (long) outs.get(i).size()));
    }
    assertRows(
        "MATCH (a:P) WHERE a.id < 20 AND EXISTS { MATCH (a)-[:K]->(b:P) } RETURN a.id", exists);
    assertRows("MATCH (a:P) WHERE a.id < 20 RETURN a.id, COUNT { MATCH (a)-[:K]->(b:P) }", counts);
  }

  /**
   * Executes {@code query}, expecting mapping to reject it with {@code diagnostic} before a
   * snapshot, a reservation, an owner or a lease.
   */
  static UnsupportedFeatureException assertRejectedBeforeSideEffects(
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
    assertEquals(0, governor.outstandingBytes(), "no native bytes");
    MemoryMetrics.Snapshot snapshot = governor.metrics().snapshot();
    assertEquals(0, snapshot.reservedBytes(), "no governor reservation");
    assertEquals(0, snapshot.ownersOutstanding(), "no owner");
    assertEquals(0, snapshot.leasesOutstanding(), "no lease");
    governor.close();
    return failure;
  }

  /**
   * Native {@code appendMarkJoin} sets no SIP prohibition: a mark join whose probe side is
   * estimated far larger than its build side is not {@code PROHIBIT_PROBE_TO_BUILD}, while the same
   * estimate prohibits it for an inner join.
   */
  @Test
  void markJoinGetsNoPlannerProhibition() {
    String query =
        "MATCH (a:P)-[:K]->(b:P) WHERE EXISTS { MATCH (a)-[:K]->(c:P) WHERE c.id = 3 } RETURN a.id,"
            + " b.id";
    BoundStatement bound =
        Binder.bind(
            Parser.parseQuery(query).getFirst(),
            storage.catalog(),
            FunctionRegistry.builtIn(),
            TestConstants.evaluator());
    PlannerStatistics statistics = InMemoryStatistics.of(storage);
    OptimizedPlan optimized =
        Optimizer.optimize(
            bound, Planner.plan(bound), Optional.of(statistics), statistics.snapshotId());
    String trace = optimized.trace().render();
    LogicalOperator.HashJoin mark =
        findJoin(optimized.plan().root(), JoinType.MARK)
            .orElseThrow(() -> new AssertionError(optimized.plan().explain()));
    assertNotEquals(SemiMaskPosition.PROHIBIT_PROBE_TO_BUILD, mark.sipInfo().position(), trace);
    assertTrue(trace.contains("PlannerSipProhibitions"), trace);
    List<String> expected = new ArrayList<>();
    for (int a = 0; a < N; a++) {
      if (hasEdge(a, 3)) {
        for (int b : outs.get(a)) {
          expected.add(row((long) a, (long) b));
        }
      }
    }
    assertRows(query, expected);
  }

  private static Optional<LogicalOperator.HashJoin> findJoin(
      LogicalOperator operator, JoinType type) {
    if (operator instanceof LogicalOperator.HashJoin join && join.joinType() == type) {
      return Optional.of(join);
    }
    for (LogicalOperator child : operator.children()) {
      Optional<LogicalOperator.HashJoin> found = findJoin(child, type);
      if (found.isPresent()) {
        return found;
      }
    }
    return Optional.empty();
  }

  /** Subqueries correlated through a property join on the outer value (mark and count joins). */
  @Test
  void propertyCorrelatedSubquery() {
    List<String> exists = new ArrayList<>();
    List<String> notExists = new ArrayList<>();
    for (int i = 0; i < N; i++) {
      boolean found = false;
      for (int b : outs.get(i)) {
        found |= b % 4 > i % 4;
      }
      (found ? exists : notExists).add(row((long) i));
    }
    assertRows(
        "MATCH (a:P) WHERE EXISTS { MATCH (a)-[:K]->(b:P) WHERE b.grp > a.grp } RETURN a.id",
        exists);
    assertRows(
        "MATCH (a:P) WHERE NOT EXISTS { MATCH (a)-[:K]->(b:P) WHERE b.grp > a.grp } RETURN a.id",
        notExists);
    List<String> counts = new ArrayList<>();
    for (long a = 0; a < 12; a++) {
      counts.add(row(a, 3L));
    }
    assertRows(
        "MATCH (a:P) WHERE a.id < 12 RETURN a.id,"
            + " COUNT { MATCH (b:P) WHERE b.grp = a.grp AND b.id < 12 }",
        counts);
  }

  /** An uncorrelated subquery joins its keyless aggregate by a cross product. */
  @Test
  void uncorrelatedSubquery() {
    List<String> all = new ArrayList<>();
    for (long i = 0; i < N; i++) {
      all.add(row(i));
    }
    assertRows("MATCH (a:P) WHERE EXISTS { MATCH (b:P) WHERE b.id = 3 } RETURN a.id", all);
    assertRows("MATCH (a:P) WHERE EXISTS { MATCH (b:P) WHERE b.id = -3 } RETURN a.id", List.of());
  }

  /** The pipelines of a correlated expressions-scan subquery, found by structure. */
  record LegPipelines(Pipeline collector, Pipeline expressions, Pipeline build, Pipeline probe) {}

  /**
   * The leg of {@code plan}'s count or mark join named by {@code join}: the probe pipeline holds
   * that join and starts at the outer accumulate's scan, the collector pipeline ends in that
   * accumulate's collector, the expressions pipeline is the other pipeline reading it, and the
   * build pipeline ends in the join's build sink.
   */
  static LegPipelines legPipelines(PhysicalPlan plan, String join) {
    String explain = plan.explain();
    Pipeline probe =
        plan.pipelines().stream()
            .filter(p -> p.operators().stream().anyMatch(o -> o.describe().contains(join)))
            .findFirst()
            .orElseThrow(() -> new AssertionError(explain));
    PhysicalOperator collectorSink = probe.source().children().getFirst();
    assertEquals(PhysicalOperatorType.RESULT_COLLECTOR, collectorSink.type(), explain);
    Pipeline collector =
        plan.pipelines().stream().filter(p -> p.sink() == collectorSink).findFirst().orElseThrow();
    List<Pipeline> readers =
        plan.pipelines().stream()
            .filter(
                p ->
                    p != probe
                        && p.source().type() == PhysicalOperatorType.TABLE_FUNCTION_CALL
                        && p.source().children().getFirst() == collectorSink)
            .toList();
    assertEquals(1, readers.size(), explain);
    PhysicalOperator probeOperator =
        probe.operators().stream()
            .filter(o -> o.describe().contains(join))
            .findFirst()
            .orElseThrow();
    PhysicalOperator buildSink = probeOperator.children().get(1);
    Pipeline build =
        plan.pipelines().stream().filter(p -> p.sink() == buildSink).findFirst().orElseThrow();
    return new LegPipelines(collector, readers.getFirst(), build, probe);
  }

  static boolean dependsOn(Pipeline pipeline, Pipeline dependency) {
    for (Pipeline direct : pipeline.dependencies()) {
      if (direct == dependency || dependsOn(direct, dependency)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Scenario "Correlated leg pipeline order": the expressions-scan pipeline runs after the outer
   * accumulate's collector, the count join's build after the expressions scan, and the probe after
   * both the collector and the build.
   */
  @Test
  void correlatedLegPipelineOrder() {
    PhysicalPlan plan = map(CORRELATED_COUNT);
    String explain = plan.explain();
    LegPipelines leg = legPipelines(plan, "join=COUNT");
    assertTrue(leg.expressions().dependencies().contains(leg.collector()), explain);
    assertTrue(dependsOn(leg.build(), leg.expressions()), explain);
    assertTrue(leg.probe().dependencies().contains(leg.collector()), explain);
    assertTrue(dependsOn(leg.probe(), leg.build()), explain);
    assertTrue(!dependsOn(leg.collector(), leg.expressions()), explain);
    assertTrue(!dependsOn(leg.expressions(), leg.probe()), explain);
    for (Pipeline pipeline : plan.pipelines()) {
      for (Pipeline dependency : pipeline.dependencies()) {
        assertTrue(
            plan.pipelines().indexOf(dependency) < plan.pipelines().indexOf(pipeline), explain);
      }
    }
  }

  /** A correlated count subquery whose inner build is small, for the memory-aimed cases. */
  private static final String MEMORY_LEG =
      "MATCH (a:P) RETURN a.id, COUNT { MATCH (a)-[:K]->(b:P) WHERE id(b) <> id(a) AND b.id < 30"
          + " }";

  /**
   * Scenario "Cancel in a correlated subquery", with a memory denial and an evaluation error in the
   * subquery's build side: each fails the query with its diagnostic and leaves native bytes, owners
   * and leases at their baseline, with 1 and 3 workers. The cancellation and the denial are aimed
   * at the expressions-scan pipeline through memory, as for a correlated optional leg: the bound
   * lies above the peak of every earlier pipeline and below that pipeline's own peak, which adds
   * the distinct over the outer node IDs.
   */
  @Test
  void cancelInACorrelatedSubquery() throws Exception {
    PhysicalPlan plan = map(MEMORY_LEG);
    Pipeline expressions = legPipelines(plan, "join=COUNT").expressions();
    for (int threads : new int[] {1, 3}) {
      long threshold = expressionsPipelineThreshold(plan, expressions, threads);
      String label = threads + " workers, budget " + threshold;
      MemoryManager budget = new MemoryManager(threshold, Long.MAX_VALUE, Duration.ofSeconds(60));
      MemoryGovernor governor =
          MemoryGovernor.child(
              budget, MemoryPool.EXECUTION, "subquery cancel", 1L << 30, 0, new MemoryMetrics());
      try (TaskScheduler scheduler = TaskScheduler.create(threads);
          Transaction transaction = storage.transaction()) {
        MemoryScope scope = MemoryScope.create("subquery cancel", ScopeRole.QUERY);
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
        MemoryScope scope = MemoryScope.create("subquery denial", ScopeRole.QUERY);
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
    // build side, so it runs in the subquery's build side; every b.id there is at least 1 and the
    // first failing one is above 2, so the message does not depend on which row fails first.
    assertEvaluationErrorIn(
        "MATCH (a:P) RETURN a.id, COUNT { MATCH (a)-[:K]->(b:P) WHERE list_extract([1, 2], b.id)"
            + " = size([ID(a)]) }",
        "the subquery's build side",
        (leg, failed) ->
            failed != leg.probe()
                && (failed == leg.expressions() || dependsOn(failed, leg.expressions())));
    // The outer filter runs before the outer accumulate collects a; index 3 fails on every row.
    assertEvaluationErrorIn(
        "MATCH (a:P) WHERE list_extract([1, 2], size([a.id, a.id, a.id])) > 0 RETURN a.id, COUNT"
            + " { MATCH (a)-[:K]->(b:P) WHERE id(b) <> id(a) }",
        "the outer accumulate's pipeline",
        (leg, failed) -> failed == leg.collector() || dependsOn(leg.collector(), failed));
    // The projection reads the count, so it runs after the count join's probe; index 3 fails on
    // every row.
    assertEvaluationErrorIn(
        "MATCH (a:P) RETURN a.id, list_extract([1, 2], size([COUNT { MATCH (a)-[:K]->(b:P) WHERE"
            + " id(b) <> id(a) }, 1, 2]))",
        "the probe pipeline",
        (leg, failed) -> failed == leg.probe() || dependsOn(failed, leg.probe()));
  }

  /**
   * Runs {@code query} with 1 and 3 workers, expecting an out-of-range evaluation error in the
   * pipeline {@code location} accepts, and native bytes, reservations, owners and leases at their
   * baseline.
   */
  private static void assertEvaluationErrorIn(
      String query, String where, BiPredicate<LegPipelines, Pipeline> location) {
    PhysicalPlan plan = map(query);
    LegPipelines leg = legPipelines(plan, "join=COUNT");
    for (int threads : new int[] {1, 3}) {
      String label = threads + " workers, evaluation error in " + where;
      MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
      try (TaskScheduler scheduler = TaskScheduler.create(threads);
          Transaction transaction = storage.transaction()) {
        MemoryScope scope = MemoryScope.create("subquery error", ScopeRole.QUERY);
        try {
          ExecutionContext context =
              ExecutionContext.create(
                  transaction, governor, scope, ExecutionOptions.withThreads(threads));
          QueryExecutionException failure =
              assertThrows(
                  QueryExecutionException.class,
                  () -> ResultBatches.execute(scheduler, plan, context).close(),
                  label);
          assertTrue(hasMessage(failure, "is out of range"), label + ": " + failure);
          Pipeline failed =
              plan.pipelines().stream()
                  .filter(p -> p.id() == failure.pipelineId())
                  .findFirst()
                  .orElseThrow(() -> new AssertionError(failure));
          assertTrue(
              location.test(leg, failed),
              label + ": failed in pipeline " + failed.id() + "\n" + plan.explain());
        } finally {
          scope.close();
        }
      }
      assertBaseline(governor, label);
    }
  }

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
    assertEquals(0, snapshot.reservedBytes(), label + ": reservations released");
    assertEquals(0, snapshot.ownersOutstanding(), label + ": owners released");
    assertEquals(0, snapshot.leasesOutstanding(), label + ": leases released");
    governor.close();
  }
}
