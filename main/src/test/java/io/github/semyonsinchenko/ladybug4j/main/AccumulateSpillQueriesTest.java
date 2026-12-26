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
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultCollector;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * An accumulated table spills its sealed runs under a small query limit with a spill directory, and
 * its accumulated-table scans read them back: the rows equal those of the same query without
 * spilling, with one and several workers, and no spill file is left, also after a cancellation. A
 * cross product reads its build's runs.
 */
@Timeout(900)
@Tag("slow")
class AccumulateSpillQueriesTest {

  private static final int N = 200_000;
  private static final long MIB = 1L << 20;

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
                property("flag", LogicalTypeId.BOOL),
                property("name", LogicalTypeId.STRING))
            .node("S", "id", property("id", LogicalTypeId.INT64))
            .rel("K", "P", "P")
            .build();
    InMemoryTables.Builder builder = InMemoryTables.builder(catalog);
    Object[] ids = new Object[N];
    Object[] groups = new Object[N];
    Object[] flags = new Object[N];
    Object[] names = new Object[N];
    for (int i = 0; i < N; i++) {
      ids[i] = (long) i;
      groups[i] = (long) ((i * 7919L) % 1000);
      flags[i] = i % 11 == 0 ? null : i % 3 == 0;
      names[i] = i % 13 == 0 ? null : "n" + ((i * 31L) % 50_000) + "-" + "q".repeat(i % 17);
    }
    builder
        .column("P", "id", ids)
        .column("P", "grp", groups)
        .column("P", "flag", flags)
        .column("P", "name", names);
    builder.column("S", "id", new Object[] {0L, 1L, 2L});
    for (int i = 0; i < N; i++) {
      builder.edge("K", i, (int) ((i * 31L + 7) % N));
      if (i % 3 == 0) {
        builder.edge("K", i, (int) ((i * 17L + 3) % N));
        builder.edge("K", i, (int) ((i * 5L + 1) % N));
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

  /** The runs the accumulates of {@code outcome}'s plan spilled. */
  private static long accumulateSpilledRuns(InMemoryQueries.Outcome outcome) {
    PhysicalPlan plan = outcome.plan();
    long runs = 0;
    for (int id = 0; id < plan.operatorCount(); id++) {
      PhysicalOperator operator = plan.operator(id);
      if (operator instanceof ResultCollector collector && !collector.isRoot()) {
        runs += outcome.profile().get(QueryProfile.Metric.SPILLED_RUNS, id);
      }
    }
    return runs;
  }

  /**
   * Runs {@code query} without and with spilling and checks the rows; with {@code mustSpill}, also
   * that an accumulate spilled runs and runs were read back.
   */
  private void assertSameRows(String query, int threads, long limit, boolean mustSpill) {
    ExecutionOptions options = ExecutionOptions.withThreads(threads);
    InMemoryQueries.Outcome expected =
        InMemoryQueries.execute(STORAGE, STATISTICS, query, options, interpreted());
    InMemoryQueries.Outcome actual =
        InMemoryQueries.executeSpilling(
            STORAGE,
            STATISTICS,
            query,
            options,
            interpreted(),
            InMemoryQueries.Spilling.of(spillRoot, limit));
    assertNoSpillFiles();
    String context =
        query + " with " + threads + " workers\n" + actual.profile().render(actual.plan());
    assertEquals(sorted(expected.rows()), sorted(actual.rows()), context);
    if (!mustSpill) {
      return;
    }
    assertTrue(accumulateSpilledRuns(actual) > 0, "no accumulate spilled: " + context);
    assertTrue(
        actual.profile().total(QueryProfile.Metric.SPILL_READ_BACK_BYTES) > 0,
        "nothing read back: " + context);
  }

  @Test
  void optionalMatchOuterTablesSpillAndReadBack() {
    // Read flat by an aggregate's and a probe's pipeline; the limit leaves the later join builds
    // their minimum only with one worker.
    assertSameRows(
        "MATCH (a:P) OPTIONAL MATCH (a)-[:K]->(b:P) WHERE b.grp < 500"
            + " RETURN a.id, a.name, a.flag, b.id",
        1,
        24 * MIB,
        true);
    for (int threads : new int[] {1, 3}) {
      assertSameRows(
          "MATCH (a:P)-[:K]->(c:P) OPTIONAL MATCH (c)-[:K]->(b:P) WHERE b.grp < 10"
              + " RETURN a.name, c.id, b.id",
          threads,
          24 * MIB,
          true);
    }
  }

  /**
   * The DISTINCT aggregate over the accumulated outer table reads 200,000 one-row batches under a
   * small fair share whose growth bound is near half of it; it seals only runs of the minimum run
   * size, so it resets and reads back little at every limit and in every run.
   */
  @Test
  @Timeout(600)
  void anAggregateUnderASmallShareSealsFewRuns() {
    String query =
        "MATCH (a:P) OPTIONAL MATCH (a)-[:K]->(b:P) WHERE b.grp < 500"
            + " RETURN a.id, a.name, a.flag, b.id";
    ExecutionOptions options = ExecutionOptions.withThreads(3);
    List<String> expected =
        sorted(InMemoryQueries.execute(STORAGE, STATISTICS, query, options, interpreted()).rows());
    for (long limit : new long[] {28 * MIB, 32 * MIB, 36 * MIB, 40 * MIB}) {
      for (int run = 0; run < 3; run++) {
        InMemoryQueries.Outcome actual =
            InMemoryQueries.executeSpilling(
                STORAGE,
                STATISTICS,
                query,
                options,
                interpreted(),
                InMemoryQueries.Spilling.of(spillRoot, limit));
        assertNoSpillFiles();
        String context = (limit / MIB) + " MiB run " + run;
        assertEquals(expected, sorted(actual.rows()), context);
        QueryProfile profile = actual.profile();
        long resets = profile.total(QueryProfile.Metric.AGGREGATE_RESETS);
        long spilled = profile.total(QueryProfile.Metric.SPILLED_BYTES);
        long readBack = profile.total(QueryProfile.Metric.SPILL_READ_BACK_BYTES);
        assertTrue(resets <= 1_000, context + ": " + resets + " resets");
        assertTrue(
            readBack <= 10 * spilled, context + ": read back " + readBack + " of " + spilled);
      }
    }
  }

  /**
   * A cross product holds its whole build while it reads it, so a build that spilled could not be
   * read under the same limit; its build's runs are read in memory, by every worker at once.
   */
  @Test
  void crossProductBuildsReadAccumulatedRuns() {
    String query = "MATCH (s:S), (a:P) RETURN a.id, a.name, s.id";
    for (int threads : new int[] {1, 3}) {
      assertSameRows(query, threads, 24 * MIB, false);
    }
  }

  @Test
  void cancellationWhileAccumulatesSpillLeavesNothing() {
    String query =
        "MATCH (a:P)-[:K]->(c:P) OPTIONAL MATCH (c)-[:K]->(b:P) WHERE b.grp < 10"
            + " RETURN a.name, c.id, b.id";
    java.util.concurrent.ScheduledExecutorService timer =
        java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
    try {
      for (long delay : new long[] {2, 20, 80, 250}) {
        InMemoryQueries.Spilling spilling =
            InMemoryQueries.Spilling.of(spillRoot, 24 * MIB)
                .onStart(
                    context ->
                        timer.schedule(
                            context::cancel, delay, java.util.concurrent.TimeUnit.MILLISECONDS));
        try {
          InMemoryQueries.executeSpilling(
              STORAGE, STATISTICS, query, ExecutionOptions.withThreads(3), interpreted(), spilling);
        } catch (QueryExecutionException cancelled) {
          assertEquals(
              QueryExecutionException.CANCELLED, cancelled.diagnosticId(), cancelled.toString());
        }
        assertNoSpillFiles();
      }
    } finally {
      timer.shutdownNow();
    }
  }
}
