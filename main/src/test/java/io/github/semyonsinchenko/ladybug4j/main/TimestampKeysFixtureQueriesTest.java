package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.main.binder.BinderFixtures;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Change 124 tasks 4.3 and 4.4 end to end over the native fixture {@code temporal-db}, with 1 and 3
 * workers in interpreted, eager and adaptive execution: {@code ORDER BY} on every timestamp type
 * against native's captured order with the result columns keeping their timestamp types, and the
 * timestamp window queries, one of which the zone maps answer without reading a page. Grouping,
 * {@code DISTINCT} and {@code MIN}/{@code MAX} over stored values are in {@link
 * TimestampGroupKeysTest}. Stored values come from the fixture's {@code expected-values.json} and
 * {@code api-captures.json}, which the generator verified against native's liblbug rows.
 */
@Timeout(900)
class TimestampKeysFixtureQueriesTest {

  private static final List<CodegenOptions.Mode> MODES =
      List.of(
          CodegenOptions.Mode.INTERPRETED, CodegenOptions.Mode.EAGER, CodegenOptions.Mode.ADAPTIVE);
  private static final List<String> X_COLUMNS = List.of("ts", "sec", "ms", "ns", "tz");

  private static Path temporal;
  private static List<String> columnsN;
  private static List<LogicalTypeId> typesN;
  private static List<List<Object>> rowsN;
  private static Map<String, Object> captures;

  @BeforeAll
  @SuppressWarnings("unchecked")
  static void readExpectedValues() {
    Path root = NativeFixtures.path("node-scan/temporal-db");
    temporal = root.resolve("temporal-db");
    Map<String, Object> document =
        (Map<String, Object>) BinderFixtures.MiniJson.parse(root.resolve("expected-values.json"));
    Map<String, Object> n =
        (Map<String, Object>) ((Map<String, Object>) document.get("tables")).get("N");
    columnsN = new ArrayList<>();
    typesN = new ArrayList<>();
    for (Object column : (List<Object>) n.get("columns")) {
      columnsN.add((String) ((List<Object>) column).get(0));
      typesN.add(LogicalTypeId.valueOf((String) ((List<Object>) column).get(1)));
    }
    rowsN = new ArrayList<>();
    for (Object row : (List<Object>) n.get("rows")) {
      rowsN.add((List<Object>) row);
    }
    captures =
        (Map<String, Object>)
            ((Map<String, Object>) BinderFixtures.MiniJson.parse(root.resolve("api-captures.json")))
                .get("results");
  }

  private static Database open(CodegenOptions.Mode mode, int threads) {
    return Database.open(
        temporal,
        TestDatabases.options(threads, 1L << 30, Duration.ofSeconds(20))
            .withCodegen(
                CodegenOptions.defaults()
                    .withMode(mode)
                    .withAdaptiveTimeBudget(java.time.Duration.ZERO)));
  }

  private static QueryResults.Rows run(Database database, String query) {
    try (Connection connection = database.connect()) {
      return QueryResults.materialize(connection.query(query, QueryParameters.empty()));
    }
  }

  /** Runs {@code check} against a database of every mode with 1 and 3 workers. */
  private static void forEveryMode(java.util.function.Consumer<Database> check) {
    for (CodegenOptions.Mode mode : MODES) {
      for (int threads : new int[] {1, 3}) {
        try (Database database = open(mode, threads)) {
          try {
            check.accept(database);
          } catch (RuntimeException | AssertionError failure) {
            throw new AssertionError(mode + ", " + threads + " workers", failure);
          }
        }
      }
    }
  }

  /** The {@code [id, raw]} rows of an {@code order-by-X-*} capture; raw is null for a null cell. */
  @SuppressWarnings("unchecked")
  private static List<List<Object>> capturedOrder(String label) {
    List<List<Object>> out = new ArrayList<>();
    for (Object row : (List<Object>) ((Map<String, Object>) captures.get(label)).get("rows")) {
      List<Object> cells = (List<Object>) row;
      Object cell = cells.get(1);
      out.add(
          Arrays.asList(
              Long.valueOf((String) cells.get(0)),
              cell == null ? null : ((Number) ((List<Object>) cell).get(0)).longValue()));
    }
    return out;
  }

  @SuppressWarnings("unchecked")
  private static long capturedCount(String label) {
    List<Object> rows = (List<Object>) ((Map<String, Object>) captures.get(label)).get("rows");
    return Long.parseLong((String) ((List<Object>) rows.getFirst()).getFirst());
  }

  private static List<List<Object>> rows(QueryResults.Rows result) {
    List<List<Object>> out = new ArrayList<>();
    for (Object[] row : result.rows()) {
      out.add(Arrays.asList(row));
    }
    return out;
  }

  /** The stored values of column {@code name} of table {@code N}, null for a null cell. */
  private static List<Long> columnN(String name) {
    int column = columnsN.indexOf(name);
    List<Long> out = new ArrayList<>();
    for (List<Object> row : rowsN) {
      Object value = row.get(column);
      out.add(value == null ? null : ((Number) value).longValue());
    }
    return out;
  }

  /**
   * Order-by scenario "Timestamp keys": every timestamp column of table {@code X}, holding each
   * unit's {@code INT64} limits, values around the epoch and a null, orders as native's captured
   * {@code ORDER BY}, ascending and descending, and the column keeps its timestamp type.
   */
  @Test
  void orderByEveryTimestampTypeEqualsNativeOrder() {
    forEveryMode(
        database -> {
          for (String column : X_COLUMNS) {
            for (boolean descending : new boolean[] {false, true}) {
              String label = "order-by-X-" + column + (descending ? "-desc" : "");
              try (QueryResults.Rows result =
                  run(
                      database,
                      "MATCH (n:X) RETURN n.id, n."
                          + column
                          + " ORDER BY n."
                          + column
                          + (descending ? " DESC" : ""))) {
                assertEquals(capturedOrder(label), rows(result), label);
                assertEquals(typeOf(column), result.columnType(1), label);
              }
            }
          }
        });
  }

  /**
   * Optimizer scenario "Window on an extension" and node-scan scenario "Timestamp window skip" end
   * to end: native's counts for the relationship window and for the 2030 window on {@code
   * N.ts_pos}, whose chunked group ends before 2030, so that scan reads no page.
   */
  @Test
  void timestampWindowsEqualNativeCountsAndTheZoneMapSkipsTheColumn() {
    forEveryMode(
        database -> {
          try (QueryResults.Rows result =
              run(
                  database,
                  "MATCH (a:N)-[e:R]->(b:N) WHERE e.ts >= timestamp('2024-06-01 00:00:00')"
                      + " AND e.ts < timestamp('2024-06-02 00:00:00') RETURN count(*)")) {
            assertEquals(List.of(List.of(capturedCount("window-R"))), rows(result));
          }
          try (QueryResults.Rows result =
              run(
                  database,
                  "MATCH (n:N) WHERE n.ts_pos >= timestamp('2030-01-01') RETURN count(*)")) {
            assertEquals(List.of(List.of(capturedCount("window-2030-N"))), rows(result));
            assertEquals(0, result.profile().total(QueryProfile.Metric.PAGES_READ));
          }
          // A window the zone map cannot prove empty reads the column's pages.
          try (QueryResults.Rows result =
              run(
                  database,
                  "MATCH (n:N) WHERE n.ts_pos >= timestamp('2020-01-01') RETURN count(*)")) {
            long expected =
                columnN("ts_pos").stream()
                    .filter(value -> value != null && value >= 1577836800000000L)
                    .count();
            assertEquals(List.of(List.of(expected)), rows(result));
            assertTrue(result.profile().total(QueryProfile.Metric.PAGES_READ) > 0);
          }
        });
  }

  private static final Comparator<List<Object>> BY_FIRST =
      Comparator.comparing(
          row -> (Long) row.getFirst(), Comparator.nullsLast(Comparator.naturalOrder()));

  private static LogicalTypeId typeOf(String xColumn) {
    return switch (xColumn) {
      case "ts" -> LogicalTypeId.TIMESTAMP;
      case "sec" -> LogicalTypeId.TIMESTAMP_SEC;
      case "ms" -> LogicalTypeId.TIMESTAMP_MS;
      case "ns" -> LogicalTypeId.TIMESTAMP_NS;
      case "tz" -> LogicalTypeId.TIMESTAMP_TZ;
      default -> throw new IllegalArgumentException(xColumn);
    };
  }
}
