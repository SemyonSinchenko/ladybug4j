package io.github.semyonsinchenko.ladybug4j.main.expression;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenBackend;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.codegen.StatementStages;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.main.pipeline.PipelineFixture;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatches;
import io.github.semyonsinchenko.ladybug4j.processor.TaskScheduler;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import io.github.semyonsinchenko.ladybug4j.storage.transaction.Transaction;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * End to end, in interpreted, eager (every region generated) and adaptive execution with 1 and 3
 * workers: checked unsigned negation and its error order, exact {@code INT128_MIN} results, {@code
 * INT128}-backed decimals cast to {@code UINT128}, floating casts that round before the range
 * check, and decimal {@code +}, {@code -} and {@code *} result types with the added integer digit,
 * at the boundary values, with nulls and filters.
 *
 * <p>Table {@code T} has five rows: row 0 holds the zeros, {@code INT128_MIN} and the values that
 * round up to a lower bound; rows 1 and 2 hold non-zero unsigned values and values past a bound;
 * row 3 is null everywhere; row 4 holds a negative wide decimal and NaN.
 */
@Timeout(600)
class ExactDivergenceQueriesTest {

  private static final BigInteger TWO_127 = BigInteger.ONE.shiftLeft(127);
  private static final BigInteger INT128_MIN = TWO_127.negate();
  private static final BigInteger INT128_MAX = TWO_127.subtract(BigInteger.ONE);
  private static final BigInteger UINT128_MAX =
      BigInteger.ONE.shiftLeft(128).subtract(BigInteger.ONE);

  private static final List<CodegenOptions.Mode> MODES =
      List.of(
          CodegenOptions.Mode.INTERPRETED, CodegenOptions.Mode.EAGER, CodegenOptions.Mode.ADAPTIVE);

  private static InMemoryTables tables;
  private static InMemoryStorage storage;

  @BeforeAll
  static void createTables() {
    CatalogSnapshot catalog =
        new TestCatalog()
            .node(
                "T",
                "id",
                property("id", LogicalTypeId.INT64),
                property("u8", LogicalTypeId.UINT8),
                property("u16", LogicalTypeId.UINT16),
                property("u32", LogicalTypeId.UINT32),
                property("u64", LogicalTypeId.UINT64),
                property("u", LogicalTypeId.UINT128),
                property("h", LogicalTypeId.INT128),
                property("k", LogicalTypeId.INT128),
                property("g", LogicalTypeId.INT128),
                property("dbl", LogicalTypeId.DOUBLE),
                property("flt", LogicalTypeId.FLOAT),
                property("i64", LogicalTypeId.INT64),
                property("w", LogicalType.decimal(38, 10)),
                property("d", LogicalType.decimal(2, 1)),
                property("d2", LogicalType.decimal(2, 1)),
                property("e", LogicalType.decimal(4, 2)),
                property("s", LogicalType.decimal(18, 4)))
            .build();
    tables =
        InMemoryTables.builder(catalog)
            .column("T", "id", 0L, 1L, 2L, 3L, 4L)
            .column("T", "u8", 0L, 5L, 255L, null, null)
            .column("T", "u16", 0L, 7L, 65535L, null, null)
            .column("T", "u32", 0L, 9L, 4294967295L, null, null)
            .column("T", "u64", 0L, 11L, new BigInteger("18446744073709551615"), null, null)
            .column("T", "u", BigInteger.ZERO, BigInteger.valueOf(13), UINT128_MAX, null, null)
            .column("T", "h", INT128_MIN, INT128_MIN.add(BigInteger.ONE), INT128_MAX, null, null)
            .column(
                "T",
                "k",
                BigInteger.ONE.negate(),
                BigInteger.ONE,
                BigInteger.ONE.negate(),
                null,
                null)
            .column(
                "T",
                "g",
                BigInteger.TEN.pow(35),
                BigInteger.TEN.pow(30),
                BigInteger.TEN.pow(38).subtract(BigInteger.ONE),
                null,
                null)
            .column("T", "dbl", -128.4, -128.5, -128.6, null, Double.NaN)
            .column("T", "flt", -0.4f, -0.5f, -0.6f, null, Float.NaN)
            .column("T", "i64", 100L, -3L, Long.MAX_VALUE, null, null)
            .column(
                "T",
                "w",
                new BigDecimal("0.0000000000"),
                new BigDecimal("1.5000000000"),
                new BigDecimal("9999999999999999999999999999.9999999999"),
                null,
                new BigDecimal("-0.0000000001"))
            .column(
                "T",
                "d",
                new BigDecimal("9.5"),
                new BigDecimal("-9.9"),
                new BigDecimal("0.0"),
                null,
                null)
            .column(
                "T",
                "d2",
                new BigDecimal("0.5"),
                new BigDecimal("-0.1"),
                new BigDecimal("0.0"),
                null,
                null)
            .column(
                "T",
                "e",
                new BigDecimal("1.50"),
                new BigDecimal("-99.99"),
                new BigDecimal("0.01"),
                null,
                null)
            .column(
                "T",
                "s",
                new BigDecimal("99999999999999.9999"),
                new BigDecimal("1.0000"),
                new BigDecimal("-99999999999999.9999"),
                null,
                null)
            .build();
    storage = InMemoryStorage.of(tables);
  }

  @AfterAll
  static void closeTables() {
    tables.close();
  }

  private static List<List<Object>> run(String query, CodegenOptions.Mode mode, int threads) {
    PhysicalPlan plan = InMemoryQueries.map(storage, InMemoryStatistics.of(storage), query);
    CodegenBackend backend =
        new CodegenBackend(
            CodegenOptions.defaults()
                .withMode(mode)
                .withAdaptiveTimeBudget(java.time.Duration.ZERO));
    try {
      StatementStages stages = backend.prepare(plan);
      if (mode == CodegenOptions.Mode.EAGER) {
        for (String status : stages.regionStatus().values()) {
          assertTrue(
              status.equals("GENERATED") || status.equals("EMPTY"),
              query + " has a region that is not generated:\n" + stages.explain());
        }
      }
      MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
      try (TaskScheduler scheduler = TaskScheduler.create(threads);
          Transaction transaction = storage.transaction()) {
        MemoryScope scope = MemoryScope.create("exact divergence queries", ScopeRole.QUERY);
        ExecutionContext context =
            ExecutionContext.create(
                transaction,
                governor,
                scope,
                ExecutionOptions.withThreads(threads),
                stages.bindingsForExecution());
        ResultBatches.Drained table;
        try {
          table = ResultBatches.execute(scheduler, plan, context);
        } finally {
          scope.close();
        }
        try (table) {
          return PipelineFixture.rows(table);
        }
      } finally {
        assertEquals(0, governor.outstandingBytes(), query);
        governor.close();
      }
    } finally {
      PipelineFixture.closeBackend(backend);
    }
  }

  /** The rows of {@code query}, sorted, in every mode and worker count. */
  private static void assertRows(String query, String... expected) {
    List<String> want = new ArrayList<>(List.of(expected));
    want.sort(null);
    for (CodegenOptions.Mode mode : MODES) {
      for (int threads : new int[] {1, 3}) {
        List<String> actual = new ArrayList<>();
        for (List<Object> row : run(query, mode, threads)) {
          actual.add(row.toString());
        }
        actual.sort(null);
        assertEquals(want, actual, mode + ", " + threads + " workers: " + query);
      }
    }
  }

  /** {@code query} fails with {@code message} in every mode and worker count. */
  private static void assertFails(String query, String message) {
    for (CodegenOptions.Mode mode : MODES) {
      for (int threads : new int[] {1, 3}) {
        String failure =
            assertThrows(RuntimeException.class, () -> run(query, mode, threads)).getMessage();
        assertTrue(
            failure.endsWith(message),
            mode + ", " + threads + " workers: " + query + ": " + failure);
      }
    }
  }

  /** Negating 0 gives 0 and a null stays null; every non-zero value fails as 0 - x. */
  @Test
  void unsignedNegationIsChecked() {
    assertRows(
        "MATCH (n:T) WHERE n.id = 0 OR n.id = 3 RETURN n.id, -n.u8, -n.u16, -n.u32, -n.u64, -n.u",
        "[0, 0, 0, 0, 0, 0]",
        "[3, null, null, null, null, null]");
    assertFails(
        "MATCH (n:T) WHERE n.id = 1 RETURN -n.u8", "Value 0 - 5 is not within UINT8 range.");
    assertFails(
        "MATCH (n:T) WHERE n.id = 2 RETURN -n.u16", "Value 0 - 65535 is not within UINT16 range.");
    assertFails(
        "MATCH (n:T) WHERE n.id = 1 RETURN -n.u32", "Value 0 - 9 is not within UINT32 range.");
    assertFails(
        "MATCH (n:T) WHERE n.id = 2 RETURN -n.u64",
        "Value 0 - 18446744073709551615 is not within UINT64 range.");
    assertFails(
        "MATCH (n:T) WHERE n.id = 1 RETURN -n.u", "UINT128 is out of range: cannot subtract.");
    // As a filter, and behind a conjunct that keeps only the rows where it cannot fail.
    assertFails("MATCH (n:T) WHERE -n.u8 = 0 RETURN n.id", "is not within UINT8 range.");
    assertRows("MATCH (n:T) WHERE n.u8 = 0 AND -n.u8 = 0 RETURN n.id", "[0]");
  }

  /** The first error is the first failing node in post order, whatever its rows. */
  @Test
  void unsignedNegationKeepsTheErrorOrder() {
    assertFails(
        "MATCH (n:T) WHERE n.id = 1 RETURN -n.u8 + n.u8 / (n.u8 - n.u8)",
        "Value 0 - 5 is not within UINT8 range.");
    assertFails(
        "MATCH (n:T) WHERE n.id = 1 RETURN n.u8 / (n.u8 - n.u8) + -n.u8", "Divide by zero.");
    // Row 0 negates to 0 but divides by zero; row 1 fails both: the division node comes first.
    assertFails(
        "MATCH (n:T) WHERE n.id < 2 RETURN n.u16 / (n.u16 - n.u16) + -n.u16", "Divide by zero.");
    assertFails(
        "MATCH (n:T) WHERE n.id < 2 RETURN -n.u16 + n.u16 / (n.u16 - n.u16)",
        "Value 0 - 7 is not within UINT16 range.");
  }

  /** INT128_MIN operands and results are exact where representable. */
  @Test
  void int128MinimumResultsAreExact() {
    assertRows(
        "MATCH (n:T) WHERE n.id = 0 RETURN n.h * 1, n.h / 1, n.h % -1, n.h % 3, n.h - 0, n.h * 0,"
            + " n.h / 2, n.h % n.k, n.h - n.k",
        "["
            + String.join(
                ", ",
                INT128_MIN.toString(),
                INT128_MIN.toString(),
                "0",
                "-2",
                INT128_MIN.toString(),
                "0",
                TWO_127.shiftRight(1).negate().toString(),
                "0",
                INT128_MIN.add(BigInteger.ONE).toString())
            + "]");
    assertRows(
        "MATCH (n:T) WHERE n.id = 1 RETURN n.h - n.k, n.h - 1, -1 - n.h * -1",
        "[" + INT128_MIN + ", " + INT128_MIN + ", " + INT128_MIN + "]");
    assertFails(
        "MATCH (n:T) WHERE n.id = 0 RETURN n.h * n.k",
        "INT128 is out of range: cannot negate INT128_MIN");
    assertFails(
        "MATCH (n:T) WHERE n.id = 0 RETURN n.h / n.k",
        "INT128 is out of range: cannot negate INT128_MIN");
    assertFails(
        "MATCH (n:T) WHERE n.id = 0 RETURN n.h - 1", "INT128 is out of range: cannot subtract.");
  }

  /** An INT128-backed decimal casts to UINT128, rounding half away from zero. */
  @Test
  void wideDecimalsCastToUInt128() {
    assertRows(
        "MATCH (n:T) WHERE n.id < 4 RETURN n.id, CAST(n.w AS UINT128)",
        "[0, 0]",
        "[1, 2]",
        "[2, 10000000000000000000000000000]",
        "[3, null]");
    assertFails(
        "MATCH (n:T) WHERE n.id = 4 RETURN CAST(n.w AS UINT128)",
        "Cannot cast negative value to UINT128.");
  }

  /** A floating value rounds half to even before the range check. */
  @Test
  void floatingCastsRoundBeforeTheRangeCheck() {
    assertRows(
        "MATCH (n:T) WHERE n.id < 2 OR n.id = 3 RETURN n.id, CAST(n.dbl AS INT8),"
            + " CAST(n.dbl AS INT16), CAST(n.flt AS UINT8), CAST(n.flt AS UINT64),"
            + " CAST(n.flt AS UINT128)",
        "[0, -128, -128, 0, 0, 0]",
        "[1, -128, -128, 0, 0, 0]",
        "[3, null, null, null, null, null]");
    assertRows("MATCH (n:T) WHERE n.id < 4 AND CAST(n.dbl AS INT16) = -129 RETURN n.id", "[2]");
    assertFails(
        "MATCH (n:T) WHERE n.id = 2 RETURN CAST(n.dbl AS INT8)",
        "Value -128.600000 is not within INT8 range");
    assertFails(
        "MATCH (n:T) WHERE n.id = 2 RETURN CAST(n.flt AS UINT32)",
        "Value -0.600000 is not within UINT32 range");
    assertFails(
        "MATCH (n:T) WHERE n.id = 4 RETURN CAST(n.dbl AS UINT8)",
        "Value nan is not within UINT8 range");
  }

  /**
   * {@code +} and {@code -} add an integer digit (precision 18 capped over INT64-backed operands),
   * and an integer operand is {@code DECIMAL(d, 0)}.
   */
  @Test
  void decimalArithmeticGrowsTheIntegerDigits() {
    assertRows(
        "MATCH (n:T) WHERE n.id < 4 RETURN n.id, n.d + n.d2, n.d - n.d2, n.e * 100, n.s + n.i64,"
            + " n.d * n.i64",
        "[0, 10.0, 9.0, 150.00, 100000000000099.9999, 950.0]",
        "[1, -10.0, -9.8, -9999.00, -2.0000, 29.7]",
        "[2, 0.0, 0.0, 1.00, 9223272036854775807.0001, 0.0]",
        "[3, null, null, null, null, null]");
    assertRows("MATCH (n:T) WHERE n.id = 1 RETURN n.s + n.s, n.s - n.s", "[2.0000, 0.0000]");
    // An integer constant takes its value's digits: n.e + 1 is DECIMAL(5, 2), INT32-backed.
    assertRows(
        "MATCH (n:T) WHERE n.id < 4 RETURN n.id, n.e + 1, 100 * n.e",
        "[0, 2.50, 150.00]",
        "[1, -98.99, -9999.00]",
        "[2, 1.01, 1.00]",
        "[3, null, null]");
    // A product with an INT128 column, capped at precision 38: values below 10^38 are exact, and
    // one at or above it fails at run time with the multiplication error.
    assertRows(
        "MATCH (n:T) WHERE n.id < 4 RETURN n.id, n.e * n.g, n.g * n.d",
        "[0, "
            + new BigDecimal("1.50").multiply(new BigDecimal(BigInteger.TEN.pow(35)))
            + ", "
            + new BigDecimal("9.5").multiply(new BigDecimal(BigInteger.TEN.pow(35)))
            + "]",
        "[1, "
            + new BigDecimal("-99.99").multiply(new BigDecimal(BigInteger.TEN.pow(30)))
            + ", "
            + new BigDecimal("-9.9").multiply(new BigDecimal(BigInteger.TEN.pow(30)))
            + "]",
        // The largest product below 10^38: 0.01 * (10^38 - 1).
        "[2, " + new BigDecimal(BigInteger.TEN.pow(38).subtract(BigInteger.ONE), 2) + ", 0.0]",
        "[3, null, null]");
    assertFails(
        "MATCH (n:T) WHERE n.id = 0 RETURN -n.s * n.g",
        "Decimal Multiplication Result is out of range");
    assertFails(
        "MATCH (n:T) WHERE n.id = 0 RETURN n.s * n.g",
        "Decimal Multiplication Result is out of range");
    // At the precision-18 cap the sum stays INT64-backed and overflow is a checked error.
    assertFails(
        "MATCH (n:T) WHERE n.id = 0 RETURN n.s + n.s", "Decimal Addition result is out of range");
    assertFails(
        "MATCH (n:T) WHERE n.id = 2 RETURN n.s - -n.s",
        "Decimal Subtraction result is out of range");
  }

  /**
   * A remainder of operands with unequal integer digits is computed at the larger scale, where
   * native casts both operands to the remainder type and fails.
   */
  @Test
  void decimalRemaindersKeepTheOperandsIntegerDigits() {
    assertRows(
        "MATCH (n:T) WHERE n.id < 4 RETURN n.id, n.e % n.i64, n.i64 % n.e",
        "[0, 1.50, 1.00]", "[1, -0.99, -3.00]", "[2, 0.01, 0.00]", "[3, null, null]");
    assertFails("MATCH (n:T) WHERE n.id = 0 RETURN n.e % (n.i64 - 100)", "Modulo by zero.");
  }
}
