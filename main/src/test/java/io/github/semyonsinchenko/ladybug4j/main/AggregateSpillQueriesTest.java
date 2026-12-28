package io.github.semyonsinchenko.ladybug4j.main;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Grouped aggregates, {@code DISTINCT} aggregates and the distinct spill their state under a small
 * query limit with a spill directory and return the rows of the same query without spilling, for
 * every key and payload form, with one and several workers, in the interpreted, eager and adaptive
 * modes; a partition larger than the room merges in passes; a full spill quota fails the query with
 * the spill diagnostic; and no spill file or byte is left on any path.
 */
@Timeout(900)
@Tag("slow")
class AggregateSpillQueriesTest {

  private static final int N = 300_000;
  private static final long MIB = 1L << 20;
  private static final long LIMIT = 24 * MIB;

  /**
   * A collect state stores every element, so its merged partitions and result lists need more room
   * than the scalar states; still small enough that the query spills.
   */
  private static final long COLLECT_LIMIT = 40 * MIB;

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
      groups[i] = (long) ((i * 7919L) % (N / 2));
      names[i] = i % 11 == 0 ? null : "name-" + (i % 4093) + "-" + "x".repeat(i % 23);
    }
    builder.column("P", "id", ids).column("P", "grp", groups).column("P", "name", names);
    for (int i = 0; i < N; i++) {
      builder.edge("K", i, (int) ((i * 31L + 7) % N));
    }
    return InMemoryStorage.of(builder.build());
  }

  private static List<String> sorted(List<List<Object>> rows) {
    List<String> rendered = new ArrayList<>();
    for (List<Object> row : rows) {
      rendered.add(row.toString());
    }
    rendered.sort(null);
    return rendered;
  }

  private static CodegenOptions mode(CodegenOptions.Mode mode) {
    return CodegenOptions.defaults().withMode(mode);
  }

  /** Runs {@code query} without and with spilling and checks equal rows and actual spilling. */
  private QueryProfile assertSameRowsSpilling(
      String query, ExecutionOptions options, CodegenOptions codegen, long limit) {
    InMemoryQueries.Outcome expected =
        InMemoryQueries.execute(STORAGE, STATISTICS, query, options, codegen);
    InMemoryQueries.Outcome actual =
        InMemoryQueries.executeSpilling(
            STORAGE,
            STATISTICS,
            query,
            options,
            codegen,
            InMemoryQueries.Spilling.of(spillRoot, limit));
    QueryProfile profile = actual.profile();
    assertEquals(sorted(expected.rows()), sorted(actual.rows()), query);
    assertTrue(
        profile.total(QueryProfile.Metric.SPILLED_RUNS) > 0,
        query + " spilled no run\n" + profile.render(actual.plan()));
    assertTrue(
        profile.total(QueryProfile.Metric.SPILL_READ_BACK_BYTES) > 0,
        query + " read nothing back\n" + profile.render(actual.plan()));
    assertNoSpillFiles();
    return profile;
  }

  private void assertNoSpillFiles() {
    try (Stream<Path> files = Files.walk(spillRoot)) {
      List<Path> left = files.filter(Files::isRegularFile).toList();
      assertEquals(List.of(), left, "spill files left behind");
    } catch (IOException failure) {
      throw new AssertionError(failure);
    }
  }

  @Test
  void groupedAggregatesSpillAndMatch() {
    String[] queries = {
      "MATCH (a:P) RETURN a.grp, count(*), sum(a.id), min(a.name), max(a.name), avg(a.id)",
      "MATCH (a:P) RETURN a.grp % 40000 AS g, count(DISTINCT a.id % 77), sum(DISTINCT a.id % 5)",
      "MATCH (a:P) RETURN DISTINCT a.grp, a.name",
      "MATCH (a:P) RETURN a.name AS s, count(*), max(a.id)",
    };
    long[] limits = {LIMIT, LIMIT, 8 * MIB, 8 * MIB};
    for (int threads : new int[] {1, 3}) {
      for (int q = 0; q < queries.length; q++) {
        assertSameRowsSpilling(
            queries[q],
            ExecutionOptions.withThreads(threads),
            mode(CodegenOptions.Mode.INTERPRETED),
            limits[q]);
      }
    }
  }

  @Test
  void nestedAndGraphValueKeysSpillAndMatch() {
    String[] queries = {
      "MATCH (a:P) RETURN [a.grp % 50000, a.grp % 13] AS l, count(*)",
      "MATCH (a:P) RETURN {x: a.grp % 60000, y: a.grp % 3} AS s, count(*), min(a.id)",
      "MATCH (a:P) RETURN a, count(*)",
    };
    for (String query : queries) {
      assertSameRowsSpilling(
          query, ExecutionOptions.withThreads(2), mode(CodegenOptions.Mode.INTERPRETED), 12 * MIB);
    }
  }

  @Test
  void dependentKeyPayloadsSpillAndMatch() {
    // a.name and a.grp ride as payloads of the primary key a.id; ids as a payload of g.
    String[] queries = {
      "MATCH (a:P) RETURN a.id, a.name, a.grp, count(*)",
      "MATCH (a:P) WITH a.grp % 40000 AS g, collect(a.id) AS ids"
          + " WITH g, ids, count(*) AS c RETURN g, list_sort(ids), c",
    };
    for (String query : queries) {
      String explain = InMemoryQueries.map(STORAGE, STATISTICS, query).explain();
      assertTrue(explain.contains(" payloads at "), explain);
      for (int threads : new int[] {1, 3}) {
        assertSameRowsSpilling(
            query,
            ExecutionOptions.withThreads(threads),
            mode(CodegenOptions.Mode.INTERPRETED),
            12 * MIB);
      }
    }
  }

  @Test
  void generatedStagesSpillAndMatch() {
    String query = "MATCH (a:P) RETURN a.grp, count(*), sum(a.id), min(a.id)";
    for (CodegenOptions.Mode mode :
        new CodegenOptions.Mode[] {CodegenOptions.Mode.EAGER, CodegenOptions.Mode.ADAPTIVE}) {
      assertSameRowsSpilling(query, ExecutionOptions.withThreads(2), mode(mode), LIMIT);
    }
  }

  @Test
  void aPartitionLargerThanTheRoomMergesInPasses() {
    QueryProfile profile =
        assertSameRowsSpilling(
            "MATCH (a:P) RETURN a.grp, count(*), min(a.name)",
            ExecutionOptions.withThreads(2).withHashPartitionBits(0),
            mode(CodegenOptions.Mode.INTERPRETED),
            LIMIT);
    assertTrue(profile.total(QueryProfile.Metric.SPILL_MERGE_PASSES) > 1, "merged in passes");
    // A pass copies each group's collected nested elements into the pass's element stores.
    QueryProfile nested =
        assertSameRowsSpilling(
            "MATCH (a:P) RETURN a.grp, count(*), list_sort(properties(collect(a), 'id'))",
            ExecutionOptions.withThreads(2).withHashPartitionBits(0),
            mode(CodegenOptions.Mode.INTERPRETED),
            LIMIT);
    assertTrue(nested.total(QueryProfile.Metric.SPILL_MERGE_PASSES) > 1, "nested in passes");
  }

  @Test
  void collectedListsSpillAndMatch() {
    // Element order is arrival order, which spilling changes, so the lists are compared sorted.
    String query =
        "MATCH (a:P) RETURN a.grp, list_sort(collect(a.name)), list_sort(collect(a.id)),"
            + " size(collect(DISTINCT a.id % 3))";
    for (int threads : new int[] {1, 3}) {
      assertSameRowsSpilling(
          query,
          ExecutionOptions.withThreads(threads),
          mode(CodegenOptions.Mode.INTERPRETED),
          COLLECT_LIMIT);
    }
    QueryProfile profile =
        assertSameRowsSpilling(
            "MATCH (a:P) RETURN a.grp % 40000 AS g, list_sort(collect(a.name))",
            ExecutionOptions.withThreads(2).withHashPartitionBits(0),
            mode(CodegenOptions.Mode.INTERPRETED),
            LIMIT);
    assertTrue(profile.total(QueryProfile.Metric.SPILLED_RUNS) > 0, "spilled");
  }

  @Test
  void collectedNodesAndStructsSpillAndMatch() {
    // Nested elements live in the element stores of the spilled runs; lists compared sorted.
    QueryProfile profile =
        assertSameRowsSpilling(
            "MATCH (a:P) RETURN a.grp % 40000 AS g, list_sort(properties(collect(a), 'id')),"
                + " list_sort(list_transform(collect({n: a.name, i: a.id}), s -> s.i)),"
                + " size(collect(DISTINCT a))",
            ExecutionOptions.withThreads(2).withHashPartitionBits(0),
            mode(CodegenOptions.Mode.INTERPRETED),
            COLLECT_LIMIT);
    assertTrue(profile.total(QueryProfile.Metric.SPILLED_RUNS) > 0, "spilled");
    for (int threads : new int[] {1, 3}) {
      assertSameRowsSpilling(
          "MATCH (a:P) RETURN a.grp, list_sort(properties(collect(a), 'name'))",
          ExecutionOptions.withThreads(threads),
          mode(CodegenOptions.Mode.INTERPRETED),
          COLLECT_LIMIT);
    }
  }

  @Test
  void aFullSpillQuotaFailsWithTheSpillDiagnostic() {
    QueryExecutionException failure =
        assertThrows(
            QueryExecutionException.class,
            () ->
                InMemoryQueries.executeSpilling(
                    STORAGE,
                    STATISTICS,
                    "MATCH (a:P) RETURN a.grp, count(*), min(a.name)",
                    ExecutionOptions.withThreads(2),
                    mode(CodegenOptions.Mode.INTERPRETED),
                    new InMemoryQueries.Spilling(spillRoot, LIMIT, 64 * MIB, 64 << 10, true)));
    assertEquals(QueryExecutionException.SPILL_FAILED, failure.diagnosticId(), failure.toString());
    assertNoSpillFiles();
  }

  @Test
  void everySpilledRunHasOneJfrEvent() throws IOException {
    Path dump = Files.createTempFile("spill-events", ".jfr");
    QueryProfile profile;
    try (Recording recording = new Recording()) {
      recording.enable("ladybug4j.SpillRun").withThreshold(java.time.Duration.ZERO);
      recording.start();
      profile =
          assertSameRowsSpilling(
              "MATCH (a:P) RETURN a.grp, count(*), min(a.name)",
              ExecutionOptions.withThreads(2),
              mode(CodegenOptions.Mode.INTERPRETED),
              LIMIT);
      recording.stop();
      recording.dump(dump);
    }
    long events = 0;
    long bytes = 0;
    try {
      for (RecordedEvent event : RecordingFile.readAllEvents(dump)) {
        if (event.getEventType().getName().equals("ladybug4j.SpillRun")) {
          events++;
          bytes += event.getLong("bytes");
        }
      }
    } finally {
      Files.deleteIfExists(dump);
    }
    assertEquals(profile.total(QueryProfile.Metric.SPILLED_RUNS), events);
    assertEquals(profile.total(QueryProfile.Metric.SPILLED_BYTES), bytes);
  }

  @Test
  void cancellationWhileSpillingOrReadingBackLeavesNothing() throws Exception {
    String query = "MATCH (a:P) RETURN a.grp, count(*), min(a.name), max(a.name)";
    int expected =
        InMemoryQueries.execute(
                STORAGE,
                STATISTICS,
                query,
                ExecutionOptions.withThreads(2),
                mode(CodegenOptions.Mode.INTERPRETED))
            .rows()
            .size();
    java.util.concurrent.ScheduledExecutorService timer =
        java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
    try {
      for (long delay : new long[] {2, 10, 40, 120, 300}) {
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
                  mode(CodegenOptions.Mode.INTERPRETED),
                  spilling);
          assertEquals(expected, outcome.rows().size(), "completed before the cancel");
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

  @Test
  void ownerModeGovernorsSpillToo() {
    String query = "MATCH (a:P) RETURN a.grp, count(*), max(a.name)";
    InMemoryQueries.Outcome expected =
        InMemoryQueries.execute(
            STORAGE,
            STATISTICS,
            query,
            ExecutionOptions.withThreads(2),
            mode(CodegenOptions.Mode.INTERPRETED));
    InMemoryQueries.Outcome actual =
        InMemoryQueries.executeSpilling(
            STORAGE,
            STATISTICS,
            query,
            ExecutionOptions.withThreads(2),
            mode(CodegenOptions.Mode.INTERPRETED),
            new InMemoryQueries.Spilling(spillRoot, LIMIT, 64 * MIB, 0, false));
    assertEquals(sorted(expected.rows()), sorted(actual.rows()));
    assertTrue(actual.profile().total(QueryProfile.Metric.SPILLED_RUNS) > 0);
    assertNoSpillFiles();
  }
}
