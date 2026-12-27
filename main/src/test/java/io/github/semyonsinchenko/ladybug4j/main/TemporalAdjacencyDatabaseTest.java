package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryStatus;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.storage.TemporalAdjacencyKey;
import io.github.semyonsinchenko.ladybug4j.storage.TemporalAdjacencyStore;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.spi.RelTableSource;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Temporal adjacencies over the native {@code csr-scan-db} file, whose {@code knows} relationship
 * stores both directions with the {@code TIMESTAMP} property {@code ts}: the temporal adjacency
 * option ({@code OFF}, {@code AUTO}, {@code EAGER} with its open-time validation and build) and an
 * end-to-end differential through {@link Connection}, temporal adjacency {@code OFF} against {@code
 * AUTO}, in every code generation mode with one worker (rows in order) and four (rows as a
 * multiset).
 */
@Timeout(300)
class TemporalAdjacencyDatabaseTest {

  private static DatabaseOptions options(
      TemporalAdjacencyOptions adjacency, CodegenOptions codegen, int threads) {
    return DatabaseOptions.defaults()
        .withExecution(ExecutionOptions.withThreads(threads))
        .withCodegen(codegen)
        .withTemporalAdjacency(adjacency);
  }

  private static DatabaseOptions options(TemporalAdjacencyOptions adjacency) {
    return options(
        adjacency, CodegenOptions.defaults().withMode(CodegenOptions.Mode.INTERPRETED), 1);
  }

  /** The rows of one execution in result order, each rendered, and its profile. */
  private record Run(List<String> rows, QueryProfile profile, String renderedProfile) {}

  private static Run run(
      Connection connection, PreparedStatement statement, QueryParameters values) {
    try (QueryResults.Rows result =
        QueryResults.materialize(
            connection.execute(
                statement, values == null ? QueryParameters.empty() : values, true))) {
      List<String> rows = new ArrayList<>();
      for (Object[] row : result.rows()) {
        rows.add(Arrays.toString(row));
      }
      return new Run(rows, result.profile(), result.renderProfile());
    }
  }

  private static List<TemporalAdjacencyKey> tsKeys(Database database) {
    List<TemporalAdjacencyKey> keys = new ArrayList<>();
    for (List<RelTableSource> group : database.storage().relTables().values()) {
      for (RelTableSource table : group) {
        if (!table.tableName().equals("knows")) {
          continue;
        }
        for (int column = 2; column < table.columnCount(); column++) {
          if (table.columnName(column).equals("ts")) {
            for (RelDirection direction : table.storedDirections()) {
              keys.add(new TemporalAdjacencyKey(table.relTableId(), direction, column));
            }
          }
        }
      }
    }
    assertEquals(2, keys.size(), "knows stores ts in both directions");
    return keys;
  }

  private static long adjacencyHolderBytes(Database database) {
    long bytes = 0;
    for (MemoryStatus.HolderStatus holder : database.memoryStatus().holders()) {
      if (holder.name().equals("temporal adjacency")) {
        bytes += holder.bytes();
      }
    }
    return bytes;
  }

  @Test
  void optionsValidateTheirModeAndEagerList() {
    assertEquals(TemporalAdjacencyOptions.auto(), DatabaseOptions.defaults().temporalAdjacency());
    assertFalse(TemporalAdjacencyOptions.off().enabled());
    assertTrue(TemporalAdjacencyOptions.eager(List.of("knows.ts")).enabled());
    assertThrows(IllegalArgumentException.class, () -> TemporalAdjacencyOptions.eager(List.of()));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new TemporalAdjacencyOptions(TemporalAdjacencyOptions.Mode.AUTO, List.of("knows.ts")));
    for (String malformed : List.of("knows", ".ts", "knows.", "a.b.c")) {
      assertThrows(
          IllegalArgumentException.class,
          () -> TemporalAdjacencyOptions.eager(List.of(malformed)),
          malformed);
    }
  }

  @Test
  void anEagerListWithAnUnsupportedOrUnknownPropertyFailsTheOpen() {
    IllegalArgumentException string =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                Database.open(
                    NativeFixtures.bulkDatabase(),
                    options(TemporalAdjacencyOptions.eager(List.of("knows.note")))));
    assertTrue(string.getMessage().contains("knows"), string.getMessage());
    assertTrue(string.getMessage().contains("note"), string.getMessage());
    assertTrue(string.getMessage().contains("STRING"), string.getMessage());
    assertEquals(0, string.getSuppressed().length, "the failed open releases everything");
    for (String unknown : List.of("knows.nosuch", "nosuch.ts", "person.id")) {
      IllegalArgumentException failure =
          assertThrows(
              IllegalArgumentException.class,
              () ->
                  Database.open(
                      NativeFixtures.bulkDatabase(),
                      options(TemporalAdjacencyOptions.eager(List.of(unknown)))));
      assertTrue(failure.getMessage().contains(unknown), failure.getMessage());
      assertEquals(0, failure.getSuppressed().length);
    }
  }

  @Test
  void anEagerOpenBuildsBothDirectionsBeforeAnyQuery() {
    try (Database database =
        Database.open(
            NativeFixtures.bulkDatabase(),
            options(TemporalAdjacencyOptions.eager(List.of("KNOWS.TS"))))) {
      TemporalAdjacencyStore store = database.temporalAdjacency();
      long bytes = 0;
      for (TemporalAdjacencyKey key : tsKeys(database)) {
        TemporalAdjacencyStore.SlotStatus status = store.status(key);
        assertEquals("RESIDENT", status.state(), status.toString());
        assertEquals(1, status.builds());
        bytes += status.bytes();
      }
      assertTrue(bytes > 0);
      assertEquals(bytes, adjacencyHolderBytes(database));
      Window window = window(database);
      try (Connection connection = database.connect()) {
        Run first = run(connection, connection.prepare(window.literalQuery()), null);
        assertTrue(first.renderedProfile().contains("adjacency=REBUILT"), first.renderedProfile());
        assertEquals(0, first.profile().total(QueryProfile.Metric.ADJACENCY_BUILD_NANOS));
      }
    }
  }

  @Test
  void temporalAdjacencyOffBuildsNothingAndPlansNothing() {
    try (Database database =
            Database.open(NativeFixtures.bulkDatabase(), options(TemporalAdjacencyOptions.off()));
        Connection connection = database.connect()) {
      Window window = window(database);
      PreparedStatement statement = connection.prepare(window.literalQuery());
      assertFalse(statement.explain().contains("adjacency="), statement.explain());
      Run off = run(connection, statement, null);
      assertFalse(off.renderedProfile().contains("adjacency="), off.renderedProfile());
      for (TemporalAdjacencyKey key : tsKeys(database)) {
        assertNull(database.temporalAdjacency().status(key));
      }
      assertEquals(0, adjacencyHolderBytes(database));
    }
  }

  /** A narrow window inside the data's {@code ts} range: literal text and parameter values. */
  private record Window(LocalDateTime low, LocalDateTime high) {

    private static final DateTimeFormatter TEXT =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    String literalQuery() {
      return "MATCH (a:person)-[e:knows]->(b:person) WHERE e.ts >= timestamp('"
          + TEXT.format(low)
          + "') AND e.ts < timestamp('"
          + TEXT.format(high)
          + "') RETURN a.id, id(e), b.id, e.w, e.note, e.ts";
    }

    static String parameterQuery() {
      return "MATCH (a:person)<-[e:knows]-(b:person) WHERE e.ts > $lo AND e.ts <= $hi RETURN"
          + " a.id, id(e), b.id, e.w, e.ts";
    }

    QueryParameters values() {
      return QueryParameters.empty().withTimestamp("lo", low).withTimestamp("hi", high);
    }
  }

  /**
   * A window of 2 % of the data's {@code ts} range starting at the edge 30 % into the {@code ts}
   * order, in whole seconds, so that it keeps at least that edge.
   */
  private static Window window(Database database) {
    try (Connection connection = database.connect();
        QueryResults.Rows range =
            QueryResults.materialize(
                connection.execute(
                    connection.prepare(
                        "MATCH ()-[e:knows]->() WHERE e.ts IS NOT NULL RETURN e.ts ORDER BY"
                            + " e.ts")))) {
      int count = (int) range.rowCount();
      assertTrue(count > 1, "ts spans a range");
      long min = range.getLong(0, 0);
      long max = range.getLong(count - 1, 0);
      assertTrue(max > min, "ts spans a range");
      long low = range.getLong(count * 30 / 100, 0);
      long high = low + (max - min) * 2 / 100 + 1_000_000L;
      return new Window(
          LocalDateTime.ofEpochSecond(Math.floorDiv(low, 1_000_000L), 0, ZoneOffset.UTC),
          LocalDateTime.ofEpochSecond(Math.floorDiv(high, 1_000_000L), 0, ZoneOffset.UTC));
    }
  }

  private static final List<CodegenOptions> MODES =
      List.of(
          CodegenOptions.defaults().withMode(CodegenOptions.Mode.INTERPRETED),
          CodegenOptions.defaults().withMode(CodegenOptions.Mode.EAGER),
          CodegenOptions.defaults().withMode(CodegenOptions.Mode.TIERED),
          CodegenOptions.defaults()
              .withMode(CodegenOptions.Mode.ADAPTIVE)
              .withAdaptiveTimeBudget(java.time.Duration.ZERO));

  /** Three executions of each window query, in order. */
  private static List<Run> runAll(Database database, Window window) {
    List<Run> runs = new ArrayList<>();
    try (Connection connection = database.connect()) {
      PreparedStatement literal = connection.prepare(window.literalQuery());
      PreparedStatement parameters = connection.prepare(Window.parameterQuery(), window.values());
      for (int i = 0; i < 3; i++) {
        runs.add(run(connection, literal, null));
        runs.add(run(connection, parameters, window.values()));
      }
    }
    return runs;
  }

  private static List<String> comparable(List<String> rows, boolean sorted) {
    List<String> copy = new ArrayList<>(rows);
    if (sorted) {
      copy.sort(null);
    }
    return copy;
  }

  @Test
  void windowQueriesReturnTheRowsOfTemporalAdjacencyOffInEveryMode() {
    for (CodegenOptions mode : MODES) {
      for (int threads : new int[] {1, 4}) {
        String label = mode.mode() + " threads=" + threads;
        List<Run> expected;
        Window window;
        try (Database off =
            Database.open(
                NativeFixtures.bulkDatabase(),
                options(TemporalAdjacencyOptions.off(), mode, threads))) {
          window = window(off);
          expected = runAll(off, window);
        }
        try (Database auto =
            Database.open(
                NativeFixtures.bulkDatabase(),
                options(TemporalAdjacencyOptions.auto(), mode, threads))) {
          try (Connection connection = auto.connect()) {
            String explain = connection.prepare(window.literalQuery()).explain();
            assertTrue(explain.contains("adjacency=REBUILT(ts)"), label + "\n" + explain);
          }
          List<Run> actual = runAll(auto, window);
          boolean skipped = false;
          for (int i = 0; i < expected.size(); i++) {
            assertFalse(expected.get(i).rows().isEmpty(), "the window keeps edges");
            assertEquals(
                comparable(expected.get(i).rows(), threads > 1),
                comparable(actual.get(i).rows(), threads > 1),
                label + " run " + i + "\n" + actual.get(i).renderedProfile());
            skipped |=
                actual.get(i).profile().total(QueryProfile.Metric.ADJACENCY_EDGES_SKIPPED) > 0;
          }
          assertTrue(skipped, label);
          assertTrue(
              actual.getLast().renderedProfile().contains("adjacency=REBUILT"),
              label + "\n" + actual.getLast().renderedProfile());
        }
      }
    }
  }
}
