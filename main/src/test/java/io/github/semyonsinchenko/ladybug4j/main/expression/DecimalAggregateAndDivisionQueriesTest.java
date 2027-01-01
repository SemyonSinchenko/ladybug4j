package io.github.semyonsinchenko.ladybug4j.main.expression;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Decimal {@code /} and the decimal {@code SUM}, {@code AVG}, {@code MIN}, {@code MAX} and {@code
 * COLLECT} over columns in every tier with 1 and 4 workers, equal to the {@code BigDecimal}
 * reference rounded half up at the result scale and to the folded constants.
 */
@Timeout(300)
class DecimalAggregateAndDivisionQueriesTest {

  private static final BigDecimal TEN_31 = new BigDecimal(BigInteger.TEN.pow(31));
  private static final BigDecimal SIX_E37 =
      new BigDecimal(BigInteger.TEN.pow(37).multiply(BigInteger.valueOf(6)));

  private static final InMemoryTables TABLES = table();

  private static final InMemoryStorage STORAGE = InMemoryStorage.of(TABLES);

  @AfterAll
  static void close() {
    TABLES.close();
  }

  private static InMemoryTables table() {
    CatalogSnapshot catalog =
        new TestCatalog()
            .node(
                "T",
                "id",
                property("id", LogicalTypeId.INT64),
                property("g", LogicalTypeId.INT64),
                property("i", LogicalTypeId.INT64),
                property("a", LogicalType.decimal(4, 2)),
                property("b", LogicalType.decimal(4, 2)),
                property("m", LogicalType.decimal(18, 2)),
                property("n", LogicalType.decimal(18, 2)),
                property("p", LogicalType.decimal(38, 20)),
                property("q", LogicalType.decimal(38, 20)),
                property("w", LogicalType.decimal(38, 0)))
            .node(
                "W",
                "id",
                property("id", LogicalTypeId.INT64),
                property("v", LogicalType.decimal(38, 0)),
                property("z", LogicalType.decimal(4, 2)),
                property("t", LogicalType.decimal(38, 10)))
            .build();
    return InMemoryTables.builder(catalog)
        .column("T", "id", 0L, 1L, 2L, 3L, 4L, 5L)
        .column("T", "g", 0L, 1L, 0L, 1L, 0L, 1L)
        .column("T", "i", 3L, -7L, 2L, 1L, 9L, null)
        .column(
            "T",
            "a",
            decimal("1.00"),
            decimal("2.00"),
            decimal("-2.00"),
            decimal("0.05"),
            decimal("2.00"),
            null)
        .column(
            "T",
            "b",
            decimal("3.00"),
            decimal("3.00"),
            decimal("3.00"),
            decimal("0.02"),
            decimal("-0.07"),
            decimal("1.00"))
        .column(
            "T",
            "m",
            decimal("9999999999999999.99"),
            decimal("-1234.56"),
            decimal("0.01"),
            decimal("100.00"),
            decimal("-0.03"),
            null)
        .column(
            "T",
            "n",
            decimal("0.07"),
            decimal("3.00"),
            decimal("-9999999999999999.99"),
            decimal("0.03"),
            decimal("2.00"),
            decimal("1.00"))
        .column(
            "T",
            "p",
            decimal("98765432109876543.21098765432109876543"),
            decimal("-1.5"),
            decimal("0.00000000000000000001"),
            decimal("123456789.12345678901234567890"),
            decimal("-99999999999999999.99999999999999999999"),
            null)
        .column(
            "T",
            "q",
            decimal("123456789.12345678901234567890"),
            decimal("7777777777.77777777777777777777"),
            decimal("-3.00000000000000000001"),
            decimal("-0.5"),
            decimal("12345678901234567.89012345678901234567"),
            decimal("1"))
        .column("T", "w", TEN_31, TEN_31.negate(), decimal("5"), decimal("-1"), decimal("0"), null)
        .column("W", "id", 0L, 1L, 2L)
        .column("W", "v", SIX_E37, SIX_E37, SIX_E37.negate())
        .column("W", "z", decimal("0.00"), decimal("1.00"), decimal("1.00"))
        .column("W", "t", decimal("0.0000000001"), decimal("1.0000000000"), decimal("1.0000000000"))
        .build();
  }

  private static List<List<Object>> query(String cypher, CodegenOptions.Mode mode, int threads) {
    List<List<Object>> rows =
        new ArrayList<>(
            InMemoryQueries.execute(
                    STORAGE,
                    InMemoryStatistics.of(STORAGE),
                    cypher,
                    ExecutionOptions.withThreads(threads),
                    CodegenOptions.defaults().withMode(mode).withAdaptiveTimeBudget(Duration.ZERO))
                .rows());
    rows.sort(Comparator.comparing(r -> String.valueOf(r.getFirst())));
    return rows;
  }

  private static void check(String cypher, List<List<Object>> expected) {
    for (CodegenOptions.Mode mode : CodegenOptions.Mode.values()) {
      for (int threads : new int[] {1, 4}) {
        assertEquals(expected, query(cypher, mode, threads), cypher + " " + mode + " x" + threads);
      }
    }
  }

  private static void checkFails(String cypher, String message) {
    for (CodegenOptions.Mode mode : CodegenOptions.Mode.values()) {
      for (int threads : new int[] {1, 4}) {
        RuntimeException error =
            assertThrows(RuntimeException.class, () -> query(cypher, mode, threads), cypher);
        assertTrue(
            String.valueOf(error.getMessage()).contains(message),
            cypher + " " + mode + " x" + threads + ": " + error.getMessage());
      }
    }
  }

  private static BigDecimal decimal(String text) {
    return new BigDecimal(text);
  }

  /** The reference quotient at {@code scale}, rounded half up; null for a null operand. */
  private static BigDecimal quotient(BigDecimal left, BigDecimal right, int scale) {
    return left == null || right == null ? null : left.divide(right, scale, RoundingMode.HALF_UP);
  }

  @Test
  void quotientsOfEveryResultWidthAreExact() {
    BigDecimal[] a = {
      decimal("1.00"), decimal("2.00"), decimal("-2.00"), decimal("0.05"), decimal("2.00"), null
    };
    BigDecimal[] b = {
      decimal("3.00"),
      decimal("3.00"),
      decimal("3.00"),
      decimal("0.02"),
      decimal("-0.07"),
      decimal("1.00")
    };
    BigDecimal[] i = {decimal("3"), decimal("-7"), decimal("2"), decimal("1"), decimal("9"), null};
    List<List<Object>> expected = new ArrayList<>();
    for (int row = 0; row < 6; row++) {
      expected.add(
          Arrays.asList(
              (long) row,
              // DECIMAL(4, 2) / DECIMAL(4, 2) is DECIMAL(11, 7), an INT64 result.
              quotient(a[row], b[row], 7),
              // DECIMAL(4, 2) / 2 is DECIMAL(8, 6), an INT32 result.
              quotient(a[row], decimal("2"), 6),
              // INT64 / DECIMAL(4, 2) is DECIMAL(27, 6).
              quotient(i[row], b[row], 6)));
    }
    check("MATCH (t:T) RETURN t.id, t.a / t.b, t.a / 2, t.i / t.b", expected);
    assertEquals(
        List.of(List.of(0L, decimal("0.3333333"), decimal("0.6666667"), decimal("-0.6666667"))),
        query(
            "MATCH (t:T {id: 0}) RETURN t.id, CAST(1 AS DECIMAL(4, 2)) / CAST(3 AS DECIMAL(4, 2)),"
                + " CAST(2 AS DECIMAL(4, 2)) / CAST(3 AS DECIMAL(4, 2)),"
                + " CAST(-2 AS DECIMAL(4, 2)) / CAST(3 AS DECIMAL(4, 2))",
            CodegenOptions.Mode.INTERPRETED,
            1));
  }

  @Test
  void wideQuotientsAgreeWithTheReference() {
    BigDecimal[] m = {
      decimal("9999999999999999.99"),
      decimal("-1234.56"),
      decimal("0.01"),
      decimal("100.00"),
      decimal("-0.03"),
      null
    };
    BigDecimal[] n = {
      decimal("0.07"),
      decimal("3.00"),
      decimal("-9999999999999999.99"),
      decimal("0.03"),
      decimal("2.00"),
      decimal("1.00")
    };
    BigDecimal[] p = {
      decimal("98765432109876543.21098765432109876543"),
      decimal("-1.5"),
      decimal("0.00000000000000000001"),
      decimal("123456789.12345678901234567890"),
      decimal("-99999999999999999.99999999999999999999"),
      null
    };
    BigDecimal[] q = {
      decimal("123456789.12345678901234567890"),
      decimal("7777777777.77777777777777777777"),
      decimal("-3.00000000000000000001"),
      decimal("-0.5"),
      decimal("12345678901234567.89012345678901234567"),
      decimal("1")
    };
    BigDecimal[] w = {TEN_31, TEN_31.negate(), decimal("5"), decimal("-1"), decimal("0"), null};
    List<List<Object>> expected = new ArrayList<>();
    for (int row = 0; row < 6; row++) {
      expected.add(
          Arrays.asList(
              (long) row,
              // DECIMAL(18, 2) / DECIMAL(18, 2) is DECIMAL(38, 20).
              quotient(m[row], n[row], 20),
              // DECIMAL(38, 20) / DECIMAL(38, 20) is DECIMAL(38, 6); divisors above 2^64.
              quotient(p[row], q[row], 6),
              // DECIMAL(38, 0) / DECIMAL(1, 0) is DECIMAL(38, 6).
              quotient(w[row], decimal("3"), 6)));
    }
    check("MATCH (t:T) RETURN t.id, t.m / t.n, t.p / t.q, t.w / 3", expected);
  }

  @Test
  void divisionFailsOnAZeroDivisorAndBeyondTheResultPrecision() {
    checkFails("MATCH (w:W {id: 0}) RETURN w.z / w.z", "Divide by zero.");
    checkFails(
        "MATCH (w:W {id: 0}) RETURN CAST(10000000000000000000000000000000000000 AS DECIMAL(38, 0))"
            + " / w.t",
        "Overflow encountered when attempting to divide decimals");
    checkFails("RETURN CAST(1 AS DECIMAL(4, 2)) / CAST(0 AS DECIMAL(4, 2))", "Divide by zero.");
  }

  @Test
  void decimalAggregatesGroupedAndUngrouped() {
    check(
        "MATCH (t:T) RETURN t.g, sum(t.a), avg(t.a), min(t.a), max(t.a), count(t.a),"
            + " sum(DISTINCT t.a), avg(DISTINCT t.a)",
        List.of(
            // a of group 0: 1.00, -2.00, 2.00; group 1: 2.00, 0.05, null.
            Arrays.asList(
                0L,
                decimal("1.00"),
                decimal("0.333333"),
                decimal("-2.00"),
                decimal("2.00"),
                3L,
                decimal("1.00"),
                decimal("0.333333")),
            Arrays.asList(
                1L,
                decimal("2.05"),
                decimal("1.025000"),
                decimal("0.05"),
                decimal("2.00"),
                2L,
                decimal("2.05"),
                decimal("1.025000"))));
    check(
        "MATCH (t:T) RETURN count(*), sum(t.a), avg(t.a), sum(DISTINCT t.a), avg(DISTINCT t.a),"
            + " min(t.p), max(t.p), sum(t.m), avg(t.m), sum(t.w), avg(t.w)",
        List.of(
            Arrays.asList(
                6L,
                decimal("3.05"),
                decimal("0.610000"),
                decimal("1.05"),
                decimal("0.262500"),
                decimal("-99999999999999999.99999999999999999999"),
                decimal("98765432109876543.21098765432109876543"),
                decimal("9999999999998865.41"),
                decimal("1999999999999773.082000"),
                decimal("4"),
                decimal("1"))));
  }

  @Test
  void collectKeepsTheDecimalValues() {
    // Nested test values read a DECIMAL(4, 2) element as its unscaled INT16; the list's element
    // type is pinned by the binder corpus entry exact-aggregate-decimal-collect.
    for (CodegenOptions.Mode mode : CodegenOptions.Mode.values()) {
      assertEquals(
          List.of(Arrays.asList(0L, List.of((short) 100, (short) -200, (short) 200), 3L)),
          query(
              "MATCH (t:T) WHERE t.g = 0 RETURN 0, collect(t.a), size(collect(DISTINCT t.a))",
              mode,
              1),
          mode.name());
    }
  }

  @Test
  void decimalSumFailsAtTenTo38() {
    checkFails(
        "MATCH (w:W) WHERE w.id < 2 RETURN sum(w.v)",
        "DECIMAL(38, 0) is out of range: cannot add.");
    checkFails("MATCH (w:W) WHERE w.id < 2 RETURN sum(w.v)", "LBJ-processor-aggregate-overflow");
    check("MATCH (w:W) RETURN 0, sum(w.v)", List.of(Arrays.asList(0L, SIX_E37)));
  }
}
