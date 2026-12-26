package io.github.semyonsinchenko.ladybug4j.main;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * A hash join whose build exceeds a small query limit with a spill directory spills partition runs
 * and returns the rows of the same query without spilling, for inner, left, mark and count joins,
 * with one and several workers; a probe below a sink and a probe in the root pipeline run in
 * passes; cancellation leaves no spill file.
 */
@Timeout(900)
@Tag("slow")
class JoinSpillQueriesTest {

  private static final int N = 200_000;
  private static final int O = 50_000;
  private static final long MIB = 1L << 20;
  private static final long LIMIT = 16 * MIB;

  private static final InMemoryStorage STORAGE = storage();
  private static final PlannerStatistics STATISTICS = InMemoryStatistics.of(STORAGE);

  @TempDir Path spillRoot;

  private static InMemoryStorage storage() {
    CatalogSnapshot catalog =
        new TestCatalog()
            .node(
                "P",
                "id",
                property("id", LogicalTypeId.INT64),
                property("grp", LogicalTypeId.INT64),
                property("name", LogicalTypeId.STRING))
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
    Object[] names = new Object[N];
    for (int i = 0; i < N; i++) {
      ids[i] = (long) i;
      groups[i] = (long) ((i * 7919L) % 1000);
      names[i] = i % 13 == 0 ? null : "n" + ((i * 31L) % 50_000) + "-" + "q".repeat(i % 17);
    }
    builder.column("P", "id", ids).column("P", "grp", groups).column("P", "name", names);
    Object[] otherIds = new Object[O];
    Object[] otherNames = new Object[O];
    for (int i = 0; i < O; i++) {
      otherIds[i] = (long) i;
      otherNames[i] = i % 11 == 0 ? null : "o" + i + "-" + "z".repeat(i % 9);
    }
    builder.column("O", "id", otherIds).column("O", "name", otherNames);
    for (int i = 0; i < N; i++) {
      builder.edge("K", i, (int) ((i * 31L + 7) % N));
      if (i % 3 == 0) {
        builder.edge("K", i, (int) ((i * 17L + 3) % N));
      }
      if (i % 4 != 1) {
        builder.edge("S", i, (int) ((i * 13L) % O));
      }
      if (i % 5 == 0) {
        builder.edge("S", i, (int) ((i * 7L + 1) % O));
      }
    }
    return InMemoryStorage.of(builder.build());
  }

  private static CodegenOptions interpreted() {
    return CodegenOptions.defaults().withMode(CodegenOptions.Mode.INTERPRETED);
  }

  private static List<String> sorted(List<List<Object>> rows) {
    List<String> out = new ArrayList<>();
    for (List<Object> row : rows) {
      out.add(row.toString());
    }
    out.sort(null);
    return out;
  }

  private void assertNoSpillFiles() {
    try (Stream<Path> files = Files.walk(spillRoot)) {
      assertEquals(List.of(), files.filter(Files::isRegularFile).toList(), "spill files left");
    } catch (IOException failure) {
      throw new AssertionError(failure);
    }
  }

  private InMemoryQueries.Outcome spilling(String query, int threads, long limit) {
    return spilling(query, ExecutionOptions.withThreads(threads), limit);
  }

  private InMemoryQueries.Outcome spilling(String query, ExecutionOptions options, long limit) {
    return InMemoryQueries.executeSpilling(
        STORAGE,
        STATISTICS,
        query,
        options,
        interpreted(),
        InMemoryQueries.Spilling.of(spillRoot, limit));
  }

  /** The total of {@code metric} over the plan's join builds. */
  private static long buildTotal(InMemoryQueries.Outcome outcome, QueryProfile.Metric metric) {
    long total = 0;
    for (int id = 0; id < outcome.plan().operatorCount(); id++) {
      PhysicalOperator operator = outcome.plan().operator(id);
      if (operator != null && operator.type() == PhysicalOperatorType.HASH_JOIN_BUILD) {
        total += outcome.profile().get(metric, id);
      }
    }
    return total;
  }

  /**
   * Runs each query without and with spilling and compares the rows; returns how many spilled a
   * join build and how many ran more than one probe pass.
   */
  private int[] compare(List<String> queries, int threads, long limit) {
    int spilled = 0;
    int passed = 0;
    for (String query : queries) {
      String where = query + " with " + threads + " workers";
      InMemoryQueries.Outcome expected =
          InMemoryQueries.execute(
              STORAGE, STATISTICS, query, ExecutionOptions.withThreads(threads), interpreted());
      InMemoryQueries.Outcome actual;
      try {
        actual = spilling(query, threads, limit);
      } catch (QueryExecutionException | AssertionError failure) {
        throw new AssertionError(where + "\n" + expected.plan().explain(), failure);
      }
      assertNoSpillFiles();
      assertEquals(sorted(expected.rows()), sorted(actual.rows()), where);
      if (buildTotal(actual, QueryProfile.Metric.SPILLED_RUNS) > 0) {
        spilled++;
      }
      if (buildTotal(actual, QueryProfile.Metric.SPILL_PROBE_PASSES) > 1) {
        passed++;
      }
    }
    return new int[] {spilled, passed};
  }

  @Test
  void innerJoinsBelowASinkSpillAndRunInPasses() {
    List<String> queries =
        List.of(
            // SKIP 76 ends after a whole id: the rows of one id are ties of the sort.
            "MATCH (a:P)-[:K]->(b:P) RETURN a.id, a.name, b.id ORDER BY a.id SKIP 76",
            "MATCH (a:P)-[:K]->(b:P) RETURN b.grp, count(*), sum(a.id), min(a.name)",
            "MATCH (a:P)-[:K]->(b:P) WITH b MATCH (b)-[:S]->(o:O) RETURN b.grp, count(o.name)",
            "MATCH (a:P)-[:K]->(b:P)-[:K]->(c:P) WHERE a.grp = c.grp RETURN count(*)");
    for (int threads : new int[] {1, 2}) {
      int[] counts = compare(queries, threads, LIMIT);
      assertTrue(counts[0] > 0, "no join build spilled with " + threads + " workers");
      assertTrue(counts[1] > 0, "no join ran in passes with " + threads + " workers");
    }
  }

  @Test
  void leftJoinsDecideEachTupleOnceOverPasses() {
    List<String> queries =
        List.of(
            "MATCH (a:P) OPTIONAL MATCH (a)-[:S]->(o:O) RETURN a.grp, count(o), min(o.id)",
            "MATCH (a:P) OPTIONAL MATCH (a)-[:S]->(o:O) RETURN a.id, o.id ORDER BY a.id, o.id");
    // The accumulated probe input is not spillable, and the optional pattern's inner join probes
    // a DISTINCT aggregate's result, which is read once, so its table is loaded whole: the limit
    // leaves both room, and the outer left join's table, with its list payload group, runs in
    // passes over the accumulated input.
    for (int threads : new int[] {1, 2}) {
      int[] counts = compare(queries, threads, (32 + 8L * threads) * MIB);
      assertTrue(counts[0] > 0, "no join build spilled with " + threads + " workers");
      assertTrue(counts[1] > 0, "no left join ran in passes with " + threads + " workers");
    }
  }

  @Test
  void markAndCountJoinsDecideEachTupleOnce() {
    List<String> queries =
        List.of(
            "MATCH (a:P) WHERE EXISTS { MATCH (a)-[:S]->(:O) } RETURN a.grp, count(*)",
            "MATCH (a:P) RETURN a.id, COUNT { MATCH (a)-[:K]->(:P) } AS c ORDER BY a.id");
    for (int threads : new int[] {1, 2}) {
      int[] counts = compare(queries, threads, 20 * MIB);
      assertEquals(2, counts[0], "joins spilled with " + threads + " workers");
      assertEquals(2, counts[1], "joins ran in passes with " + threads + " workers");
    }
  }

  @Test
  void oversizedPartitionsRunInSubPartitionPasses() {
    // One partition: the whole table is larger than the room, so it is probed by sub-partitions.
    ExecutionOptions options = ExecutionOptions.withThreads(2).withHashPartitionBits(0);
    String query = "MATCH (a:P)-[:K]->(b:P) RETURN b.grp, count(*), sum(a.id), max(a.name)";
    InMemoryQueries.Outcome expected =
        InMemoryQueries.execute(STORAGE, STATISTICS, query, options, interpreted());
    InMemoryQueries.Outcome actual = spilling(query, options, LIMIT);
    assertNoSpillFiles();
    assertEquals(sorted(expected.rows()), sorted(actual.rows()));
    long passes = buildTotal(actual, QueryProfile.Metric.SPILL_PROBE_PASSES);
    assertTrue(passes > 1, "sub-partition passes: " + passes);
  }

  @Test
  void aRootPipelineProbeRunsPassesOverItsSpilledTable() {
    String query = "MATCH (a:P)-[:K]->(b:P) RETURN a.id, b.id, b.name";
    List<String> expected =
        sorted(
            InMemoryQueries.execute(
                    STORAGE, STATISTICS, query, ExecutionOptions.withThreads(2), interpreted())
                .rows());
    for (int threads : new int[] {1, 2}) {
      for (int partitionBits : new int[] {-1, 0}) {
        ExecutionOptions options = ExecutionOptions.withThreads(threads);
        if (partitionBits >= 0) {
          options = options.withHashPartitionBits(partitionBits);
        }
        InMemoryQueries.Outcome actual = spilling(query, options, LIMIT);
        assertNoSpillFiles();
        String where = "threads " + threads + ", partition bits " + partitionBits;
        assertEquals(expected, sorted(actual.rows()), where);
        long passes = buildTotal(actual, QueryProfile.Metric.SPILL_PROBE_PASSES);
        assertTrue(passes > 1, where + ": passes " + passes);
      }
    }
  }

  @Test
  void aRootPipelineProbeThatFitsRunsOnce() {
    String query = "MATCH (a:P)-[:K]->(b:P) RETURN a.id, b.id";
    InMemoryQueries.Outcome expected =
        InMemoryQueries.execute(
            STORAGE, STATISTICS, query, ExecutionOptions.withThreads(2), interpreted());
    InMemoryQueries.Outcome actual = spilling(query, 2, 256 * MIB);
    assertNoSpillFiles();
    assertEquals(sorted(expected.rows()), sorted(actual.rows()));
    assertTrue(buildTotal(actual, QueryProfile.Metric.SPILL_PROBE_PASSES) <= 1);
  }

  @Test
  void aLimitAboveARootPipelineProbeEndsItsPassesEarly() {
    String all = "MATCH (a:P)-[:K]->(b:P) RETURN a.id, b.id";
    List<String> every =
        sorted(
            InMemoryQueries.execute(
                    STORAGE, STATISTICS, all, ExecutionOptions.withThreads(2), interpreted())
                .rows());
    InMemoryQueries.Outcome limited = spilling(all + " LIMIT 7", 2, LIMIT);
    assertNoSpillFiles();
    assertEquals(7, limited.rows().size());
    for (String row : sorted(limited.rows())) {
      assertTrue(java.util.Collections.binarySearch(every, row) >= 0, row);
    }
  }

  @Test
  void cancellationDuringBuildSpillOrPassesLeavesNothing() {
    ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
    try {
      // A join below an aggregate runs its passes in a task, one in the root pipeline in the
      // streaming root task.
      for (String query :
          List.of(
              "MATCH (a:P)-[:K]->(b:P) RETURN b.grp, count(*), sum(a.id)",
              "MATCH (a:P)-[:K]->(b:P) RETURN a.id, b.name")) {
        for (long delay : new long[] {2, 15, 50, 150, 400, 900}) {
          InMemoryQueries.Spilling spilling =
              InMemoryQueries.Spilling.of(spillRoot, LIMIT)
                  .onStart(
                      context -> timer.schedule(context::cancel, delay, TimeUnit.MILLISECONDS));
          try {
            InMemoryQueries.executeSpilling(
                STORAGE,
                STATISTICS,
                query,
                ExecutionOptions.withThreads(2),
                interpreted(),
                spilling);
          } catch (QueryExecutionException cancelled) {
            assertEquals(
                QueryExecutionException.CANCELLED, cancelled.diagnosticId(), cancelled.toString());
          }
          assertNoSpillFiles();
        }
      }
    } finally {
      timer.shutdownNow();
    }
  }
}
