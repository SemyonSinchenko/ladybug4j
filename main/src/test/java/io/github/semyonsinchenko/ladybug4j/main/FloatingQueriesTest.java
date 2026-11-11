package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.main.binder.BinderFixtures;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Change 122 end to end over the native fixture {@code floats-db}, with 1 and 3 workers in
 * interpreted, eager and adaptive execution. Floating cells compare as raw IEEE bits (lowercase
 * hex, {@code FLOAT} as eight digits); stored values come from the fixture's {@code
 * expected-values.json} and {@code api-captures.json}, which the generator verified against
 * native's liblbug rows.
 */
@Timeout(900)
class FloatingQueriesTest {

  private static final List<CodegenOptions.Mode> MODES =
      List.of(
          CodegenOptions.Mode.INTERPRETED, CodegenOptions.Mode.EAGER, CodegenOptions.Mode.ADAPTIVE);

  private static Path floats;
  private static List<String> columnsF;
  private static List<List<String>> rowsF;
  private static List<List<String>> rowsS;
  private static Map<String, Object> captures;

  @BeforeAll
  @SuppressWarnings("unchecked")
  static void readExpectedValues() {
    Path root = BinderFixtures.repositoryRoot().resolve("fixtures/native-v49/node-scan/floats-db");
    floats = root.resolve("floats-db");
    Map<String, Object> document =
        (Map<String, Object>) BinderFixtures.MiniJson.parse(root.resolve("expected-values.json"));
    Map<String, Object> tables = (Map<String, Object>) document.get("tables");
    Map<String, Object> f = (Map<String, Object>) tables.get("F");
    columnsF = new ArrayList<>();
    for (Object column : (List<Object>) f.get("columns")) {
      columnsF.add((String) ((List<Object>) column).get(0));
    }
    rowsF = strings((List<Object>) f.get("rows"));
    rowsS = strings((List<Object>) ((Map<String, Object>) tables.get("S")).get("rows"));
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
  private static List<List<String>> captured(String label) {
    return strings((List<Object>) ((Map<String, Object>) captures.get(label)).get("rows"));
  }

  private static Database open(CodegenOptions.Mode mode, int threads) {
    return Database.open(
        floats,
        TestDatabases.options(threads, 1L << 30, Duration.ofSeconds(20))
            .withCodegen(CodegenOptions.defaults().withMode(mode).withAdaptiveBatchThreshold(1)));
  }

  /** A cell as text: floating values as raw bits, everything else by {@code toString}. */
  private static String text(Object value, LogicalTypeId type) {
    if (value == null) {
      return null;
    }
    return switch (type) {
      case DOUBLE -> String.format("%016x", Double.doubleToRawLongBits((Double) value));
      // The batch accessor widens a FLOAT exactly; narrowing recovers its bits.
      case FLOAT -> String.format("%08x", Float.floatToRawIntBits((float) (double) (Double) value));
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
        for (int c = 0; c < row.length; c++) {
          values.add(text(row[c], result.types().get(c)));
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

  /** Runs {@code query} in every mode and the given worker counts; rows must equal, in order. */
  private static void assertRows(
      String query,
      QueryParameters parameters,
      List<List<String>> expected,
      boolean ordered,
      int... threadCounts) {
    List<String> want = render(expected, ordered);
    for (CodegenOptions.Mode mode : MODES) {
      for (int threads : threadCounts) {
        try (Database database = open(mode, threads)) {
          long baseline = queryBytes(database);
          List<String> actual = render(run(database, query, parameters).rows(), ordered);
          assertEquals(want, actual, mode + ", " + threads + " workers: " + query);
          assertQueryMemoryAt(database, baseline);
        }
      }
    }
  }

  private static void assertRows(String query, List<List<String>> expected) {
    assertRows(query, QueryParameters.empty(), expected, false, 1, 3);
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
    return row.get(columnsF.indexOf(column));
  }

  private static double d(String bits) {
    return Double.longBitsToDouble(Long.parseUnsignedLong(bits, 16));
  }

  private static float f(String bits) {
    return Float.intBitsToFloat((int) Long.parseUnsignedLong(bits, 16));
  }

  private static String bits(double value) {
    return String.format("%016x", Double.doubleToRawLongBits(value));
  }

  private static String bits(float value) {
    return String.format("%08x", Float.floatToRawIntBits(value));
  }

  @Test
  void alpScansOfNodeAndRelationshipPropertiesEqualNative() {
    StringBuilder all = new StringBuilder("MATCH (n:F) RETURN ");
    for (int c = 0; c < columnsF.size(); c++) {
      all.append(c == 0 ? "" : ", ").append("n.").append(columnsF.get(c));
    }
    assertRows(all.toString(), rowsF);
    assertRows(
        "MATCH (a:F)-[e:R]->(b:F) RETURN a.id, b.id, e.d, e.f", captured("rel-projection-R"));
  }

  /** Native's {@code <} is {@code !(>=)}: a NaN row passes {@code d < 0.0}. */
  @Test
  void nanFiltersFollowNativeComparisons() {
    List<List<String>> negative = new ArrayList<>();
    List<List<String>> notPositive = new ArrayList<>();
    for (List<String> row : rowsS) {
      if (row.get(1) != null && !(d(row.get(1)) >= 0.0)) {
        negative.add(List.of(row.get(0)));
      }
      if (row.get(2) != null && !((double) f(row.get(2)) > 0.0)) {
        notPositive.add(List.of(row.get(0)));
      }
    }
    assertRows("MATCH (n:S) WHERE n.d < 0.0 RETURN n.id", negative);
    assertRows("MATCH (n:S) WHERE n.f <= 0.0 RETURN n.id", notPositive);
  }

  @Test
  void mixedIntegerFloatAndDoubleArithmeticAndComparisons() {
    List<List<String>> expected = new ArrayList<>();
    for (List<String> row : rowsF) {
      long id = Long.parseLong(row.get(0));
      double dv = d(cell(row, "d_noexc"));
      float fv = f(cell(row, "f_noexc"));
      List<String> out = new ArrayList<>();
      out.add(row.get(0));
      out.add(bits(dv + (double) fv));
      // An integer meets FLOAT as FLOAT.
      out.add(bits(fv * 2.0f));
      out.add(Boolean.toString(!(dv >= (double) fv)));
      out.add(bits((double) id * (double) id));
      expected.add(out);
    }
    assertRows(
        "MATCH (n:F) RETURN n.id, n.d_noexc + n.f_noexc, n.f_noexc * 2,"
            + " n.d_noexc < n.f_noexc, CAST(n.id AS DOUBLE) ^ 2",
        expected);
  }

  @Test
  void castsRoundHalfEvenAndAFailingCastReleasesEverything() {
    List<List<String>> expected = new ArrayList<>();
    for (List<String> row : rowsF) {
      double dv = d(cell(row, "d_noexc"));
      expected.add(List.of(row.get(0), Long.toString((long) Math.rint(dv)), bits((float) dv)));
    }
    assertRows("MATCH (n:F) RETURN n.id, CAST(n.d_noexc AS INT32), to_float(n.d_noexc)", expected);
    for (CodegenOptions.Mode mode : MODES) {
      for (int threads : new int[] {1, 3}) {
        try (Database database = open(mode, threads)) {
          long baseline = queryBytes(database);
          String message =
              assertThrows(
                      RuntimeException.class,
                      () ->
                          run(
                              database,
                              "MATCH (n:S) RETURN CAST(n.d AS INT8)",
                              QueryParameters.empty()))
                  .getMessage();
          assertTrue(message.contains("is not within INT8 range"), message);
          assertQueryMemoryAt(database, baseline);
        }
      }
    }
  }

  /** NaN keys never equal: each NaN row is its own group; -0.0 and 0.0 are one group. */
  @Test
  void groupingDistinctAndOrderByOnFloatingKeys() {
    List<List<String>> groups = new ArrayList<>();
    long twoAndAHalf = 0;
    for (List<String> row : rowsF) {
      if (cell(row, "f_constchild").equals(bits(2.5f))) {
        twoAndAHalf++;
      } else {
        groups.add(List.of(cell(row, "f_constchild"), "1"));
      }
    }
    groups.add(List.of(bits(2.5f), Long.toString(twoAndAHalf)));
    assertRows("MATCH (n:F) RETURN n.f_constchild, count(*)", groups);
    assertRows(
        "MATCH (n:F) RETURN count(DISTINCT n.f_constchild), count(DISTINCT n.d_zero)",
        List.of(List.of(Integer.toString(groups.size()), "1")));
    // S: 13 rows, -0.0 meets 0.0, and the two NaNs stay apart; the null is one value.
    assertRows("MATCH (n:S) WITH DISTINCT n.d AS d RETURN count(*)", List.of(List.of("12")));
    for (String key : List.of("d", "f")) {
      for (boolean descending : new boolean[] {false, true}) {
        List<List<String>> order = new ArrayList<>();
        for (List<String> row : captured("order-by-S-" + key + (descending ? "-desc" : ""))) {
          order.add(List.of(row.get(0)));
        }
        assertRows(
            "MATCH (n:S) RETURN n.id ORDER BY n." + key + (descending ? " DESC" : ""),
            QueryParameters.empty(),
            order,
            true,
            1,
            3);
      }
    }
  }

  /**
   * One worker reproduces native's single-threaded results bit for bit; an exact sum is the same on
   * every worker count.
   */
  @Test
  void floatingAggregatesFollowNative() {
    double sum = 0;
    double floatSum = 0;
    long floatCount = 0;
    Double min = null;
    Float max = null;
    for (List<String> row : rowsF) {
      sum += d(cell(row, "d_noexc"));
      floatSum += f(cell(row, "f_noexc"));
      floatCount++;
      String alp = cell(row, "d_alp");
      if (alp != null && (min == null || !(d(alp) >= min))) {
        min = d(alp);
      }
      String falp = cell(row, "f_alp");
      if (falp != null && (max == null || f(falp) > max)) {
        max = f(falp);
      }
    }
    assertRows(
        "MATCH (n:F) RETURN SUM(n.d_noexc), AVG(n.f_noexc), MIN(n.d_alp), MAX(n.f_alp)",
        QueryParameters.empty(),
        List.of(List.of(bits(sum), bits(floatSum / floatCount), bits(min), bits(max))),
        false,
        1);
    double exact = 0;
    for (List<String> row : rowsF) {
      exact += Long.parseLong(row.get(0));
    }
    assertRows(
        "MATCH (n:F) RETURN SUM(CAST(n.id AS DOUBLE)), MIN(n.d_noexc), MAX(n.f_noexc)",
        List.of(List.of(bits(exact), bits(0.0), bits(99.9f))));
    try (Database database = open(CodegenOptions.Mode.INTERPRETED, 1)) {
      String nan =
          run(database, "MATCH (n:S) RETURN SUM(n.d)", QueryParameters.empty())
              .rows()
              .getFirst()
              .getFirst();
      assertTrue(Double.isNaN(d(nan)), "+inf, -inf and NaN sum to NaN: " + nan);
    }
  }

  /** A DOUBLE primary key has no readable index: the filter scans and returns native's row. */
  @Test
  void aDoublePrimaryKeyFilterScans() {
    assertRows("MATCH (p:P) WHERE p.k = 2.5 RETURN p.v", List.of(List.of("0")));
    try (Database database = open(CodegenOptions.Mode.INTERPRETED, 1)) {
      String profile =
          run(database, "MATCH (p:P) WHERE p.k = 2.5 RETURN p.v", QueryParameters.empty())
              .profile();
      assertFalse(profile.contains("indexMode=NATIVE"), profile);
    }
  }

  @Test
  void aFloatingParameter() {
    assertRows(
        "MATCH (n:S) WHERE n.d = $x RETURN n.id",
        QueryParameters.empty().withDouble("x", 1.5),
        List.of(List.of("10")),
        false,
        1,
        3);
  }
}
