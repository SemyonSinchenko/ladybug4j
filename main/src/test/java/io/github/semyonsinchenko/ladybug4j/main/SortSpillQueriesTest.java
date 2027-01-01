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
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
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
 * A full sort spills sorted runs under a small query limit with a spill directory and returns the
 * rows of the same query without spilling, in order, for string, integer, floating and nested
 * payloads, with one and several workers, with a skip and with factorized payload groups; a top-k
 * with a small bound never spills, one whose bound is a large part of the input spills like the
 * full sort; many runs merge in passes; cancellation leaves no spill file.
 */
@Timeout(900)
@Tag("slow")
class SortSpillQueriesTest {

  private static final int N = 300_000;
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
            .rel("K", "P", "P")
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
    for (int i = 0; i < N; i++) {
      builder.edge("K", i, (int) ((i * 31L + 7) % N));
      if (i % 3 == 0) {
        builder.edge("K", i, (int) ((i * 17L + 3) % N));
      }
    }
    return InMemoryStorage.of(builder.build());
  }

  private static CodegenOptions interpreted() {
    return CodegenOptions.defaults().withMode(CodegenOptions.Mode.INTERPRETED);
  }

  private static List<String> rendered(List<List<Object>> rows) {
    List<String> out = new ArrayList<>();
    for (List<Object> row : rows) {
      out.add(row.toString());
    }
    return out;
  }

  private void assertNoSpillFiles() {
    try (Stream<Path> files = Files.walk(spillRoot)) {
      assertEquals(List.of(), files.filter(Files::isRegularFile).toList(), "spill files left");
    } catch (IOException failure) {
      throw new AssertionError(failure);
    }
  }

  /** Runs {@code query} without and with spilling; returns both outcomes. */
  private InMemoryQueries.Outcome[] both(String query, ExecutionOptions options, long limit) {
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
    return new InMemoryQueries.Outcome[] {expected, actual};
  }

  private static void assertSpilled(String query, InMemoryQueries.Outcome outcome) {
    QueryProfile profile = outcome.profile();
    assertTrue(
        profile.total(QueryProfile.Metric.SPILLED_RUNS) > 0,
        query + " spilled no run\n" + profile.render(outcome.plan()));
  }

  @Test
  void fullSortsSpillAndReturnTheSameOrder() {
    String[] queries = {
      "MATCH (a:P) RETURN a.name, a.id, a.grp ORDER BY a.name, a.id",
      "MATCH (a:P) RETURN a.grp, a.id ORDER BY a.grp DESC, a.id",
      "MATCH (a:P) RETURN a.id, a.id / 3.0 AS d ORDER BY d DESC",
      "MATCH (a:P) RETURN [a.id, a.grp] AS l, {x: a.name} AS s ORDER BY a.id",
      "MATCH (a:P) RETURN a.id, a.name ORDER BY a.grp, a.id SKIP 1234",
    };
    for (int threads : new int[] {1, 3}) {
      for (String query : queries) {
        InMemoryQueries.Outcome[] outcomes =
            both(query, ExecutionOptions.withThreads(threads), LIMIT);
        assertEquals(rendered(outcomes[0].rows()), rendered(outcomes[1].rows()), query);
        assertSpilled(query, outcomes[1]);
      }
    }
  }

  @Test
  void tiesKeepTheTieContract() {
    String query = "MATCH (a:P) RETURN a.grp, a.id ORDER BY a.grp";
    InMemoryQueries.Outcome[] outcomes = both(query, ExecutionOptions.withThreads(3), LIMIT);
    List<List<Object>> rows = outcomes[1].rows();
    for (int i = 1; i < rows.size(); i++) {
      assertTrue((Long) rows.get(i - 1).get(0) <= (Long) rows.get(i).get(0), "ordered at " + i);
    }
    List<String> expected = rendered(outcomes[0].rows());
    List<String> actual = rendered(rows);
    expected.sort(null);
    actual.sort(null);
    assertEquals(expected, actual);
    assertSpilled(query, outcomes[1]);
  }

  @Test
  void factorizedPayloadsStayFactorized() {
    // The join below the sort does not spill, so the limit leaves it room.
    String query = "MATCH (a:P)-[:K]->(b:P) RETURN a.id, a.name, b.id ORDER BY a.id SKIP 77";
    InMemoryQueries.Outcome[] outcomes = both(query, ExecutionOptions.withThreads(2), 48 * MIB);
    List<String> expected = rendered(outcomes[0].rows());
    List<String> actual = rendered(outcomes[1].rows());
    expected.sort(null);
    actual.sort(null);
    assertEquals(expected, actual, query);
    assertSpilled(query, outcomes[1]);
  }

  @Test
  void topKNeverSpills() {
    String query = "MATCH (a:P) RETURN a.name, a.id ORDER BY a.name, a.id LIMIT 10";
    InMemoryQueries.Outcome[] outcomes = both(query, ExecutionOptions.withThreads(2), LIMIT);
    assertEquals(rendered(outcomes[0].rows()), rendered(outcomes[1].rows()));
    assertEquals(0, outcomes[1].profile().total(QueryProfile.Metric.SPILLED_RUNS));
  }

  @Test
  void largeTopKSpillsAndReturnsTheSameWindow() {
    String[] queries = {
      "MATCH (a:P) RETURN a.name, a.id ORDER BY a.name, a.id SKIP " + N / 2 + " LIMIT 10",
      "MATCH (a:P) RETURN a.grp, a.id, a.name ORDER BY a.grp DESC, a.id SKIP 17 LIMIT " + N / 3,
      "MATCH (a:P) RETURN a.id, a.name ORDER BY a.name DESC, a.id SKIP " + (N - 5) + " LIMIT 10",
    };
    for (int threads : new int[] {1, 3}) {
      for (String query : queries) {
        InMemoryQueries.Outcome[] outcomes =
            both(query, ExecutionOptions.withThreads(threads), LIMIT);
        assertTrue(
            outcomes[1].plan().explain().contains(" TOP_K "),
            query + " is a top-k\n" + outcomes[1].plan().explain());
        assertEquals(rendered(outcomes[0].rows()), rendered(outcomes[1].rows()), query);
        assertSpilled(query, outcomes[1]);
      }
    }
  }

  @Test
  void manyRunsMergeInPasses() {
    String query = "MATCH (a:P) RETURN a.name, a.id, a.grp ORDER BY a.name DESC, a.id";
    InMemoryQueries.Outcome[] outcomes = both(query, ExecutionOptions.withThreads(4), 10 * MIB);
    assertEquals(rendered(outcomes[0].rows()), rendered(outcomes[1].rows()));
    QueryProfile profile = outcomes[1].profile();
    assertTrue(
        profile.total(QueryProfile.Metric.SPILL_MERGE_PASSES) > 0,
        "merged in passes\n" + profile.render(outcomes[1].plan()));
  }

  @Test
  void cancellationWhileSpillingOrMergingLeavesNothing() {
    String query = "MATCH (a:P) RETURN a.name, a.id ORDER BY a.name, a.id";
    java.util.concurrent.ScheduledExecutorService timer =
        java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
    try {
      for (long delay : new long[] {2, 15, 50, 150, 400}) {
        InMemoryQueries.Spilling spilling =
            InMemoryQueries.Spilling.of(spillRoot, LIMIT)
                .onStart(
                    context ->
                        timer.schedule(
                            context::cancel, delay, java.util.concurrent.TimeUnit.MILLISECONDS));
        try {
          InMemoryQueries.Outcome outcome =
              InMemoryQueries.executeSpilling(
                  STORAGE,
                  STATISTICS,
                  query,
                  ExecutionOptions.withThreads(2),
                  interpreted(),
                  spilling);
          assertEquals(N, outcome.rows().size(), "completed before the cancel");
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
