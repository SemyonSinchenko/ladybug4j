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
    Path root = NativeFixtures.path("node-scan/floats-db");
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
            .withCodegen(
                CodegenOptions.defaults()
                    .withMode(mode)
                    .withAdaptiveTimeBudget(java.time.Duration.ZERO)));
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

  /**
   * IEEE comparisons: a NaN row passes no ordered filter and passes {@code <>}. Native's {@code <}
   * is {@code !(>=)}, so a NaN row would pass {@code d < 0.0} there (change 135.17, D1, {@code
   * beyond-native}).
   */
  @Test
  void nanFiltersFollowIeeeComparisons() {
    List<List<String>> negative = new ArrayList<>();
    List<List<String>> notPositive = new ArrayList<>();
    List<List<String>> notZero = new ArrayList<>();
    int nanRows = 0;
    for (List<String> row : rowsS) {
      if (row.get(1) != null) {
        double d = d(row.get(1));
        nanRows += Double.isNaN(d) ? 1 : 0;
        if (d < 0.0) {
          negative.add(List.of(row.get(0)));
        }
        if (d != 0.0) {
          notZero.add(List.of(row.get(0)));
        }
      }
      if (row.get(2) != null && (double) f(row.get(2)) <= 0.0) {
        notPositive.add(List.of(row.get(0)));
      }
    }
    assertTrue(nanRows > 0, "the S fixture holds NaN rows");
    assertRows("MATCH (n:S) WHERE n.d < 0.0 RETURN n.id", negative);
    assertRows("MATCH (n:S) WHERE 0.0 > n.d RETURN n.id", negative);
    assertRows("MATCH (n:S) WHERE n.f <= 0.0 RETURN n.id", notPositive);
    assertRows("MATCH (n:S) WHERE n.d <> 0.0 RETURN n.id", notZero);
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
      out.add(Boolean.toString(dv < (double) fv));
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

  /** Every NaN is one group key; -0.0 and 0.0 are one group. */
  @Test
  void groupingAndDistinctOnFloatingKeys() {
    // Change 135.17, D2: every NaN is one group, emitted as the canonical NaN; native makes one
    // group per NaN row.
    Map<String, Long> counts = new java.util.TreeMap<>();
    for (List<String> row : rowsF) {
      String value = cell(row, "f_constchild");
      counts.merge(Float.isNaN(f(value)) ? bits(Float.NaN) : value, 1L, Long::sum);
    }
    assertTrue(counts.get(bits(Float.NaN)) > 1, "F holds several NaN rows");
    List<List<String>> groups = new ArrayList<>();
    counts.forEach((value, count) -> groups.add(List.of(value, Long.toString(count))));
    assertRows("MATCH (n:F) RETURN n.f_constchild, count(*)", groups);
    assertRows(
        "MATCH (n:F) RETURN count(DISTINCT n.f_constchild), count(DISTINCT n.d_zero)",
        List.of(List.of(Integer.toString(groups.size()), "1")));
    // S: 13 rows, -0.0 meets 0.0, the two NaNs are one value (change 135.17, D2; native keeps
    // them apart and counts 12), and the null is one value.
    assertRows("MATCH (n:S) WITH DISTINCT n.d AS d RETURN count(*)", List.of(List.of("11")));
  }

  /**
   * Change 135.17, D3 ({@code beyond-native}): {@code ORDER BY} over {@code DOUBLE} and {@code
   * FLOAT} keys follows {@link Double#compare} and {@link Float#compare} (numeric, -0.0 before 0.0,
   * every NaN after +inf and tied with every other NaN), nulls last ascending and first descending,
   * as full sort and as top-k with windows before, inside, across and beyond the NaN run, in every
   * mode with 1 and 4 workers. Native's captures {@code order-by-S-*} put -0.0 first and -NaN among
   * the negatives; they stay in the fixture as native evidence and are not the expectation here.
   */
  @Test
  void orderByFollowsTheTotalOrder() {
    List<OrderedColumn> columns =
        List.of(
            new OrderedColumn("S", "d", false, column(rowsS, 1)),
            new OrderedColumn("S", "f", true, column(rowsS, 2)),
            new OrderedColumn("F", "d_alp", false, column(rowsF, columnsF.indexOf("d_alp"))),
            new OrderedColumn("F", "f_alp", true, column(rowsF, columnsF.indexOf("f_alp"))));
    for (OrderedColumn column : columns) {
      long nans = column.rows().stream().filter(r -> isNaN(r.get(1), column.isFloat())).count();
      long negativeNaNs =
          column.rows().stream()
              .filter(r -> isNaN(r.get(1), column.isFloat()) && r.get(1).charAt(0) >= '8')
              .count();
      assertTrue(nans >= 2 && negativeNaNs >= 1, column + ": NaNs of both signs");
    }
    for (CodegenOptions.Mode mode : MODES) {
      for (int threads : new int[] {1, 4}) {
        try (Database database = open(mode, threads)) {
          long baseline = queryBytes(database);
          for (OrderedColumn column : columns) {
            for (boolean descending : new boolean[] {false, true}) {
              List<List<String>> full = column.sorted(descending);
              int nanStart = 0;
              while (!isNaN(full.get(nanStart).get(1), column.isFloat())) {
                nanStart++;
              }
              int nanEnd = nanStart;
              while (nanEnd < full.size() && isNaN(full.get(nanEnd).get(1), column.isFloat())) {
                nanEnd++;
              }
              int[][] windows = {
                {0, full.size()},
                {0, 3},
                {Math.max(0, nanStart - 2), 3},
                {nanStart + 1, 1},
                {Math.max(0, nanEnd - 1), 3},
                {nanEnd + 1, 4}
              };
              for (int[] window : windows) {
                String query =
                    "MATCH (n:"
                        + column.table()
                        + ") RETURN n.id, n."
                        + column.name()
                        + " ORDER BY n."
                        + column.name()
                        + (descending ? " DESC" : "")
                        + (window[0] > 0 ? " SKIP " + window[0] : "")
                        + (window[1] < full.size() ? " LIMIT " + window[1] : "");
                List<List<String>> actual = run(database, query, QueryParameters.empty()).rows();
                assertOrderedWindow(
                    full,
                    window[0],
                    window[1],
                    actual,
                    column,
                    mode + ", " + threads + ": " + query);
              }
            }
          }
          assertQueryMemoryAt(database, baseline);
        }
      }
    }
  }

  /**
   * Change 135.17, D3: {@code ORDER BY x LIMIT 1} returns {@code min(x)} and {@code ORDER BY x DESC
   * LIMIT 1} over the non-null rows returns {@code max(x)}, up to the NaN payload ({@code MIN} and
   * {@code MAX} return the canonical NaN), for data with NaNs of both signs, signed zeros and
   * infinities, its NaN-free part and its zeros, in every mode with 1 and 4 workers.
   */
  @Test
  void topOneAgreesWithMinAndMax() {
    List<String[]> cases =
        List.of(
            new String[] {"S", "d", ""},
            new String[] {"S", "f", ""},
            new String[] {"S", "d", " WHERE n.d < 1.0e300 OR n.d > 1.0e300"},
            new String[] {"S", "f", " WHERE n.f = 0.0"},
            new String[] {"F", "d_alp", ""},
            new String[] {"F", "f_alp", ""},
            new String[] {"F", "d_alp", " WHERE n.d_alp = 0.0"},
            new String[] {"F", "f_alp", " WHERE n.f_alp < 1.0e30"});
    for (CodegenOptions.Mode mode : MODES) {
      for (int threads : new int[] {1, 4}) {
        try (Database database = open(mode, threads)) {
          for (String[] c : cases) {
            boolean isFloat = c[1].startsWith("f");
            String match = "MATCH (n:" + c[0] + ")" + c[2];
            String notNull = c[2].isEmpty() ? " WHERE n." + c[1] + " IS NOT NULL" : c[2];
            List<String> extremes =
                run(
                        database,
                        match + " RETURN min(n." + c[1] + "), max(n." + c[1] + ")",
                        QueryParameters.empty())
                    .rows()
                    .getFirst();
            String first =
                run(
                        database,
                        match + " RETURN n." + c[1] + " ORDER BY n." + c[1] + " LIMIT 1",
                        QueryParameters.empty())
                    .rows()
                    .getFirst()
                    .getFirst();
            String last =
                run(
                        database,
                        "MATCH (n:"
                            + c[0]
                            + ")"
                            + notNull
                            + " RETURN n."
                            + c[1]
                            + " ORDER BY n."
                            + c[1]
                            + " DESC LIMIT 1",
                        QueryParameters.empty())
                    .rows()
                    .getFirst()
                    .getFirst();
            String what = mode + ", " + threads + ": " + match + " over " + c[1];
            assertEquals(extremes.get(0), canonical(first, isFloat), "min " + what);
            assertEquals(extremes.get(1), canonical(last, isFloat), "max " + what);
          }
        }
      }
    }
  }

  private record OrderedColumn(
      String table, String name, boolean isFloat, List<List<String>> rows) {

    /** The rows in the total order, nulls last ascending and first descending; ties by id. */
    List<List<String>> sorted(boolean descending) {
      List<List<String>> out = new ArrayList<>(rows);
      out.sort(
          (a, b) -> {
            int order = totalOrder(a.get(1), b.get(1), isFloat);
            order = descending ? -order : order;
            return order != 0
                ? order
                : Long.compare(Long.parseLong(a.get(0)), Long.parseLong(b.get(0)));
          });
      return out;
    }

    @Override
    public String toString() {
      return table + "." + name;
    }
  }

  private static List<List<String>> column(List<List<String>> table, int index) {
    List<List<String>> out = new ArrayList<>();
    for (List<String> row : table) {
      out.add(java.util.Arrays.asList(row.get(0), row.get(index)));
    }
    return out;
  }

  private static boolean isNaN(String bits, boolean isFloat) {
    return bits != null && (isFloat ? Float.isNaN(f(bits)) : Double.isNaN(d(bits)));
  }

  /** A cell's bits with every NaN replaced by the canonical NaN. */
  private static String canonical(String bits, boolean isFloat) {
    if (!isNaN(bits, isFloat)) {
      return bits;
    }
    return isFloat ? "7fc00000" : "7ff8000000000000";
  }

  /** Nulls last; values by {@link Double#compare} or {@link Float#compare}. */
  private static int totalOrder(String left, String right, boolean isFloat) {
    if (left == null || right == null) {
      return left == null ? (right == null ? 0 : 1) : -1;
    }
    return isFloat ? Float.compare(f(left), f(right)) : Double.compare(d(left), d(right));
  }

  /**
   * The tie contract over {@code [id, bits]} rows: the window's key sequence equals {@code full}'s
   * window up to the NaN payload, every row is a distinct row of the table with its stored bits,
   * and an uncut tied run holds the same rows as the reference.
   */
  private static void assertOrderedWindow(
      List<List<String>> full,
      int skip,
      int limit,
      List<List<String>> actual,
      OrderedColumn column,
      String what) {
    List<List<String>> window =
        full.subList(Math.min(skip, full.size()), Math.min(full.size(), skip + limit));
    List<String> wantKeys = new ArrayList<>();
    for (List<String> row : window) {
      wantKeys.add(canonical(row.get(1), column.isFloat()));
    }
    List<String> actualKeys = new ArrayList<>();
    for (List<String> row : actual) {
      actualKeys.add(canonical(row.get(1), column.isFloat()));
    }
    assertEquals(wantKeys, actualKeys, what);
    Map<String, String> stored = new java.util.HashMap<>();
    for (List<String> row : column.rows()) {
      stored.put(row.get(0), row.get(1));
    }
    java.util.Set<String> seen = new java.util.HashSet<>();
    for (List<String> row : actual) {
      assertTrue(seen.add(row.get(0)), what + ": row " + row + " twice");
      assertTrue(stored.containsKey(row.get(0)), what + ": unknown row " + row);
      assertEquals(stored.get(row.get(0)), row.get(1), what + ": bits of row " + row.get(0));
    }
  }

  /**
   * Change 135.17, D2 ({@code beyond-native}): for grouping, {@code DISTINCT} and {@code
   * COUNT(DISTINCT)} the S rows' NaN and -NaN are one value, emitted as the canonical NaN, in every
   * mode with 1 and 4 workers; native makes one group per NaN row. Signed zeros stay one value.
   * Join equality stays IEEE; Cypher reaches no value-keyed join, so {@code HashTableTest} pins it.
   */
  @Test
  void everyNaNIsOneGroupingKey() {
    for (String key : List.of("d", "f")) {
      int column = key.equals("d") ? 1 : 2;
      String canonicalNaN = key.equals("d") ? "7ff8000000000000" : "7fc00000";
      List<List<String>> groups = new ArrayList<>();
      int nanRows = 0;
      java.util.Set<String> distinct = new java.util.HashSet<>();
      for (List<String> row : rowsS) {
        String bits = row.get(column);
        double value = bits == null ? 0 : key.equals("d") ? d(bits) : f(bits);
        if (bits != null && Double.isNaN(value)) {
          nanRows++;
          distinct.add("NaN");
          continue;
        }
        if (bits != null) {
          distinct.add(Double.toString(value == 0 ? 0.0 : value));
        }
        if (bits == null || value != 0) {
          groups.add(java.util.Arrays.asList(bits, "1"));
        }
      }
      assertEquals(2, nanRows, "S holds NaN and -NaN");
      groups.add(List.of(canonicalNaN, Integer.toString(nanRows)));
      String query = "MATCH (n:S) WHERE n." + key + " IS NULL OR n." + key + " <> 0.0 RETURN n.";
      assertRows(query + key + ", count(*)", QueryParameters.empty(), groups, false, 1, 4);
      assertRows(
          "MATCH (n:S) RETURN count(DISTINCT n." + key + ")",
          QueryParameters.empty(),
          List.of(List.of(Integer.toString(distinct.size()))),
          false,
          1,
          4);
      assertRows(
          "MATCH (n:S) WHERE n.id < 2 RETURN DISTINCT n." + key,
          QueryParameters.empty(),
          List.of(List.of(canonicalNaN)),
          false,
          1,
          4);
      assertRows(
          "MATCH (n:S) WHERE n.id < 2 RETURN n." + key + ", count(DISTINCT n.id), count(*)",
          QueryParameters.empty(),
          List.of(List.of(canonicalNaN, "2", "2")),
          false,
          1,
          4);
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
