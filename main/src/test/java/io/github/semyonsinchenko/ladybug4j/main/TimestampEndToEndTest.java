package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.main.binder.BinderFixtures;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.LongUnaryOperator;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Change 124 task 6.1 end to end through {@link Database}, with 1 and 3 workers in interpreted,
 * eager and adaptive execution, for the parts that {@code TimestampQueriesTest} (in-memory filters,
 * mixed units, casts) and {@code TimestampKeysFixtureQueriesTest} (ORDER BY, grouping, DISTINCT,
 * MIN/MAX, windows and the zone-map skip) do not cover: full scans of every timestamp node and
 * relationship property of {@code temporal-db}, {@code COUNT} over every timestamp column, explicit
 * casts between the units with a failing cast that leaves the query memory at its baseline, mixed
 * {@code DATE}/{@code TIMESTAMP}/{@code TIMESTAMP_NS} comparisons over stored values, parameters of
 * all five timestamp types, and {@code MATCH (p:Person) RETURN p} over the benchmark fixture.
 * Stored values come from the fixture's {@code expected-values.json}; expected conversions follow
 * native's rules (design: µs → MS/SEC and NS → µs truncate toward zero, timestamp → DATE floors the
 * truncated µs value by day).
 */
@Timeout(900)
class TimestampEndToEndTest {

  private static final List<CodegenOptions.Mode> MODES =
      List.of(
          CodegenOptions.Mode.INTERPRETED, CodegenOptions.Mode.EAGER, CodegenOptions.Mode.ADAPTIVE);

  private static final long MICROS_PER_DAY = 86_400_000_000L;

  private static Path temporal;
  private static List<String> columnsN;
  private static List<LogicalTypeId> typesN;
  private static List<List<Object>> rowsN;
  private static List<String> columnsR;
  private static List<LogicalTypeId> typesR;
  private static List<List<Object>> rowsR;

  @BeforeAll
  @SuppressWarnings("unchecked")
  static void readExpectedValues() {
    Path root = NativeFixtures.path("node-scan/temporal-db");
    temporal = root.resolve("temporal-db");
    Map<String, Object> tables =
        (Map<String, Object>)
            ((Map<String, Object>)
                    BinderFixtures.MiniJson.parse(root.resolve("expected-values.json")))
                .get("tables");
    Map<String, Object> n = (Map<String, Object>) tables.get("N");
    columnsN = new ArrayList<>();
    typesN = new ArrayList<>();
    readColumns(n, columnsN, typesN);
    rowsN = longRows(n);
    Map<String, Object> r = (Map<String, Object>) tables.get("R");
    columnsR = new ArrayList<>();
    typesR = new ArrayList<>();
    readColumns(r, columnsR, typesR);
    rowsR = longRows(r);
  }

  @SuppressWarnings("unchecked")
  private static void readColumns(
      Map<String, Object> table, List<String> names, List<LogicalTypeId> types) {
    for (Object column : (List<Object>) table.get("columns")) {
      names.add((String) ((List<Object>) column).get(0));
      types.add(LogicalTypeId.valueOf((String) ((List<Object>) column).get(1)));
    }
  }

  @SuppressWarnings("unchecked")
  private static List<List<Object>> longRows(Map<String, Object> table) {
    List<List<Object>> out = new ArrayList<>();
    for (Object row : (List<Object>) table.get("rows")) {
      List<Object> values = new ArrayList<>();
      for (Object value : (List<Object>) row) {
        values.add(value == null ? null : ((Number) value).longValue());
      }
      out.add(values);
    }
    return out;
  }

  private static Database open(Path path, CodegenOptions.Mode mode, int threads) {
    return Database.open(
        path,
        TestDatabases.options(threads, 1L << 30, Duration.ofSeconds(20))
            .withCodegen(
                CodegenOptions.defaults()
                    .withMode(mode)
                    .withAdaptiveTimeBudget(java.time.Duration.ZERO)));
  }

  private static QueryResults.Rows run(Database database, String query, QueryParameters values) {
    try (Connection connection = database.connect()) {
      return QueryResults.materialize(connection.query(query, values));
    }
  }

  private static long queryBytes(Database database) {
    return database.memoryStatus().pool(MemoryPool.EXECUTION).currentBytes()
        + database.memoryStatus().pool(MemoryPool.CLIENT_RESULTS).currentBytes();
  }

  private static void assertQueryMemoryAt(Database database, long baseline) {
    long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
    while (queryBytes(database) != baseline && System.nanoTime() < deadline) {
      try {
        Thread.sleep(10);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        break;
      }
    }
    assertEquals(baseline, queryBytes(database), "query memory back at baseline");
  }

  /**
   * Runs {@code check} against {@code path} opened in every mode with 1 and 3 workers, and checks
   * that the query memory returns to its baseline afterwards.
   */
  private static void forEveryMode(Path path, Consumer<Database> check) {
    for (CodegenOptions.Mode mode : MODES) {
      for (int threads : new int[] {1, 3}) {
        try (Database database = open(path, mode, threads)) {
          long baseline = queryBytes(database);
          try {
            check.accept(database);
          } catch (RuntimeException | AssertionError failure) {
            throw new AssertionError(mode + ", " + threads + " workers", failure);
          }
          assertQueryMemoryAt(database, baseline);
        }
      }
    }
  }

  private static List<List<Object>> rows(QueryResults.Rows result) {
    List<List<Object>> out = new ArrayList<>();
    for (Object[] row : result.rows()) {
      out.add(Arrays.asList(row));
    }
    return out;
  }

  private static List<List<Object>> sorted(List<List<Object>> rows) {
    List<List<Object>> out = new ArrayList<>(rows);
    out.sort(BY_KEYS);
    return out;
  }

  /** Orders rows by their leading non-null {@code Long} cells. */
  private static final Comparator<List<Object>> BY_KEYS =
      (left, right) -> {
        for (int k = 0; k < Math.min(left.size(), right.size()); k++) {
          if (!(left.get(k) instanceof Long l) || !(right.get(k) instanceof Long r)) {
            break;
          }
          int compared = Long.compare(l, r);
          if (compared != 0) {
            return compared;
          }
        }
        return 0;
      };

  private static Long cellN(List<Object> row, String column) {
    return (Long) row.get(columnsN.indexOf(column));
  }

  /** {@code [id, f(column)]} for every row of {@code N}, null where the column is null. */
  private static List<Object> mapped(List<Object> row, String column, LongUnaryOperator f) {
    Long value = cellN(row, column);
    return Arrays.asList(value == null ? null : f.applyAsLong(value));
  }

  /**
   * Node-scan and rel-scan delta "Timestamps match native output", query part: every timestamp
   * property of node table {@code N} and relationship table {@code R} scans to its stored raw value
   * with its timestamp type, and {@code COUNT} of each column counts its non-null values.
   */
  @Test
  void scansOfEveryTimestampNodeAndRelationshipProperty() {
    StringBuilder nodeProjection = new StringBuilder("MATCH (n:N) RETURN ");
    StringBuilder counts = new StringBuilder("MATCH (n:N) RETURN ");
    List<Object> expectedCounts = new ArrayList<>();
    for (int c = 0; c < columnsN.size(); c++) {
      nodeProjection.append(c == 0 ? "" : ", ").append("n.").append(columnsN.get(c));
      counts.append(c == 0 ? "" : ", ").append("count(n.").append(columnsN.get(c)).append(')');
      long nonNull = 0;
      for (List<Object> row : rowsN) {
        nonNull += row.get(c) == null ? 0 : 1;
      }
      expectedCounts.add(nonNull);
    }
    List<List<Object>> expectedN = sorted(rowsN);
    List<List<Object>> expectedR = sorted(rowsR);
    String relProjection =
        "MATCH (a:N)-[e:R]->(b:N) RETURN a.id, b.id, e.ts, e.sec, e.ms, e.ns, e.tz";
    forEveryMode(
        temporal,
        database -> {
          try (QueryResults.Rows result =
              run(database, nodeProjection.toString(), QueryParameters.empty())) {
            assertEquals(typesN, result.types(), "node column types");
            assertEquals(expectedN, sorted(rows(result)), "node rows");
          }
          try (QueryResults.Rows result = run(database, relProjection, QueryParameters.empty())) {
            assertEquals(typesR, result.types(), "relationship column types");
            assertEquals(expectedR, sorted(rows(result)), "relationship rows");
          }
          try (QueryResults.Rows result =
              run(database, counts.toString(), QueryParameters.empty())) {
            assertEquals(List.of(expectedCounts), rows(result), "counts");
          }
        });
  }

  /**
   * Explicit casts between the units over stored values before and after the epoch: SEC and MS
   * scale to µs, NS truncates toward zero, TZ keeps its bits, µs truncates to SEC and MS, scales to
   * NS, and floors by day to DATE (NS truncates to µs first). Every cell is checked.
   */
  /**
   * A TIMESTAMP primary key has no readable native index (the accepted index key matrix; design
   * I9): the key filter scans, never reads native index pages, and returns native's row (key 3 of
   * {@code K} is 2020-01-01).
   */
  @Test
  void aTimestampPrimaryKeyFilterScans() {
    String query = "MATCH (k:K) WHERE k.k = timestamp('2020-01-01') RETURN k.k, k.v";
    forEveryMode(
        temporal,
        database -> {
          QueryResults.Rows result = run(database, query, QueryParameters.empty());
          assertEquals(List.of(Arrays.<Object>asList(1577836800000000L, 3L)), rows(result));
          assertFalse(result.renderProfile().contains("indexMode=NATIVE"), result.renderProfile());
        });
  }

  @Test
  void explicitCastsBetweenUnits() {
    String query =
        "MATCH (n:N) RETURN n.id,"
            + " CAST(n.sec_neg AS TIMESTAMP), CAST(n.ms_neg AS TIMESTAMP),"
            + " CAST(n.ns_mix AS TIMESTAMP), CAST(n.tz_neg AS TIMESTAMP),"
            + " CAST(n.ts_neg AS TIMESTAMP_SEC), CAST(n.ts_mix AS TIMESTAMP_MS),"
            + " CAST(n.ts_neg AS TIMESTAMP_NS), CAST(n.ts_pos AS TIMESTAMP_TZ),"
            + " CAST(n.ts_neg AS DATE), CAST(n.ns_mix AS DATE), CAST(n.ms_neg AS DATE)";
    List<List<Object>> expected = new ArrayList<>();
    for (List<Object> row : rowsN) {
      List<Object> out = new ArrayList<>();
      out.add(cellN(row, "id"));
      out.addAll(mapped(row, "sec_neg", v -> Math.multiplyExact(v, 1_000_000L)));
      out.addAll(mapped(row, "ms_neg", v -> Math.multiplyExact(v, 1000L)));
      out.addAll(mapped(row, "ns_mix", v -> v / 1000));
      out.addAll(mapped(row, "tz_neg", v -> v));
      out.addAll(mapped(row, "ts_neg", v -> v / 1_000_000));
      out.addAll(mapped(row, "ts_mix", v -> v / 1000));
      out.addAll(mapped(row, "ts_neg", v -> Math.multiplyExact(v, 1000L)));
      out.addAll(mapped(row, "ts_pos", v -> v));
      out.addAll(mapped(row, "ts_neg", v -> Math.floorDiv(v, MICROS_PER_DAY)));
      out.addAll(mapped(row, "ns_mix", v -> Math.floorDiv(v / 1000, MICROS_PER_DAY)));
      out.addAll(mapped(row, "ms_neg", v -> Math.floorDiv(v * 1000, MICROS_PER_DAY)));
      expected.add(out);
    }
    List<List<Object>> want = sorted(expected);
    List<LogicalTypeId> types =
        List.of(
            LogicalTypeId.INT64,
            LogicalTypeId.TIMESTAMP,
            LogicalTypeId.TIMESTAMP,
            LogicalTypeId.TIMESTAMP,
            LogicalTypeId.TIMESTAMP,
            LogicalTypeId.TIMESTAMP_SEC,
            LogicalTypeId.TIMESTAMP_MS,
            LogicalTypeId.TIMESTAMP_NS,
            LogicalTypeId.TIMESTAMP_TZ,
            LogicalTypeId.DATE,
            LogicalTypeId.DATE,
            LogicalTypeId.DATE);
    forEveryMode(
        temporal,
        database -> {
          try (QueryResults.Rows result = run(database, query, QueryParameters.empty())) {
            assertEquals(types, result.types());
            List<List<Object>> actual = new ArrayList<>();
            for (List<Object> row : rows(result)) {
              List<Object> normalized = new ArrayList<>(row);
              // DATE cells read back as day numbers of any integral boxing.
              for (int c = 9; c < normalized.size(); c++) {
                if (normalized.get(c) instanceof Number number) {
                  normalized.set(c, number.longValue());
                }
              }
              actual.add(normalized);
            }
            assertEquals(want, sorted(actual));
          }
        });
  }

  /**
   * A cast whose scaling leaves the {@code INT64} range fails the query in every mode with the
   * checked multiplication's message, and the query memory returns to its baseline; the same
   * database then runs the next query.
   */
  @Test
  void aFailingCastLeavesTheCountersAtBaseline() {
    long expectedCount = 0;
    for (List<Object> row : rowsN) {
      expectedCount += cellN(row, "sec_pos") == null ? 0 : 1;
    }
    long count = expectedCount;
    for (String[] failing :
        new String[][] {
          {"MATCH (n:N) RETURN n.id, CAST(n.sec_full AS TIMESTAMP)", " * 1000000 is not within"},
          {"MATCH (n:N) RETURN n.id, CAST(n.ts_full AS TIMESTAMP_NS)", " * 1000 is not within"},
          {"MATCH (n:N) WHERE CAST(n.ms_full AS TIMESTAMP) > n.ts_pos RETURN n.id", " * 1000 is"}
        }) {
      forEveryMode(
          temporal,
          database -> {
            RuntimeException failure =
                assertThrows(
                    RuntimeException.class,
                    () -> run(database, failing[0], QueryParameters.empty()).close());
            assertNotNull(failure.getMessage(), failing[0]);
            assertTrue(
                failure.getMessage().contains(failing[1]) && failure.getMessage().contains("INT64"),
                failing[0] + ": " + failure.getMessage());
            try (QueryResults.Rows result =
                run(
                    database,
                    "MATCH (n:N) RETURN count(CAST(n.sec_pos AS TIMESTAMP))",
                    QueryParameters.empty())) {
              assertEquals(List.of(List.of(count)), rows(result), "after " + failing[0]);
            }
          });
    }
  }

  /**
   * Mixed comparisons over stored values: {@code TIMESTAMP_NS} against {@code TIMESTAMP} compares
   * after truncating to µs (design P9), {@code DATE} against {@code TIMESTAMP} casts the date, and
   * {@code TIMESTAMP_NS} against {@code TIMESTAMP_MS} compares in NS.
   */
  @Test
  void mixedDateTimestampAndNanosecondComparisons() {
    String query =
        "MATCH (n:N) WHERE n.ns_mix >= n.ts_mix AND CAST(n.ts_neg AS DATE) < n.ts_neg"
            + " AND n.ns_mix > n.ms_mix RETURN n.id";
    List<List<Object>> expected = new ArrayList<>();
    for (List<Object> row : rowsN) {
      Long ns = cellN(row, "ns_mix");
      Long ts = cellN(row, "ts_mix");
      Long tsNeg = cellN(row, "ts_neg");
      Long ms = cellN(row, "ms_mix");
      if (ns == null || ts == null || tsNeg == null || ms == null) {
        continue;
      }
      if (ns / 1000 >= ts
          && Math.floorDiv(tsNeg, MICROS_PER_DAY) * MICROS_PER_DAY < tsNeg
          && ns > ms * 1_000_000) {
        expected.add(List.of(cellN(row, "id")));
      }
    }
    assertTrue(expected.size() > 10, "rows " + expected.size());
    List<List<Object>> want = sorted(expected);
    forEveryMode(
        temporal,
        database -> {
          try (QueryResults.Rows result = run(database, query, QueryParameters.empty())) {
            assertEquals(want, sorted(rows(result)));
          }
        });
  }

  /**
   * Parameters of all five timestamp types, each compared with a stored column of its type and
   * returned: the count matches the stored values and the parameter keeps its type and raw value.
   */
  @Test
  void timestampParametersOfEveryType() {
    record Case(String column, LogicalTypeId type, long raw, QueryParameters values) {}
    List<Case> cases =
        List.of(
            new Case(
                "ts_pos",
                LogicalTypeId.TIMESTAMP,
                1_577_836_800_007_000L,
                QueryParameters.empty()
                    .withTimestamp("t", LocalDateTime.parse("2020-01-01T00:00:00.007"))),
            new Case(
                "sec_pos",
                LogicalTypeId.TIMESTAMP_SEC,
                1_577_844_000L,
                QueryParameters.empty()
                    .withTimestampSec("t", LocalDateTime.parse("2020-01-01T02:00:00"))),
            new Case(
                "ms_pos",
                LogicalTypeId.TIMESTAMP_MS,
                1_577_836_807_000L,
                QueryParameters.empty()
                    .withTimestampMs("t", LocalDateTime.parse("2020-01-01T00:00:07"))),
            new Case(
                "ns_pos",
                LogicalTypeId.TIMESTAMP_NS,
                1_577_836_800_000_007_000L,
                QueryParameters.empty()
                    .withTimestampNs("t", LocalDateTime.parse("2020-01-01T00:00:00.000007"))),
            new Case(
                "tz_pos",
                LogicalTypeId.TIMESTAMP_TZ,
                1_577_836_800_007_000L,
                QueryParameters.empty()
                    .withTimestampTz("t", Instant.parse("2020-01-01T00:00:00.007Z"))));
    Map<String, Long> expectedCounts = new HashMap<>();
    for (Case c : cases) {
      long count = 0;
      for (List<Object> row : rowsN) {
        Long value = cellN(row, c.column());
        count += value != null && value >= c.raw() ? 1 : 0;
      }
      assertTrue(count > 0 && count < rowsN.size(), c.column() + " count " + count);
      expectedCounts.put(c.column(), count);
    }
    forEveryMode(
        temporal,
        database -> {
          for (Case c : cases) {
            try (QueryResults.Rows result =
                run(
                    database,
                    "MATCH (n:N) WHERE n." + c.column() + " >= $t RETURN count(*), $t",
                    c.values())) {
              assertEquals(
                  List.of(Arrays.asList(expectedCounts.get(c.column()), c.raw())),
                  rows(result),
                  c.column());
              assertEquals(c.type(), result.columnType(1), c.column());
            }
          }
        });
  }

  /**
   * Proposal motivation: {@code MATCH (p:Person) RETURN p} over the benchmark fixture executes, its
   * node type carries {@code creationDate} as {@code TIMESTAMP}, and every node value's {@code
   * creationDate} field equals the projected property.
   */
  @Test
  void personNodeValuesCarryTheirTimestampProperty() {
    Path benchmark = NativeFixtures.benchmarkDatabase();
    forEveryMode(
        benchmark,
        database -> {
          Map<Long, Long> creationDates = new HashMap<>();
          try (QueryResults.Rows result =
              run(
                  database,
                  "MATCH (p:Person) RETURN p.ID, p.creationDate",
                  QueryParameters.empty())) {
            assertEquals(LogicalTypeId.TIMESTAMP, result.columnType(1));
            for (Object[] row : result.rows()) {
              creationDates.put((Long) row[0], (Long) row[1]);
            }
          }
          assertTrue(creationDates.size() > 100, "persons " + creationDates.size());
          try (Connection connection = database.connect()) {
            QueryResult query = connection.query("MATCH (p:Person) RETURN p");
            LogicalType node = query.columnLogicalType(0);
            try (QueryResults.Rows result = QueryResults.materialize(query)) {
              assertEquals(LogicalTypeId.NODE, node.id());
              List<LogicalType.StructField> fields =
                  ((LogicalType.StructTypeInfo) node.extraTypeInfo()).fields();
              int id = -1;
              int creationDate = -1;
              for (int f = 0; f < fields.size(); f++) {
                if (fields.get(f).name().equals("ID")) {
                  id = f;
                } else if (fields.get(f).name().equals("creationDate")) {
                  creationDate = f;
                  assertEquals(LogicalTypeId.TIMESTAMP, fields.get(f).type().id());
                }
              }
              assertTrue(id >= 0 && creationDate >= 0, fields.toString());
              assertEquals(creationDates.size(), result.rowCount());
              Map<Long, Long> fromNodes = new HashMap<>();
              for (Object[] row : result.rows()) {
                List<Object> values = ((NestedTestValues.Struct) row[0]).fields();
                fromNodes.put((Long) values.get(id), (Long) values.get(creationDate));
              }
              assertEquals(creationDates, fromNodes);
            }
          }
        });
  }
}
