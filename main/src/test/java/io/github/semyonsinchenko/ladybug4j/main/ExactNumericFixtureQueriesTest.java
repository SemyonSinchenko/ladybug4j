package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.main.binder.BinderFixtures;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Exact numerics end to end over the native fixture {@code exact-db}, with 1 and 3 workers in
 * interpreted, eager and adaptive execution. Cells compare as native's value text: integers in
 * decimal, decimals with their point {@code s} digits from the end. Stored values come from the
 * fixture's {@code expected-values.json} and {@code api-captures.json}, which the generator
 * verified against native's liblbug rows.
 */
@Timeout(900)
class ExactNumericFixtureQueriesTest {

  private static final List<CodegenOptions.Mode> MODES =
      List.of(
          CodegenOptions.Mode.INTERPRETED, CodegenOptions.Mode.EAGER, CodegenOptions.Mode.ADAPTIVE);

  private static Path exact;
  private static List<String> columnsN;
  private static List<List<String>> rowsN;
  private static List<List<String>> rowsX;
  private static Map<String, Object> captures;

  @BeforeAll
  @SuppressWarnings("unchecked")
  static void readExpectedValues() {
    Path root = NativeFixtures.path("node-scan/exact-db");
    exact = root.resolve("exact-db");
    Map<String, Object> document =
        (Map<String, Object>) BinderFixtures.MiniJson.parse(root.resolve("expected-values.json"));
    Map<String, Object> tables = (Map<String, Object>) document.get("tables");
    Map<String, Object> n = (Map<String, Object>) tables.get("N");
    columnsN = new ArrayList<>();
    for (Object column : (List<Object>) n.get("columns")) {
      columnsN.add((String) ((List<Object>) column).get(0));
    }
    rowsN = strings((List<Object>) n.get("rows"));
    rowsX = strings((List<Object>) ((Map<String, Object>) tables.get("X")).get("rows"));
    captures =
        (Map<String, Object>)
            ((Map<String, Object>) BinderFixtures.MiniJson.parse(root.resolve("api-captures.json")))
                .get("results");
  }

  @SuppressWarnings("unchecked")
  private static List<List<String>> strings(List<Object> rows) {
    List<List<String>> out = new ArrayList<>();
    for (Object row : rows) {
      List<String> values = new ArrayList<>();
      for (Object value : (List<Object>) row) {
        values.add((String) value);
      }
      out.add(values);
    }
    return out;
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> capture(String label) {
    return (Map<String, Object>) captures.get(label);
  }

  @SuppressWarnings("unchecked")
  private static List<List<String>> captured(String label) {
    return strings((List<Object>) capture(label).get("rows"));
  }

  private static Database open(CodegenOptions.Mode mode, int threads) {
    return Database.open(
        exact,
        TestDatabases.options(threads, 1L << 30, Duration.ofSeconds(20))
            .withCodegen(
                CodegenOptions.defaults()
                    .withMode(mode)
                    .withAdaptiveTimeBudget(java.time.Duration.ZERO)));
  }

  /** Native's value text of a result cell. */
  private static String text(Object value) {
    return switch (value) {
      case null -> null;
      case BigDecimal decimal -> decimal.toPlainString();
      default -> value.toString();
    };
  }

  private record Outcome(List<List<String>> rows, String profile) {}

  private static Outcome run(Database database, String query, QueryParameters parameters) {
    try (Connection connection = database.connect();
        QueryResults.Rows result = QueryResults.materialize(connection.query(query, parameters))) {
      List<List<String>> out = new ArrayList<>();
      for (Object[] row : result.rows()) {
        List<String> values = new ArrayList<>();
        for (Object value : row) {
          values.add(text(value));
        }
        out.add(values);
      }
      return new Outcome(out, result.renderProfile());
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
   * The rows of {@code query} in every mode with 1 and 3 workers, each checked by {@code check}.
   */
  private static void forEveryMode(
      String query, QueryParameters parameters, java.util.function.Consumer<Outcome> check) {
    for (CodegenOptions.Mode mode : MODES) {
      for (int threads : new int[] {1, 3}) {
        try (Database database = open(mode, threads)) {
          long baseline = queryBytes(database);
          Outcome outcome;
          try {
            outcome = run(database, query, parameters);
          } catch (RuntimeException | AssertionError failure) {
            throw new AssertionError(mode + ", " + threads + " workers: " + query, failure);
          }
          try {
            check.accept(outcome);
          } catch (AssertionError failure) {
            throw new AssertionError(mode + ", " + threads + " workers: " + query, failure);
          }
          assertQueryMemoryAt(database, baseline);
        }
      }
    }
  }

  private static void assertRows(
      String query, QueryParameters parameters, List<List<String>> expected, boolean ordered) {
    List<String> want = render(expected, ordered);
    forEveryMode(query, parameters, outcome -> assertEquals(want, render(outcome.rows(), ordered)));
  }

  private static void assertRows(String query, List<List<String>> expected) {
    assertRows(query, QueryParameters.empty(), expected, false);
  }

  private static void assertFails(String query, String message) {
    for (CodegenOptions.Mode mode : MODES) {
      for (int threads : new int[] {1, 3}) {
        try (Database database = open(mode, threads)) {
          long baseline = queryBytes(database);
          String failure =
              assertThrows(
                      RuntimeException.class, () -> run(database, query, QueryParameters.empty()))
                  .getMessage();
          assertTrue(failure.contains(message), mode + ", " + threads + ": " + failure);
          assertQueryMemoryAt(database, baseline);
        }
      }
    }
  }

  private static List<String> render(List<List<String>> rows, boolean ordered) {
    List<String> out = new ArrayList<>();
    for (List<String> row : rows) {
      out.add(row.toString());
    }
    if (!ordered) {
      out.sort(null);
    }
    return out;
  }

  private static String cell(List<String> row, String column) {
    return row.get(columnsN.indexOf(column));
  }

  private static BigDecimal decimal(List<String> row, String column) {
    String text = cell(row, column);
    return text == null ? null : new BigDecimal(text);
  }

  private static BigInteger integer(List<String> row, String column) {
    String text = cell(row, column);
    return text == null ? null : new BigInteger(text);
  }

  /**
   * A UINT128 column has no export, so {@code Connection} rejects it as a result column: queries
   * return its high and low words as INT128 columns, and {@link #joinWords} recovers the value.
   */
  private static String words(String column) {
    return "CAST("
        + column
        + " / CAST(18446744073709551616 AS UINT128) AS INT128), CAST("
        + column
        + " % CAST(18446744073709551616 AS UINT128) AS INT128)";
  }

  /** {@code row} with the word pairs starting at {@code firsts} joined back into UINT128 text. */
  private static List<String> joinWords(List<String> row, int... firsts) {
    List<String> out = new ArrayList<>();
    int next = 0;
    for (int c = 0; c < row.size(); c++) {
      if (next < firsts.length && firsts[next] == c) {
        String high = row.get(c);
        String low = row.get(c + 1);
        out.add(
            high == null
                ? null
                : new BigInteger(high).shiftLeft(64).add(new BigInteger(low)).toString());
        c++;
        next++;
      } else {
        out.add(row.get(c));
      }
    }
    return out;
  }

  /** {@code rows} with their word pairs joined. */
  private static List<List<String>> joined(List<List<String>> rows, int... firsts) {
    List<List<String>> out = new ArrayList<>();
    for (List<String> row : rows) {
      out.add(joinWords(row, firsts));
    }
    return out;
  }

  /** A decimal's value as text without trailing zeros, so results of any scale compare. */
  private static String number(String text) {
    return text == null ? null : new BigDecimal(text).stripTrailingZeros().toPlainString();
  }

  /** The SHA-256 of {@code rows} as the generator's compact {@code json.dumps} writes them. */
  private static String rowsDigest(List<List<String>> rows) {
    StringBuilder json = new StringBuilder("[");
    for (int r = 0; r < rows.size(); r++) {
      json.append(r == 0 ? "[" : ",[");
      List<String> row = rows.get(r);
      for (int c = 0; c < row.size(); c++) {
        json.append(c == 0 ? "" : ",");
        json.append(row.get(c) == null ? "null" : "\"" + row.get(c) + "\"");
      }
      json.append(']');
    }
    json.append(']');
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256")
                  .digest(json.toString().getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException impossible) {
      throw new AssertionError(impossible);
    }
  }

  /**
   * Bit-packed, frame-of-reference, uncompressed and constant INT128, UINT128 and decimal columns
   * of node table N and X, and the relationship table R's decimal, INT128 and UINT128 properties.
   */
  @Test
  void scansOfNodeAndRelationshipPropertiesEqualNative() {
    StringBuilder all = new StringBuilder("MATCH (n:N) RETURN ");
    List<Integer> pairs = new ArrayList<>();
    int at = 0;
    for (int c = 0; c < columnsN.size(); c++) {
      all.append(c == 0 ? "" : ", ");
      String column = "n." + columnsN.get(c);
      if (columnsN.get(c).startsWith("u_")) {
        all.append(words(column));
        pairs.add(at);
        at += 2;
      } else {
        all.append(column);
        at++;
      }
    }
    int[] firsts = pairs.stream().mapToInt(Integer::intValue).toArray();
    List<String> wantN = render(rowsN, false);
    forEveryMode(
        all.toString(),
        QueryParameters.empty(),
        outcome -> assertEquals(wantN, render(joined(outcome.rows(), firsts), false)));
    List<String> wantX = render(rowsX, false);
    forEveryMode(
        "MATCH (n:X) RETURN n.id, n.h, " + words("n.u") + ", n.d4, n.d38",
        QueryParameters.empty(),
        outcome -> assertEquals(wantX, render(joined(outcome.rows(), 2), false)));
    String digest = (String) capture("rel-projection-R").get("rowsSha256");
    forEveryMode(
        "MATCH (a:N)-[e:R]->(b:N) RETURN a.id, b.id, e.d2, e.d4, e.h, "
            + words("e.u")
            + " ORDER BY a.id, b.id",
        QueryParameters.empty(),
        outcome -> {
          assertEquals(rowsN.size(), outcome.rows().size());
          assertEquals(digest, rowsDigest(joined(outcome.rows(), 5)), "native's relationship rows");
        });
  }

  /** Sums and products across scales; an addition past precision 38 fails the query. */
  @Test
  void decimalArithmeticAcrossScales() {
    List<List<String>> expected = new ArrayList<>();
    for (List<String> row : rowsN) {
      BigDecimal d4 = decimal(row, "d4_pack");
      BigDecimal d9 = decimal(row, "d9_pack");
      BigDecimal d18 = decimal(row, "d18_pack");
      BigDecimal d38 = decimal(row, "d38_pack");
      List<String> out = new ArrayList<>();
      out.add(row.get(0));
      out.add(d4 == null || d38 == null ? null : number(d4.add(d38).toPlainString()));
      out.add(d18 == null || d38 == null ? null : number(d18.subtract(d38).toPlainString()));
      out.add(d4 == null || d9 == null ? null : number(d9.multiply(d4).toPlainString()));
      out.add(d9 == null ? null : number(d9.negate().toPlainString()));
      out.add(d4 == null || d9 == null ? null : number(d4.add(d9).toPlainString()));
      expected.add(out);
    }
    List<String> want = render(expected, false);
    forEveryMode(
        // Under native's sum type, (4, 1) + (9, 2) is DECIMAL(10, 3), which the fixture's
        // extremes overflow; Ladybug4j's DECIMAL(10, 2) holds them.
        // (4, 1) + (38, 10) stays DECIMAL(38, 10).
        "MATCH (n:N) RETURN n.id, n.d4_pack + n.d38_pack, n.d18_pack - n.d38_pack,"
            + " n.d9_pack * n.d4_pack, -n.d9_pack, n.d4_pack + n.d9_pack",
        QueryParameters.empty(),
        outcome -> {
          List<List<String>> normalized = new ArrayList<>();
          for (List<String> row : outcome.rows()) {
            List<String> values = new ArrayList<>();
            values.add(row.get(0));
            for (int c = 1; c < row.size(); c++) {
              values.add(number(row.get(c)));
            }
            normalized.add(values);
          }
          assertEquals(want, render(normalized, false));
        });
    assertFails(
        "MATCH (n:N) RETURN n.d38_full + n.d38_full", "Decimal Addition result is out of range");
  }

  /**
   * Remainders of operands with unequal integer digits, at the larger scale on every tier: native
   * casts both operands to the remainder type and fails for the one with more integer digits.
   */
  @Test
  void decimalRemaindersAcrossScales() {
    List<List<String>> expected = new ArrayList<>();
    for (List<String> row : rowsN) {
      BigDecimal d4 = decimal(row, "d4_pack");
      BigDecimal d9 = decimal(row, "d9_pack");
      BigDecimal d18 = decimal(row, "d18_pack");
      BigDecimal d38 = decimal(row, "d38_pack");
      if (d4 == null || d38 == null || d4.signum() == 0 || d38.signum() == 0) {
        continue;
      }
      List<String> out = new ArrayList<>();
      out.add(row.get(0));
      out.add(number(d38.remainder(d4).toPlainString()));
      out.add(number(d4.remainder(d38).toPlainString()));
      out.add(d9 == null ? null : number(d9.remainder(d4).toPlainString()));
      out.add(d18 == null ? null : number(d18.remainder(BigDecimal.valueOf(7)).toPlainString()));
      out.add(number(d38.remainder(d38).toPlainString()));
      expected.add(out);
    }
    List<String> want = render(expected, false);
    forEveryMode(
        "MATCH (n:N) WHERE n.d4_pack <> 0 AND n.d38_pack <> 0 RETURN n.id,"
            + " n.d38_pack % n.d4_pack, n.d4_pack % n.d38_pack, n.d9_pack % n.d4_pack,"
            + " n.d18_pack % 7, n.d38_pack % n.d38_pack",
        QueryParameters.empty(),
        outcome -> {
          List<List<String>> normalized = new ArrayList<>();
          for (List<String> row : outcome.rows()) {
            List<String> values = new ArrayList<>();
            values.add(row.get(0));
            for (int c = 1; c < row.size(); c++) {
              values.add(number(row.get(c)));
            }
            normalized.add(values);
          }
          assertEquals(want, render(normalized, false));
        });
    assertFails("MATCH (n:N) RETURN n.d38_pack % (n.d4_pack - n.d4_pack)", "Modulo by zero.");
  }

  /** Decimal against INT64, against INT128 (both DOUBLE above precision 38), and against DOUBLE. */
  @Test
  void mixedIntegerDecimalAndDoubleComparisons() {
    List<List<String>> expected = new ArrayList<>();
    for (List<String> row : rowsN) {
      BigDecimal id = new BigDecimal(row.get(0));
      BigDecimal d9 = decimal(row, "d9_pack");
      BigDecimal d4 = decimal(row, "d4_pack");
      BigInteger small = integer(row, "h_small");
      BigDecimal d18 = decimal(row, "d18_pack");
      expected.add(
          java.util.Arrays.asList(
              row.get(0),
              d9 == null ? null : Boolean.toString(d9.compareTo(id) > 0),
              d4 == null || small == null
                  ? null
                  : Boolean.toString(new BigDecimal(small).compareTo(d4) == 0),
              d18 == null ? null : Boolean.toString(d18.doubleValue() < 1.5)));
    }
    assertRows(
        "MATCH (n:N) RETURN n.id, n.d9_pack > n.id, n.h_small = n.d4_pack, n.d18_pack < 1.5",
        expected);
  }

  /** Rescaling and integer casts round half away from zero; a failing cast releases everything. */
  @Test
  void explicitCastsAndAFailingCast() {
    List<List<String>> expected = new ArrayList<>();
    for (List<String> row : rowsN) {
      BigDecimal d9 = decimal(row, "d9_pack");
      BigInteger small = integer(row, "h_small");
      expected.add(
          java.util.Arrays.asList(
              row.get(0),
              d9 == null ? null : d9.setScale(1, java.math.RoundingMode.HALF_UP).toPlainString(),
              d9 == null ? null : d9.setScale(0, java.math.RoundingMode.HALF_UP).toPlainString(),
              small == null ? null : new BigDecimal(small).setScale(2).toPlainString()));
    }
    assertRows(
        "MATCH (n:N) RETURN n.id, CAST(n.d9_pack AS DECIMAL(9, 1)), CAST(n.d9_pack AS INT128),"
            + " CAST(n.h_small AS DECIMAL(5, 2))",
        expected);
    assertFails(
        "MATCH (n:N) RETURN CAST(n.d18_pack AS DECIMAL(4, 2))", "is not in range of DECIMAL(4, 2)");
  }

  /** Groups, distinct values and ORDER BY on INT128, UINT128 and decimal keys. */
  @Test
  void groupingDistinctAndOrderByOnExactKeys() {
    Map<String, Integer> groups = new HashMap<>();
    Set<String> distinctD38 = new HashSet<>();
    Set<String> distinctU = new HashSet<>();
    Set<String> distinctD4 = new HashSet<>();
    for (List<String> row : rowsN) {
      groups.merge(String.valueOf(cell(row, "h_small")), 1, Integer::sum);
      if (cell(row, "d38_full") != null) {
        distinctD38.add(cell(row, "d38_full"));
      }
      if (cell(row, "u_mix") != null) {
        distinctU.add(cell(row, "u_mix"));
      }
      distinctD4.add(String.valueOf(cell(row, "d4_pack")));
    }
    List<List<String>> expectedGroups = new ArrayList<>();
    for (Map.Entry<String, Integer> group : groups.entrySet()) {
      expectedGroups.add(
          java.util.Arrays.asList(
              group.getKey().equals("null") ? null : group.getKey(),
              Integer.toString(group.getValue())));
    }
    assertRows("MATCH (n:N) RETURN n.h_small, count(*)", expectedGroups);
    assertRows(
        "MATCH (n:N) RETURN count(DISTINCT n.d38_full), count(DISTINCT n.u_mix)",
        List.of(List.of(Integer.toString(distinctD38.size()), Integer.toString(distinctU.size()))));
    // The null is one more distinct value.
    assertRows(
        "MATCH (n:N) WITH DISTINCT n.d4_pack AS d RETURN count(*)",
        List.of(List.of(Integer.toString(distinctD4.size()))));
    for (String key : List.of("h", "u", "d4", "d38")) {
      for (boolean descending : new boolean[] {false, true}) {
        String value = key.equals("u") ? words("n.u") : "n." + key;
        List<String> want =
            render(captured("order-by-X-" + key + (descending ? "-desc" : "")), true);
        forEveryMode(
            "MATCH (n:X) RETURN n.id, "
                + value
                + " ORDER BY n."
                + key
                + (descending ? " DESC" : ""),
            QueryParameters.empty(),
            outcome ->
                assertEquals(
                    want,
                    render(key.equals("u") ? joined(outcome.rows(), 1) : outcome.rows(), true)));
      }
    }
    // Native sorts nulls last ascending and first descending.
    List<List<String>> byDecimal = new ArrayList<>(rowsN);
    byDecimal.sort(
        Comparator.comparing(
                (List<String> row) -> decimal(row, "d38_pack"),
                Comparator.nullsFirst(Comparator.reverseOrder()))
            .thenComparing(row -> Long.parseLong(row.get(0))));
    List<List<String>> expectedOrder = new ArrayList<>();
    for (List<String> row : byDecimal.subList(0, 50)) {
      expectedOrder.add(List.of(row.get(0)));
    }
    assertRows(
        "MATCH (n:N) RETURN n.id ORDER BY n.d38_pack DESC, n.id LIMIT 50",
        QueryParameters.empty(),
        expectedOrder,
        true);
  }

  /** SUM, AVG, MIN and MAX over INT128; an unsigned SUM cast to INT128; a UINT128 sum overflow. */
  @Test
  void exactAggregates() {
    BigInteger wide = BigInteger.ZERO;
    BigInteger negative = BigInteger.ZERO;
    BigInteger small = BigInteger.ZERO;
    long smallCount = 0;
    BigInteger min = null;
    BigInteger max = null;
    BigInteger ids = BigInteger.ZERO;
    for (List<String> row : rowsN) {
      ids = ids.add(new BigInteger(row.get(0)));
      if (integer(row, "h_wide") != null) {
        wide = wide.add(integer(row, "h_wide"));
      }
      negative = negative.add(integer(row, "h_neg"));
      BigInteger h = integer(row, "h_small");
      if (h != null) {
        small = small.add(h);
        smallCount++;
      }
      BigInteger full = integer(row, "h_full");
      if (full != null) {
        min = min == null || full.compareTo(min) < 0 ? full : min;
        max = max == null || full.compareTo(max) > 0 ? full : max;
      }
    }
    assertRows(
        "MATCH (n:N) RETURN SUM(n.h_wide), SUM(n.h_neg), AVG(n.h_small), MIN(n.h_full),"
            + " MAX(n.h_full), CAST(SUM(CAST(n.id AS UINT64)) AS INT128)",
        List.of(
            List.of(
                wide.toString(),
                negative.toString(),
                Double.toString(small.doubleValue() / smallCount),
                min.toString(),
                max.toString(),
                ids.toString())));
    // Arrow-export scenario "UINT128 is not exportable": preparation fails, nothing runs.
    try (Database database = open(CodegenOptions.Mode.INTERPRETED, 1);
        Connection connection = database.connect()) {
      for (String query :
          List.of("MATCH (n:N) RETURN SUM(CAST(n.id AS UINT64))", "MATCH (n:X) RETURN n.u")) {
        UnsupportedFeatureException failure =
            assertThrows(UnsupportedFeatureException.class, () -> connection.prepare(query));
        assertEquals("LBJ-main-arrow-export-type", failure.diagnosticId());
        assertTrue(failure.getMessage().contains("UINT128"), failure.getMessage());
      }
    }
    // A UINT128 sum is no result column; cast to INT128 it still fails while it sums.
    assertFails(
        "MATCH (n:N) RETURN CAST(SUM(n.u_mix) AS INT128)", "UINT128 is out of range: cannot add.");
  }

  /** An INT128 primary key has no readable index: the filter scans and returns native's row. */
  @Test
  void anInt128PrimaryKeyFilterScans() {
    String query = "MATCH (k:K) WHERE k.k = CAST(7 AS INT128) RETURN k.k, k.v";
    assertRows(query, captured("key-filter-K"));
    assertRows(
        "MATCH (k:K) RETURN k.k, k.v ORDER BY k.v",
        QueryParameters.empty(),
        captured("key-projection-K"),
        true);
    try (Database database = open(CodegenOptions.Mode.INTERPRETED, 1)) {
      String profile = run(database, query, QueryParameters.empty()).profile();
      assertFalse(profile.contains("indexMode=NATIVE"), profile);
    }
  }

  @Test
  void int128AndDecimalParameters() {
    assertRows(
        "MATCH (k:K) WHERE k.k = $k RETURN k.v",
        QueryParameters.empty().withInt128("k", BigInteger.ONE.shiftLeft(100).negate()),
        List.of(List.of("0")),
        false);
    assertRows(
        "MATCH (n:X) WHERE n.d4 = $d RETURN n.id",
        QueryParameters.empty().withDecimal("d", new BigDecimal("2.5")),
        List.of(List.of("7")),
        false);
    long above = 0;
    for (List<String> row : rowsN) {
      BigDecimal d38 = decimal(row, "d38_pack");
      if (d38 != null && d38.compareTo(new BigDecimal("0.5")) > 0) {
        above++;
      }
    }
    assertRows(
        "MATCH (n:N) WHERE n.d38_pack > $d RETURN count(*)",
        QueryParameters.empty().withDecimal("d", new BigDecimal("0.5")),
        List.of(List.of(Long.toString(above))),
        false);
  }
}
