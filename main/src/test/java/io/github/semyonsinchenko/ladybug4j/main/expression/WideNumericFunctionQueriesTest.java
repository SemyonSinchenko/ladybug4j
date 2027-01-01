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
import io.github.semyonsinchenko.ladybug4j.function.scalar.GammaMath;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * {@code ABS}, {@code FLOOR} and {@code CEIL} over {@code INT128}, {@code UINT128} and decimals of
 * every physical width, and {@code GAMMA} and {@code LGAMMA}, over columns in every tier with 1 and
 * 4 workers, equal to native v0.22.1's values and to the folded constants.
 */
@Timeout(300)
class WideNumericFunctionQueriesTest {

  private static final BigInteger INT128_MIN = BigInteger.ONE.shiftLeft(127).negate();
  private static final BigInteger INT128_MAX =
      BigInteger.ONE.shiftLeft(127).subtract(BigInteger.ONE);
  private static final BigInteger UINT128_MAX =
      BigInteger.ONE.shiftLeft(128).subtract(BigInteger.ONE);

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
                property("h", LogicalTypeId.INT128),
                property("u", LogicalTypeId.UINT128),
                property("d4", LogicalType.decimal(4, 2)),
                property("d9", LogicalType.decimal(9, 3)),
                property("d18", LogicalType.decimal(18, 4)),
                property("d38", LogicalType.decimal(38, 38)),
                property("w38", LogicalType.decimal(38, 0)),
                property("x", LogicalTypeId.DOUBLE))
            .node(
                "M", "id", property("id", LogicalTypeId.INT64), property("h", LogicalTypeId.INT128))
            .build();
    BigDecimal almostOne = new BigDecimal("0." + "9".repeat(38));
    BigDecimal widest = new BigDecimal(BigInteger.TEN.pow(38).subtract(BigInteger.ONE));
    return InMemoryTables.builder(catalog)
        .column("T", "id", 0L, 1L, 2L, 3L, 4L)
        .column("T", "h", INT128_MAX, BigInteger.valueOf(-7), BigInteger.ZERO, BigInteger.ONE, null)
        .column("T", "u", UINT128_MAX, BigInteger.ONE, BigInteger.ZERO, BigInteger.TWO, null)
        .column(
            "T",
            "d4",
            new BigDecimal("-12.35"),
            new BigDecimal("99.99"),
            new BigDecimal("-0.50"),
            new BigDecimal("-99.99"),
            null)
        .column(
            "T",
            "d9",
            new BigDecimal("123456.001"),
            new BigDecimal("-0.001"),
            new BigDecimal("7.000"),
            new BigDecimal("-999999.999"),
            null)
        .column(
            "T",
            "d18",
            new BigDecimal("-0.0001"),
            new BigDecimal("99999999999999.9999"),
            new BigDecimal("12.5000"),
            new BigDecimal("-12.5000"),
            null)
        .column(
            "T",
            "d38",
            almostOne.negate(),
            new BigDecimal("0.5").setScale(38),
            BigDecimal.ZERO.setScale(38),
            new BigDecimal("1E-38"),
            null)
        .column("T", "w38", widest, widest.negate(), BigDecimal.ONE, BigDecimal.ZERO, null)
        .column("T", "x", 0.5, 5.0, -2.5, 171.0, null)
        .column("M", "id", 0L)
        .column("M", "h", INT128_MIN)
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

  private static BigDecimal decimal(String text) {
    return new BigDecimal(text);
  }

  @Test
  void wideIntegersKeepTheirValueAndAbsNegatesTheSigned() {
    check(
        "MATCH (t:T) RETURN t.id, abs(t.h), floor(t.h), ceil(t.h), abs(t.u), floor(t.u),"
            + " ceiling(t.u)",
        List.of(
            Arrays.asList(
                0L, INT128_MAX, INT128_MAX, INT128_MAX, UINT128_MAX, UINT128_MAX, UINT128_MAX),
            Arrays.asList(
                1L,
                BigInteger.valueOf(7),
                BigInteger.valueOf(-7),
                BigInteger.valueOf(-7),
                BigInteger.ONE,
                BigInteger.ONE,
                BigInteger.ONE),
            Arrays.asList(
                2L,
                BigInteger.ZERO,
                BigInteger.ZERO,
                BigInteger.ZERO,
                BigInteger.ZERO,
                BigInteger.ZERO,
                BigInteger.ZERO),
            Arrays.asList(
                3L,
                BigInteger.ONE,
                BigInteger.ONE,
                BigInteger.ONE,
                BigInteger.TWO,
                BigInteger.TWO,
                BigInteger.TWO),
            Arrays.asList(4L, null, null, null, null, null, null)));
  }

  @Test
  void absOfTheSmallestInt128Fails() {
    for (CodegenOptions.Mode mode : CodegenOptions.Mode.values()) {
      RuntimeException error =
          assertThrows(
              RuntimeException.class,
              () -> query("MATCH (m:M) RETURN abs(m.h)", mode, 1),
              mode.name());
      assertTrue(
          String.valueOf(error.getMessage())
              .contains("INT128 is out of range: cannot negate INT128_MIN"),
          mode + ": " + error.getMessage());
    }
  }

  @Test
  void decimalsOfEveryWidthRoundToScaleZero() {
    check(
        "MATCH (t:T) RETURN t.id, floor(t.d4), ceil(t.d4), abs(t.d4), floor(t.d9), ceil(t.d9),"
            + " floor(t.d18), ceil(t.d18), abs(t.d18)",
        List.of(
            Arrays.asList(
                0L,
                decimal("-13"),
                decimal("-12"),
                decimal("12.35"),
                decimal("123456"),
                decimal("123457"),
                decimal("-1"),
                decimal("0"),
                decimal("0.0001")),
            Arrays.asList(
                1L,
                decimal("99"),
                decimal("100"),
                decimal("99.99"),
                decimal("-1"),
                decimal("0"),
                decimal("99999999999999"),
                decimal("100000000000000"),
                decimal("99999999999999.9999")),
            Arrays.asList(
                2L,
                decimal("-1"),
                decimal("0"),
                decimal("0.50"),
                decimal("7"),
                decimal("7"),
                decimal("12"),
                decimal("13"),
                decimal("12.5000")),
            Arrays.asList(
                3L,
                decimal("-100"),
                decimal("-99"),
                decimal("99.99"),
                decimal("-1000000"),
                decimal("-999999"),
                decimal("-13"),
                decimal("-12"),
                decimal("12.5000")),
            Arrays.asList(4L, null, null, null, null, null, null, null, null)));
  }

  @Test
  void precision38DecimalsRoundWithoutOverflow() {
    BigDecimal widest = new BigDecimal(BigInteger.TEN.pow(38).subtract(BigInteger.ONE));
    check(
        "MATCH (t:T) RETURN t.id, floor(t.d38), ceil(t.d38), abs(t.d38), floor(t.w38),"
            + " ceil(t.w38), abs(t.w38)",
        List.of(
            Arrays.asList(
                0L,
                decimal("-1"),
                decimal("0"),
                new BigDecimal("0." + "9".repeat(38)),
                widest,
                widest,
                widest),
            Arrays.asList(
                1L,
                decimal("0"),
                decimal("1"),
                new BigDecimal("0.5").setScale(38),
                widest.negate(),
                widest.negate(),
                widest),
            Arrays.asList(
                2L,
                decimal("0"),
                decimal("0"),
                BigDecimal.ZERO.setScale(38),
                decimal("1"),
                decimal("1"),
                decimal("1")),
            Arrays.asList(
                3L,
                decimal("0"),
                decimal("1"),
                new BigDecimal("1E-38").setScale(38),
                decimal("0"),
                decimal("0"),
                decimal("0")),
            Arrays.asList(4L, null, null, null, null, null, null)));
  }

  @Test
  void gammaOverColumnsEqualsTheFoldedConstants() {
    check(
        "MATCH (t:T) RETURN t.id, gamma(t.x), lgamma(t.x)",
        List.of(
            Arrays.asList(0L, GammaMath.gamma(0.5), GammaMath.logGamma(0.5)),
            Arrays.asList(1L, 24.0, GammaMath.logGamma(5.0)),
            Arrays.asList(2L, GammaMath.gamma(-2.5), GammaMath.logGamma(-2.5)),
            Arrays.asList(3L, 7.257415615307999e306, GammaMath.logGamma(171.0)),
            Arrays.asList(4L, null, null)));
    check(
        "MATCH (t:T {id: 0}) RETURN t.id, gamma(0.5), lgamma(0.5), gamma(-2.5), lgamma(-2.5)",
        List.of(
            Arrays.asList(
                0L,
                GammaMath.gamma(0.5),
                GammaMath.logGamma(0.5),
                GammaMath.gamma(-2.5),
                GammaMath.logGamma(-2.5))));
  }
}
