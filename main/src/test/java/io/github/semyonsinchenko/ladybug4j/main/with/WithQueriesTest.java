package io.github.semyonsinchenko.ladybug4j.main.with;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenBackend;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.codegen.StatementStages;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.main.pipeline.PipelineFixture;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.Pipeline;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatches;
import io.github.semyonsinchenko.ladybug4j.processor.TaskScheduler;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultBatch;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import io.github.semyonsinchenko.ladybug4j.storage.transaction.Transaction;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * {@code WITH} queries over an in-memory graph map onto the existing operators and return
 * hand-derived results with 1 and 3 workers in interpreted, eager and adaptive execution; failures
 * in a later part release everything.
 *
 * <p>Graph: {@code N} persons {@code P(id, grp = id % 4)}; person {@code i} knows {@code i+1, i+2,
 * i+3} (mod {@code N}) and studies at organisation {@code i % 3} of {@code O(id, name = "o" + id)};
 * persons {@code i < 1000} with {@code i % 5 == 0} also like organisation {@code i % 3}.
 */
@Timeout(300)
class WithQueriesTest {

  private static final int N = 6000;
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
            .rel("L", "P", "O")
            .build();
    InMemoryTables.Builder builder = InMemoryTables.builder(catalog);
    Object[] ids = new Object[N];
    Object[] groups = new Object[N];
    for (int i = 0; i < N; i++) {
      ids[i] = (long) i;
      groups[i] = (long) (i % 4);
    }
    builder.column("P", "id", ids).column("P", "grp", groups);
    builder.column("O", "id", 0L, 1L, 2L).column("O", "name", "o0", "o1", "o2");
    for (int i = 0; i < N; i++) {
      for (int d = 1; d <= 3; d++) {
        builder.edge("K", i, (i + d) % N);
      }
      builder.edge("S", i, i % 3);
      if (i % 5 == 0 && i < 1000) {
        builder.edge("L", i, i % 3);
      }
    }
    tables = builder.build();
    storage = InMemoryStorage.of(tables);
  }

  @AfterAll
  static void closeTables() {
    tables.close();
  }

  private static PhysicalPlan map(String query) {
    return InMemoryQueries.map(storage, InMemoryStatistics.of(storage), query);
  }

  /** Rows of {@code query} in {@code mode} with {@code threads} workers. */
  private static List<List<Object>> run(String query, CodegenOptions.Mode mode, int threads) {
    PhysicalPlan plan = map(query);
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
        MemoryScope scope = MemoryScope.create("with queries", ScopeRole.QUERY);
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
  private static void assertRows(String query, List<String> expected) {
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

  private static String row(Object... values) {
    return List.of(values).toString();
  }

  private static List<Pipeline> pipelinesWithSink(PhysicalPlan plan, PhysicalOperatorType type) {
    return plan.pipelines().stream().filter(p -> p.sink().type() == type).toList();
  }

  /**
   * A WITH predicate after ORDER BY, SKIP, LIMIT or DISTINCT filters the rows the projection body
   * kept, as native plans it.
   */
  @Test
  void predicateAfterSkipLimitOrDistinct() {
    assertRows(
        "MATCH (a:P) WITH a ORDER BY a.id LIMIT 10 WHERE a.id > 5 RETURN a.id",
        List.of(row(6L), row(7L), row(8L), row(9L)));
    assertRows(
        "MATCH (a:P) WITH a ORDER BY a.id LIMIT 10 WITH a WHERE a.id > 5 RETURN a.id",
        List.of(row(6L), row(7L), row(8L), row(9L)));
    assertRows(
        "MATCH (a:P) WITH a ORDER BY a.id SKIP 3 LIMIT 5 WHERE a.id % 2 = 0 RETURN a.id",
        List.of(row(4L), row(6L)));
    assertRows("MATCH (a:P) WITH a LIMIT 10 WHERE a.id >= 0 RETURN count(*)", List.of(row(10L)));
    assertRows(
        "MATCH (a:P) WITH a.grp AS g, count(*) AS c ORDER BY g LIMIT 3 WHERE g > 0 RETURN g, c",
        List.of(row(1L, 1500L), row(2L, 1500L)));
    assertRows(
        "MATCH (a:P)-[:S]->(o:O) WITH DISTINCT o.id AS oid WHERE oid > 0 RETURN oid",
        List.of(row(1L), row(2L)));
    assertRows(
        "MATCH (a:P) WITH DISTINCT a.grp AS g ORDER BY g LIMIT 2 WHERE g > 0 RETURN g",
        List.of(row(1L)));
  }

  @Test
  void plainWithStreams() {
    String with = "MATCH (a:P)-[:K]->(b:P) WITH a, b, abs(b.id) AS k WHERE k > 1 RETURN a.id, b.id";
    // The predicate reads a computed item, so it stays on the WITH (a predicate over variables
    // alone is planned with the match). The WITH projection and filter add no pipeline: apart from
    // the result collector's, every
    // pipeline ends at a sink of the first part's graph plan, and the filter streams into the
    // result collector.
    PhysicalPlan plan = map(with);
    for (Pipeline pipeline : plan.pipelines()) {
      PhysicalOperatorType sink = pipeline.sink().type();
      assertTrue(
          sink == PhysicalOperatorType.RESULT_COLLECTOR
              || sink == PhysicalOperatorType.HASH_JOIN_BUILD,
          plan.explain());
    }
    Pipeline last = pipelinesWithSink(plan, PhysicalOperatorType.RESULT_COLLECTOR).getFirst();
    assertTrue(
        last.operators().stream().anyMatch(o -> o.type() == PhysicalOperatorType.FILTER),
        plan.explain());
    List<String> expected = new ArrayList<>();
    for (int i = 0; i < N; i++) {
      for (int d = 1; d <= 3; d++) {
        long j = (i + d) % N;
        if (j > 1) {
          expected.add(row((long) i, j));
        }
      }
    }
    assertRows(with, expected);
  }

  @Test
  void aggregatingWithFollowedByACorrelatedMatch() {
    String query =
        "MATCH (a:P)-[:K]->(b:P) WITH a, COUNT(*) AS c MATCH (a)-[:S]->(o:O) RETURN o.name, c";
    PhysicalPlan plan = map(query);
    List<Pipeline> aggregates = pipelinesWithSink(plan, PhysicalOperatorType.AGGREGATE);
    assertEquals(1, aggregates.size(), plan.explain());
    assertTrue(
        !pipelinesWithSink(plan, PhysicalOperatorType.HASH_JOIN_BUILD).isEmpty(), plan.explain());
    // The probe pipeline, whose sink is the result collector, starts from the aggregate's scan.
    Pipeline last = pipelinesWithSink(plan, PhysicalOperatorType.RESULT_COLLECTOR).getFirst();
    assertEquals(PhysicalOperatorType.AGGREGATE_SCAN, last.source().type(), plan.explain());
    List<String> expected = new ArrayList<>();
    for (int i = 0; i < N; i++) {
      expected.add(row("o" + (i % 3), 3L));
    }
    assertRows(query, expected);
  }

  @Test
  void resultsEqualTheReference() {
    assertRows(
        "MATCH (a:P)-[:K]->(b:P) WITH b, COUNT(*) AS c WHERE c > 2 RETURN COUNT(*)",
        List.of(row((long) N)));
    List<String> keyed = new ArrayList<>();
    keyed.add(row(1L, (long) (N / 4 * 3)));
    assertRows(
        "MATCH (a:P)-[:K]->(b:P) WITH a.grp AS g, COUNT(*) AS c WHERE g = 1 RETURN g, c", keyed);
    assertRows(
        "MATCH (a:P) WITH a, 7 AS seven WHERE a.id < 3 RETURN a.id, seven",
        List.of(row(0L, 7L), row(1L, 7L), row(2L, 7L)));
    assertRows(
        "MATCH (a:P)-[:K]->(b:P) WITH DISTINCT a.grp AS g RETURN g",
        List.of(row(0L), row(1L), row(2L), row(3L)));
    assertRows(
        "MATCH (a:P) WITH a WHERE a.id < 10 WITH a, a.grp AS g WHERE g = 2 RETURN a.id",
        List.of(row(2L), row(6L)));
    assertRows(
        "MATCH (a:P) WITH a AS k MATCH (k)-[:K]->(b:P) WHERE k.id = 5 RETURN b.id",
        List.of(row(6L), row(7L), row(8L)));
    assertRows(
        "MATCH (o:O) WITH o ORDER BY o.id LIMIT 2 RETURN o.name", List.of(row("o0"), row("o1")));
  }

  /**
   * A carried aggregate in a later {@code WITH … WHERE} and {@code ORDER BY} reads its column.
   * Persons {@code a.id < 20} know {@code a+1 .. a+3}. Weighting a multiple of 4 with 4, another
   * even id with 2 and an odd id with 1 gives 4, 7, 6 and 7 per person for {@code grp} 0 to 3, and
   * each group has five persons.
   */
  @Test
  void carriedAggregateInALaterWhereAndOrderBy() {
    String query =
        "MATCH (a:P)-[:K]->(b:P) WHERE a.id < 20 "
            + "WITH a.grp AS k, SUM(CASE WHEN b.id % 4 = 0 THEN 4 WHEN b.id % 2 = 0 THEN 2 "
            + "ELSE 1 END) AS s WHERE s >= 30 RETURN k, s ORDER BY s DESC, k";
    // SUM over INT64 is INT128, as natively.
    List<List<Object>> expected =
        List.of(
            List.of(1L, BigInteger.valueOf(35)),
            List.of(3L, BigInteger.valueOf(35)),
            List.of(2L, BigInteger.valueOf(30)));
    for (CodegenOptions.Mode mode : MODES) {
      for (int threads : new int[] {1, 3}) {
        assertEquals(expected, run(query, mode, threads), mode + ", " + threads + " workers");
      }
    }
  }

  @Test
  void withLimitAcrossWorkers() {
    assertRows(
        "MATCH (a:P) WITH a SKIP 2 LIMIT 5 MATCH (a)-[:K]->(b:P) RETURN COUNT(DISTINCT a.id)",
        List.of(row(5L)));
  }

  @Test
  void topKFeedsTheNextPart() {
    assertRows(
        "MATCH (a:P) WITH a ORDER BY a.id DESC LIMIT 2 MATCH (a)-[:K]->(b:P) RETURN DISTINCT a.id",
        List.of(row((long) N - 1), row((long) N - 2)));
  }

  /**
   * "Probe-to-build semi mask over a carried part": with statistics the carried, filtered part is
   * the small side, so the join masks the build with a probe-side accumulate over the carried
   * projection's unflat group. Results equal the hand-derived ones, which the plan without the mask
   * returns.
   */
  @Test
  void probeToBuildSemiMaskOverACarriedPart() {
    String query =
        "MATCH (a:P) WHERE a.id < 600 WITH a, a.grp AS g WHERE g < 3 "
            + "MATCH (a)-[:K]->(b:P) RETURN COUNT(*), SUM(g)";
    PhysicalPlan plan = map(query);
    assertTrue(plan.explain().contains("accumulated table"), plan.explain());
    assertTrue(plan.explain().contains("sip=PROBE_TO_BUILD"), plan.explain());
    // 450 persons below 600 have grp < 3 and know three persons each; each grp value covers 150.
    assertRows(query, List.of(row(1350L, 1350L)));
  }

  /**
   * "Several unflat groups": the probe-side accumulate of a single-part join holds a single-state
   * group and an unflat group, stored as one tuple per input batch and scanned one tuple per batch.
   */
  @Test
  void anAccumulateOverSeveralGroups() {
    String query = "MATCH (a:P)-[:K]->(b:P) WHERE b.id > 1 RETURN a.id, b.id";
    PhysicalPlan plan = map(query);
    assertTrue(plan.explain().contains("one tuple per batch"), plan.explain());
    List<String> expected = new ArrayList<>();
    for (int i = 0; i < N; i++) {
      for (int d = 1; d <= 3; d++) {
        long j = (i + d) % N;
        if (j > 1) {
          expected.add(row((long) i, j));
        }
      }
    }
    assertRows(query, expected);
  }

  /**
   * An optional match whose node payloads land in a single-state group of a flat-key left join,
   * beside a list group: a probe tuple without a match before any match wrote that group still
   * exposes one null row to the projection above (the SNB BI 14 shape). Only persons {@code c} in
   * {@code [10, 1000)} count, so the first probe tuples have no match.
   */
  @Test
  void anOptionalMatchWithoutAFirstMatchProjectsANullNode() {
    String query =
        "MATCH (a:P)-[:K]->(b:P) WHERE a.id < 40 "
            + "OPTIONAL MATCH (a)<-[:K]-(c:P)-[:K]->(x:P)-[:K]->(b) "
            + "WHERE c.id >= 10 AND c.id < 1000 "
            + "WITH DISTINCT a, b, CASE WHEN c IS NULL OR x IS NULL THEN 0 ELSE 4 END AS score "
            + "RETURN a.id, b.id, score";
    List<String> expected = new ArrayList<>();
    for (long a = 0; a < 40; a++) {
      for (int d = 1; d <= 3; d++) {
        boolean found = false;
        // c = a - toA knows a and x = c + toX, and x knows b = x + toB.
        for (int toA = 1; toA <= 3; toA++) {
          for (int toX = 1; toX <= 3; toX++) {
            for (int toB = 1; toB <= 3; toB++) {
              long c = a - toA;
              found |= c >= 10 && c < 1000 && toX + toB - toA == d;
            }
          }
        }
        expected.add(row(a, a + d, found ? 4L : 0L));
      }
    }
    assertRows(query, expected);
  }

  /**
   * A semi mask from the join's build side must not reach the scan below the WITH's top-k: the
   * first 30 persons are kept, of whom only six like an organisation. Native {@code v0.22.1} masks
   * the scan and returns the first 30 persons that like one.
   */
  @Test
  void aSemiMaskStaysAboveAWithTopK() {
    String query =
        "MATCH (a:P) WITH a ORDER BY a.id LIMIT 30 MATCH (a)-[:L]->(o:O) RETURN a.id, o.name";
    List<String> expected = new ArrayList<>();
    for (long i = 0; i < 30; i += 5) {
      expected.add(row(i, "o" + (i % 3)));
    }
    assertRows(query, expected);
    assertRows(
        "MATCH (a:P) WITH a ORDER BY a.id SKIP 5 LIMIT 10 MATCH (a)-[:L]->(o:O) RETURN a.id",
        List.of(row(5L), row(10L)));
  }

  @Test
  void matchAfterAKeylessAggregate() {
    // The parts share no node, so they join by a cross product.
    List<String> expected = new ArrayList<>();
    for (long i = 0; i < N; i++) {
      expected.add(row(i, (long) N));
    }
    assertRows("MATCH (a:P) WITH COUNT(*) AS n MATCH (b:P) RETURN b.id, n", expected);
  }

  /** The aggregate-then-probe query whose second part this test cancels or fails. */
  private static final String TWO_PARTS =
      "MATCH (a:P)-[:K]->(b:P) WITH a, COUNT(*) AS c MATCH (a)-[:K]->(d:P) RETURN d.id, c";

  @Test
  void cancelInTheSecondPart() {
    for (int threads : new int[] {1, 3}) {
      MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
      PhysicalPlan plan = map(TWO_PARTS);
      try (TaskScheduler scheduler = TaskScheduler.create(threads);
          Transaction transaction = storage.transaction()) {
        MemoryScope scope = MemoryScope.create("with cancel", ScopeRole.QUERY);
        try {
          ExecutionContext context =
              ExecutionContext.create(
                  transaction, governor, scope, ExecutionOptions.withThreads(threads));
          try (ResultBatches.Stream stream = ResultBatches.start(scheduler, plan, context)) {
            ResultBatch first = stream.stream().next();
            assertNotNull(first);
            first.close();
            context.cancel();
            QueryExecutionException failure =
                assertThrows(QueryExecutionException.class, () -> stream.stream().next());
            assertEquals(QueryExecutionException.CANCELLED, failure.diagnosticId());
          }
        } finally {
          scope.close();
        }
      }
      assertBaseline(governor, threads + " workers, cancelled");
    }
  }

  @Test
  void memoryDenialInTheSecondPart() {
    for (int threads : new int[] {1, 3}) {
      MemoryGovernor governor = new MemoryGovernor(64 * 1024, new MemoryMetrics());
      PhysicalPlan plan = map(TWO_PARTS);
      try (TaskScheduler scheduler = TaskScheduler.create(threads);
          Transaction transaction = storage.transaction()) {
        MemoryScope scope = MemoryScope.create("with denial", ScopeRole.QUERY);
        try {
          ExecutionContext context =
              ExecutionContext.create(
                  transaction, governor, scope, ExecutionOptions.withThreads(threads));
          QueryExecutionException failure =
              assertThrows(
                  QueryExecutionException.class,
                  () -> ResultBatches.execute(scheduler, plan, context).close());
          assertEquals(QueryExecutionException.MEMORY_LIMIT, failure.diagnosticId());
        } finally {
          scope.close();
        }
      }
      assertBaseline(governor, threads + " workers, memory denied");
    }
  }

  @Test
  void evaluationErrorInTheSecondPart() {
    String query =
        "MATCH (a:P)-[:K]->(b:P) WITH a, COUNT(*) AS c MATCH (a)-[:K]->(d:P) "
            + "RETURN list_extract([1, 2], d.id)";
    for (int threads : new int[] {1, 3}) {
      MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
      PhysicalPlan plan = map(query);
      try (TaskScheduler scheduler = TaskScheduler.create(threads);
          Transaction transaction = storage.transaction()) {
        MemoryScope scope = MemoryScope.create("with error", ScopeRole.QUERY);
        try {
          ExecutionContext context =
              ExecutionContext.create(
                  transaction, governor, scope, ExecutionOptions.withThreads(threads));
          RuntimeException failure =
              assertThrows(
                  RuntimeException.class,
                  () -> ResultBatches.execute(scheduler, plan, context).close());
          assertTrue(hasMessage(failure, "is out of range."), String.valueOf(failure));
        } finally {
          scope.close();
        }
      }
      assertBaseline(governor, threads + " workers, evaluation error");
    }
  }

  private static boolean hasMessage(Throwable failure, String text) {
    Set<Throwable> seen = new HashSet<>();
    for (Throwable cause = failure; cause != null && seen.add(cause); cause = cause.getCause()) {
      if (String.valueOf(cause.getMessage()).contains(text)) {
        return true;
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
}
