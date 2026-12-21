package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.main.binder.BinderFixtures;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.MathContext;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Integer widths end to end over the native fixture {@code int-widths-db}, with 1 and 3 workers in
 * interpreted, eager and adaptive execution; every query also returns the database's query memory
 * to its baseline. Expected values come from the fixture's committed {@code expected-values.json},
 * which the generator verified against native's rows, computed here with {@link BigInteger}. The
 * primary-key lookups of {@code index-int-keys-db} are in {@link SerialKeyIndexLookupTest}.
 */
@Timeout(600)
class IntegerWidthQueriesTest {

  private static final List<CodegenOptions.Mode> MODES =
      List.of(
          CodegenOptions.Mode.INTERPRETED, CodegenOptions.Mode.EAGER, CodegenOptions.Mode.ADAPTIVE);

  private static Path widths;
  private static List<String> columns;
  private static List<LogicalTypeId> types;

  /** Live rows of table I: each cell's exact value, or null. */
  private static List<List<BigInteger>> rows;

  @BeforeAll
  @SuppressWarnings("unchecked")
  static void readExpectedValues() {
    Path root = NativeFixtures.root();
    widths = root.resolve("node-scan/int-widths-db/int-widths-db");
    Map<String, Object> document =
        (Map<String, Object>)
            BinderFixtures.MiniJson.parse(
                root.resolve("node-scan/int-widths-db/expected-values.json"));
    columns = new ArrayList<>();
    types = new ArrayList<>();
    for (Object column : (List<Object>) document.get("columns")) {
      columns.add((String) ((List<Object>) column).get(0));
      types.add(LogicalTypeId.valueOf((String) ((List<Object>) column).get(1)));
    }
    rows = new ArrayList<>();
    for (Object row : (List<Object>) document.get("rows")) {
      List<BigInteger> values = new ArrayList<>();
      for (Object value : (List<Object>) row) {
        values.add(value == null ? null : new BigInteger((String) value));
      }
      rows.add(values);
    }
  }

  private static BigInteger cell(List<BigInteger> row, String column) {
    return row.get(columns.indexOf(column));
  }

  static Database open(Path path, CodegenOptions.Mode mode, int threads) {
    return Database.open(
        path,
        TestDatabases.options(threads, 1L << 30, Duration.ofSeconds(20))
            .withCodegen(
                CodegenOptions.defaults()
                    .withMode(mode)
                    .withAdaptiveTimeBudget(java.time.Duration.ZERO)));
  }

  /** A result value as an exact integer or a double, in the column's own type. */
  private static Object exact(Object value, LogicalTypeId type) {
    if (value == null || value instanceof Double) {
      return value;
    }
    if (value instanceof BigInteger big) {
      return big;
    }
    long bits = (Long) value;
    return type == LogicalTypeId.UINT64
        ? new BigInteger(Long.toUnsignedString(bits))
        : BigInteger.valueOf(bits);
  }

  record Outcome(List<List<Object>> rows, String profile, long generatedBatches) {}

  static Outcome run(Database database, String query, QueryParameters parameters) {
    try (Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare(query, parameters);
      try (QueryResults.Rows result =
          QueryResults.materialize(connection.execute(statement, parameters))) {
        List<List<Object>> out = new ArrayList<>();
        for (Object[] row : result.rows()) {
          List<Object> values = new ArrayList<>();
          for (int c = 0; c < row.length; c++) {
            values.add(exact(row[c], result.types().get(c)));
          }
          out.add(values);
        }
        return new Outcome(
            out,
            result.renderProfile(),
            CodegenModesTest.generatedBatches(result.profile(), statement.codegenStatus()));
      }
    }
  }

  /** Runs {@code query} in every mode and worker count; each run's sorted rows must be equal. */
  static List<String> assertRows(Path path, String query, List<String> expected) {
    return assertRows(path, query, QueryParameters.empty(), expected);
  }

  private static List<String> assertRows(
      Path path, String query, QueryParameters parameters, List<String> expected) {
    List<String> sortedExpected = new ArrayList<>(expected);
    sortedExpected.sort(null);
    for (CodegenOptions.Mode mode : MODES) {
      for (int threads : new int[] {1, 3}) {
        try (Database database = open(path, mode, threads)) {
          long baseline = queryBytes(database);
          List<String> actual = new ArrayList<>();
          for (List<Object> row : run(database, query, parameters).rows()) {
            actual.add(row.toString());
          }
          actual.sort(null);
          assertEquals(sortedExpected, actual, mode + ", " + threads + " workers: " + query);
          assertQueryMemoryAt(database, baseline);
        }
      }
    }
    return sortedExpected;
  }

  static String row(Object... values) {
    return java.util.Arrays.asList(values).toString();
  }

  /** The rows of every live row's id and {@code value}, skipping null values. */
  private static List<String> projected(Function<List<BigInteger>, BigInteger> value) {
    List<String> out = new ArrayList<>();
    for (List<BigInteger> row : rows) {
      out.add(row(cell(row, "id"), value.apply(row)));
    }
    return out;
  }

  private static BigInteger nullSafe(
      BigInteger a, BigInteger b, Function<BigInteger, BigInteger> f) {
    return a == null || b == null ? null : f.apply(a);
  }

  @Test
  void projectionsAndArithmeticOverEveryWidth() {
    assertRows(
        widths,
        "MATCH (n:I) RETURN n.id, n.int8_neg * CAST(2 AS INT8)",
        projected(
            r ->
                cell(r, "int8_neg") == null ? null : cell(r, "int8_neg").multiply(BigInteger.TWO)));
    assertRows(
        widths,
        "MATCH (n:I) RETURN n.id, n.uint32_pos - CAST(1 AS UINT32)",
        projected(
            r ->
                cell(r, "uint32_pos") == null
                    ? null
                    : cell(r, "uint32_pos").subtract(BigInteger.ONE)));
    assertRows(
        widths,
        "MATCH (n:I) RETURN n.id, n.uint64_full / CAST(2 AS UINT64)",
        projected(
            r ->
                cell(r, "uint64_full") == null
                    ? null
                    : cell(r, "uint64_full").divide(BigInteger.TWO)));
    assertRows(
        widths,
        "MATCH (n:I) RETURN n.id, n.int32_mix % CAST(7 AS INT32)",
        projected(r -> nullable(cell(r, "int32_mix"), v -> v.remainder(BigInteger.valueOf(7)))));
    // Unsigned negation is checked: 0 negates to 0, and every other value
    // fails with the message of 0 - x, where native wraps.
    assertRows(
        widths,
        "MATCH (n:I) WHERE n.uint8_pos = CAST(0 AS UINT8) OR n.uint8_pos IS NULL"
            + " RETURN n.id, -n.uint8_pos",
        rows.stream()
            .filter(r -> cell(r, "uint8_pos") == null || cell(r, "uint8_pos").signum() == 0)
            .map(r -> row(cell(r, "id"), cell(r, "uint8_pos")))
            .toList());
    for (CodegenOptions.Mode mode : MODES) {
      try (Database database = open(widths, mode, 1)) {
        String message =
            assertThrows(
                    RuntimeException.class,
                    () ->
                        run(
                            database,
                            "MATCH (n:I) WHERE n.uint8_pos > CAST(0 AS UINT8) RETURN -n.uint8_pos",
                            QueryParameters.empty()))
                .getMessage();
        assertTrue(
            message.contains("Value 0 - ") && message.contains(" is not within UINT8 range."),
            mode + ": " + message);
      }
    }
    assertRows(
        widths,
        "MATCH (n:I) RETURN n.id, n.int16_mix + n.int16_neg",
        projected(
            r ->
                nullSafe(
                    cell(r, "int16_mix"), cell(r, "int16_neg"), v -> v.add(cell(r, "int16_neg")))));
  }

  /**
   * The kernel-emitter scenario "Constant divisors use their reciprocal": a signed division or
   * remainder by a constant over the full range of every signed width, nulls included, returns the
   * truncated quotient and the dividend-signed remainder in every mode, and the eager stage that
   * computes it runs generated.
   */
  @Test
  void constantDivisorsOverTheFullRangeOfEverySignedWidth() {
    String[][] widthsAndTypes = {
      {"int64_full", "INT64"},
      {"int32_full", "INT32"},
      {"int16_full", "INT16"},
      {"int8_full", "INT8"}
    };
    for (String[] column : widthsAndTypes) {
      for (int divisor : new int[] {7, -3, 16, 100}) {
        BigInteger d = BigInteger.valueOf(divisor);
        String cast = "CAST(" + divisor + " AS " + column[1] + ")";
        assertRows(
            widths,
            "MATCH (n:I) RETURN n.id, n."
                + column[0]
                + " / "
                + cast
                + ", n."
                + column[0]
                + " % "
                + cast,
            rows.stream()
                .map(
                    r -> {
                      BigInteger x = cell(r, column[0]);
                      return x == null
                          ? row(cell(r, "id"), null, null)
                          : row(cell(r, "id"), x.divide(d), x.remainder(d));
                    })
                .toList());
      }
    }
    try (Database database = open(widths, CodegenOptions.Mode.EAGER, 1)) {
      long generated =
          run(
                  database,
                  "MATCH (n:I) RETURN n.int64_full % CAST(7 AS INT64)",
                  QueryParameters.empty())
              .generatedBatches();
      assertTrue(generated > 0, "the remainder by a constant ran generated");
    }
  }

  /**
   * The query-specific-simd scenario "Narrow filter and projection": the unsigned filter keeps
   * values above 127, runs generated in eager mode, and the overflowing projection fails with the
   * scalar evaluators' error.
   */
  @Test
  void aNarrowFilterAndProjectionRunGeneratedAndUnsigned() {
    String query = "MATCH (n:I) WHERE n.uint8_full > CAST(100 AS UINT8) RETURN n.id, n.int8_neg";
    List<String> expected = new ArrayList<>();
    for (List<BigInteger> r : rows) {
      BigInteger u8 = cell(r, "uint8_full");
      if (u8 != null && u8.intValue() > 100) {
        expected.add(row(cell(r, "id"), cell(r, "int8_neg")));
      }
    }
    assertFalse(expected.isEmpty());
    assertRows(widths, query, expected);
    try (Database database = open(widths, CodegenOptions.Mode.EAGER, 1)) {
      assertTrue(run(database, query, QueryParameters.empty()).generatedBatches() > 0);
    }
    String overflow =
        "MATCH (n:I) WHERE n.uint8_full > CAST(100 AS UINT8) RETURN n.int16_full * n.int16_full";
    String scalar = null;
    for (CodegenOptions.Mode mode : MODES) {
      try (Database database = open(widths, mode, 1)) {
        long baseline = queryBytes(database);
        String message =
            assertThrows(
                    RuntimeException.class, () -> run(database, overflow, QueryParameters.empty()))
                .getMessage();
        assertTrue(message.contains("is not within INT16 range."), mode + ": " + message);
        scalar = scalar == null ? message : scalar;
        assertEquals(scalar, message, mode + " reports the scalar evaluators' error");
        assertQueryMemoryAt(database, baseline);
      }
    }
  }

  @Test
  void implicitAndExplicitCasts() {
    long fives =
        rows.stream().filter(r -> BigInteger.valueOf(5).equals(cell(r, "int8_mix"))).count();
    assertRows(
        widths,
        "MATCH (n:I) WHERE n.int8_mix = 5 RETURN count(*)",
        List.of(row(BigInteger.valueOf(fives))));
    assertRows(
        widths,
        "MATCH (n:I) RETURN n.id, to_int16(n.int8_mix), CAST(n.uint16_pos AS INT64)",
        rowsOf(
            r ->
                java.util.Arrays.asList(
                    nullable(cell(r, "int8_mix"), v -> v),
                    nullable(cell(r, "uint16_pos"), v -> v))));
  }

  @Test
  void groupingDistinctAndOrderingOnUnsignedKeys() {
    for (String key : List.of("uint8_full", "uint16_pos", "uint64_full", "int8_neg")) {
      String property = "n." + key;
      Map<BigInteger, Long> counts =
          new TreeMap<>(java.util.Comparator.nullsFirst(java.util.Comparator.naturalOrder()));
      for (List<BigInteger> r : rows) {
        counts.merge(cell(r, key), 1L, Long::sum);
      }
      List<String> grouped = new ArrayList<>();
      List<String> distinct = new ArrayList<>();
      for (var entry : counts.entrySet()) {
        grouped.add(row(entry.getKey(), BigInteger.valueOf(entry.getValue())));
        distinct.add(row(entry.getKey()));
      }
      // Each value forms its own group, also where an unsigned value shares the byte pattern of a
      // signed one (UINT8 255 and INT8 -1, UINT64 2^64 - 1).
      assertRows(widths, "MATCH (n:I) RETURN " + property + ", count(*)", grouped);
      assertRows(widths, "MATCH (n:I) RETURN DISTINCT " + property, distinct);
    }
    List<BigInteger> u64 = new ArrayList<>();
    for (List<BigInteger> r : rows) {
      if (cell(r, "uint64_full") != null) {
        u64.add(cell(r, "uint64_full"));
      }
    }
    u64.sort(java.util.Comparator.reverseOrder());
    List<String> top = new ArrayList<>();
    for (BigInteger value : u64.subList(0, 5)) {
      top.add(row(value));
    }
    // ORDER BY results keep their order: compare without sorting.
    for (CodegenOptions.Mode mode : MODES) {
      for (int threads : new int[] {1, 3}) {
        try (Database database = open(widths, mode, threads)) {
          List<String> actual = new ArrayList<>();
          for (List<Object> r :
              run(
                      database,
                      "MATCH (n:I) WHERE n.uint64_full IS NOT NULL RETURN n.uint64_full ORDER BY"
                          + " n.uint64_full DESC LIMIT 5",
                      QueryParameters.empty())
                  .rows()) {
            actual.add(r.toString());
          }
          assertEquals(top, actual, mode + ", " + threads);
        }
      }
    }
  }

  @Test
  void aggregatesPerWidth() {
    for (String key :
        List.of("int8_mix", "int16_neg", "int32_pos", "uint8_full", "uint32_full", "uint64_pos")) {
      List<BigInteger> values = new ArrayList<>();
      for (List<BigInteger> r : rows) {
        if (cell(r, key) != null) {
          values.add(cell(r, key));
        }
      }
      BigInteger min = values.stream().min(BigInteger::compareTo).orElseThrow();
      BigInteger max = values.stream().max(BigInteger::compareTo).orElseThrow();
      BigInteger sum = values.stream().reduce(BigInteger.ZERO, BigInteger::add);
      double avg =
          new BigDecimal(sum)
              .divide(new BigDecimal(values.size()), MathContext.DECIMAL128)
              .doubleValue();
      String property = "n." + key;
      boolean unsigned = key.startsWith("uint");
      String query =
          "MATCH (n:I) RETURN MIN("
              + property
              + "), MAX("
              + property
              + "), AVG("
              + property
              + ")"
              + (unsigned ? "" : ", SUM(" + property + ")");
      for (CodegenOptions.Mode mode : MODES) {
        for (int threads : new int[] {1, 3}) {
          try (Database database = open(widths, mode, threads)) {
            List<Object> result = run(database, query, QueryParameters.empty()).rows().getFirst();
            assertEquals(min, result.get(0), key + " MIN");
            assertEquals(max, result.get(1), key + " MAX");
            assertEquals(avg, (Double) result.get(2), Math.abs(avg) * 1e-15, key + " AVG");
            if (!unsigned) {
              assertEquals(sum, result.get(3), key + " SUM");
            }
          }
        }
      }
    }
  }

  @Test
  void aNarrowParameter() {
    long minusOnes =
        rows.stream().filter(r -> BigInteger.valueOf(-1).equals(cell(r, "int8_neg"))).count();
    assertRows(
        widths,
        "MATCH (n:I) WHERE n.int8_neg = $p RETURN count(*)",
        QueryParameters.empty().withInt8("p", -1),
        List.of(row(BigInteger.valueOf(minusOnes))));
  }

  @Test
  void anOverflowFailsAndReleasesEverything() {
    for (CodegenOptions.Mode mode : MODES) {
      for (int threads : new int[] {1, 3}) {
        try (Database database = open(widths, mode, threads)) {
          long baseline = queryBytes(database);
          String message =
              assertThrows(
                      RuntimeException.class,
                      () ->
                          run(
                              database,
                              "MATCH (n:I) RETURN n.uint8_full + n.uint8_full",
                              QueryParameters.empty()))
                  .getMessage();
          assertTrue(message.contains("is not within UINT8 range."), mode + ": " + message);
          assertQueryMemoryAt(database, baseline);
        }
      }
    }
  }

  /** The execution and client-result pools' bytes; the page cache keeps what it read. */
  private static long queryBytes(Database database) {
    return database.memoryStatus().pool(MemoryPool.EXECUTION).currentBytes()
        + database.memoryStatus().pool(MemoryPool.CLIENT_RESULTS).currentBytes();
  }

  /** Waits a bounded time for a finished or failed query's memory to return to {@code baseline}. */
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

  private static List<String> rowsOf(Function<List<BigInteger>, List<BigInteger>> values) {
    List<String> out = new ArrayList<>();
    for (List<BigInteger> r : rows) {
      List<Object> cells = new ArrayList<>();
      cells.add(cell(r, "id"));
      cells.addAll(values.apply(r));
      out.add(cells.toString());
    }
    return out;
  }

  private static BigInteger nullable(BigInteger value, Function<BigInteger, BigInteger> f) {
    return value == null ? null : f.apply(value);
  }
}
