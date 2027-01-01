package io.github.semyonsinchenko.ladybug4j.main.expression;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.binder.bound.ParameterValues;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.model.Utf8ConstantPool;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Native's casts between {@code STRING} and the scalar types over columns and constants, in every
 * tier with 1 and 4 workers: the text of each type, the parse of each type with its errors, and the
 * casts the binder inserts for comparisons, inline maps and string functions. Expected values are
 * native v0.22.1's, checked against the released library.
 */
@Timeout(300)
class StringCastQueriesTest {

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
                property("f", LogicalTypeId.FLOAT),
                property("d", LogicalTypeId.DOUBLE),
                property("b", LogicalTypeId.BOOL),
                property("h", LogicalTypeId.INT128),
                property("u", LogicalTypeId.UINT128),
                property("dec", LogicalType.decimal(9, 2)),
                property("wide", LogicalType.decimal(38, 3)),
                property("dt", LogicalTypeId.DATE),
                property("ts", LogicalTypeId.TIMESTAMP),
                property("tz", LogicalTypeId.TIMESTAMP_TZ),
                property("ns", LogicalTypeId.TIMESTAMP_NS),
                property("ms", LogicalTypeId.TIMESTAMP_MS),
                property("sec", LogicalTypeId.TIMESTAMP_SEC),
                property("s", LogicalTypeId.STRING),
                property("n", LogicalTypeId.STRING))
            .node("P", "id", property("id", LogicalTypeId.INT64))
            .build();
    BigInteger int128Min = BigInteger.ONE.shiftLeft(127).negate();
    BigInteger uint128Max = BigInteger.ONE.shiftLeft(128).subtract(BigInteger.ONE);
    return InMemoryTables.builder(catalog)
        .column("T", "id", 0L, 1L, 2L, 3L)
        .column("T", "f", 0.1f, -1.5f, 1e30f, null)
        .column("T", "d", 1.5, -1e-7, 1e20, null)
        .column("T", "b", true, false, true, null)
        .column("T", "h", int128Min, BigInteger.ZERO, BigInteger.TEN.pow(30), null)
        .column("T", "u", uint128Max, BigInteger.ONE, BigInteger.ZERO, null)
        .column(
            "T",
            "dec",
            new BigDecimal("-0.05"),
            new BigDecimal("1.50"),
            new BigDecimal("15.00"),
            null)
        .column(
            "T",
            "wide",
            new BigDecimal("12345678901234567890.123"),
            new BigDecimal("-0.001"),
            new BigDecimal("0.000"),
            null)
        .column(
            "T",
            "dt",
            LocalDate.of(2024, 1, 5),
            LocalDate.of(1, 1, 1),
            LocalDate.of(0, 12, 31),
            null)
        // 2024-01-05 10:11:12.5, 1969-12-31 23:59:59.5, 2024-01-05 10:11:12.12
        .column("T", "ts", 1_704_449_472_500_000L, -500_000L, 1_704_449_472_120_000L, null)
        .column("T", "tz", 1_704_449_472_500_000L, 0L, -1L, null)
        .column("T", "ns", 1_704_449_472_123_456_789L, -1_500L, 0L, null)
        .column("T", "ms", 1_704_449_472_123L, -1L, 0L, null)
        .column("T", "sec", 1_704_449_472L, -1L, 0L, null)
        .column("T", "s", " 12 ", "-7", "1.5", null)
        .column("T", "n", "1", "Ann", "2", null)
        .column("P", "id", 1L, 2L, 10L)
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

  /**
   * Fails with {@code message}: a binding failure carries native's exception-class prefix, a
   * run-time failure the bare native text.
   */
  private static void fails(String cypher, String message) {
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

  @Test
  void numbersAndBoolsToText() {
    check(
        "MATCH (t:T) RETURN t.id, CAST(t.f AS STRING), CAST(t.d AS STRING), CAST(t.b AS STRING),"
            + " CAST(t.h AS STRING), CAST(t.u AS STRING)",
        List.of(
            Arrays.asList(
                0L,
                "0.100000",
                "1.500000",
                "True",
                "-170141183460469231731687303715884105728",
                "340282366920938463463374607431768211455"),
            Arrays.asList(1L, "-1.500000", "-0.000000", "False", "0", "1"),
            Arrays.asList(
                2L,
                "1000000015047466219876688855040.000000",
                "100000000000000000000.000000",
                "True",
                "1000000000000000000000000000000",
                "0"),
            Arrays.asList(3L, null, null, null, null, null)));
  }

  @Test
  void decimalsToText() {
    check(
        "MATCH (t:T) RETURN t.id, CAST(t.dec AS STRING), CAST(t.wide AS STRING)",
        List.of(
            Arrays.asList(0L, "-0.05", "12345678901234567890.123"),
            Arrays.asList(1L, "1.50", "-0.001"),
            Arrays.asList(2L, "15.00", "0.000"),
            Arrays.asList(3L, null, null)));
  }

  @Test
  void temporalValuesToText() {
    check(
        "MATCH (t:T) RETURN t.id, CAST(t.dt AS STRING), CAST(t.ts AS STRING),"
            + " CAST(t.tz AS STRING), CAST(t.ns AS STRING), CAST(t.ms AS STRING),"
            + " CAST(t.sec AS STRING)",
        List.of(
            Arrays.asList(
                0L,
                "2024-01-05",
                "2024-01-05 10:11:12.5",
                "2024-01-05 10:11:12.5+00",
                "2024-01-05 10:11:12.123456",
                "2024-01-05 10:11:12.123",
                "2024-01-05 10:11:12"),
            Arrays.asList(
                1L,
                "0001-01-01",
                "1969-12-31 23:59:59.5",
                "1970-01-01 00:00:00+00",
                "1969-12-31 23:59:59.999999",
                "1969-12-31 23:59:59.999",
                "1969-12-31 23:59:59"),
            Arrays.asList(
                2L,
                "0001-12-31 (BC)",
                "2024-01-05 10:11:12.12",
                "1969-12-31 23:59:59.999999+00",
                "1970-01-01 00:00:00",
                "1970-01-01 00:00:00",
                "1970-01-01 00:00:00"),
            Arrays.asList(3L, null, null, null, null, null, null)));
  }

  @Test
  void textToNumbersOverColumns() {
    check(
        "MATCH (t:T) WHERE t.id <> 2 RETURN t.id, CAST(t.s AS INT64), to_int8(t.s),"
            + " CAST(t.s AS INT128), to_double(t.s), to_float(t.s), CAST(t.s AS DECIMAL(5, 2))",
        List.of(
            Arrays.asList(
                0L, 12L, 12L, BigInteger.valueOf(12), 12.0, 12.0, new BigDecimal("12.00")),
            Arrays.asList(
                1L, -7L, -7L, BigInteger.valueOf(-7), -7.0, -7.0, new BigDecimal("-7.00")),
            Arrays.asList(3L, null, null, null, null, null, null)));
    check(
        "MATCH (t:T) WHERE t.id = 2 RETURN t.id, to_double(t.s), CAST(t.s AS DECIMAL(5, 0))",
        List.of(Arrays.asList(2L, 1.5, new BigDecimal("2"))));
    fails(
        "MATCH (t:T) RETURN CAST(t.s AS INT64)",
        "Cast failed. Could not convert \"1.5\" to INT64.");
    fails(
        "MATCH (t:T) WHERE t.id = 1 RETURN CAST(t.s AS UINT8)",
        "Cast failed. Could not convert \"-7\" to UINT8.");
    fails("MATCH (t:T) WHERE t.id = 0 RETURN to_bool(t.s)", "Value  12  is not a valid boolean");
  }

  @Test
  void textConstantsFoldOrFailAtBinding() {
    check(
        "RETURN 0, CAST(' 12 ' AS INT64), CAST('-0' AS UINT128), to_bool('T'),"
            + " CAST('1.235' AS DECIMAL(5, 2)), CAST('1e3' AS DOUBLE), to_serial('7')",
        List.of(Arrays.asList(0L, 12L, BigInteger.ZERO, true, new BigDecimal("1.24"), 1000.0, 7L)));
    fails(
        "RETURN CAST('+1' AS INT64)",
        "Conversion exception: Cast failed. Could not convert \"+1\" to INT64.");
    fails("RETURN to_double('x')", "Conversion exception: Cast failed. x is not in DOUBLE range.");
    fails(
        "RETURN CAST('999.995' AS DECIMAL(5, 2))",
        "Conversion exception: Cast failed. 999.995 is not in DECIMAL(5, 2) range.");
    fails(
        "RETURN CAST('1.2.3' AS DECIMAL(5, 2))",
        "Conversion exception: Cast failed. 1.2.3 is not in DECIMAL(5, 2) range.");
    fails("RETURN to_bool('yes')", "Conversion exception: Value yes is not a valid boolean");
    fails(
        "RETURN CAST(1 AS BOOL)",
        "Conversion exception: Unsupported casting function from INT64 to BOOL.");
    fails(
        "RETURN CAST(true AS INT64)",
        "Conversion exception: Unsupported casting function from BOOL to INT64.");
  }

  @Test
  void comparisonsCastTheStringSide() {
    check("MATCH (p:P) WHERE p.id = '1' RETURN p.id", List.of(List.of(1L)));
    check("MATCH (p:P) WHERE ' 2 ' = p.id RETURN p.id", List.of(List.of(2L)));
    check("MATCH (p:P {id: '10'}) RETURN p.id", List.of(List.of(10L)));
    check("MATCH (t:T) WHERE t.d = '1.5' RETURN t.id", List.of(List.of(0L)));
    check("MATCH (t:T) WHERE t.b = 'f' RETURN t.id", List.of(List.of(1L)));
    check("MATCH (t:T) WHERE t.dec = '1.499' RETURN t.id", List.of(List.of(1L)));
    check("MATCH (t:T {n: 2}) RETURN t.id", List.of(List.of(2L)));
    fails(
        "MATCH (p:P) WHERE p.id = 'abc' RETURN p.id",
        "Conversion exception: Cast failed. Could not convert \"abc\" to INT64.");
    fails(
        "MATCH (t:T) WHERE t.n = 1 RETURN t.id",
        "Cast failed. Could not convert \"Ann\" to INT64.");
  }

  /** A parameter is never folded, so its cast to the compared column's type runs per row. */
  @Test
  void aStringParameterIsCastAtRunTime() {
    String cypher = "MATCH (p:P) WHERE p.id = $id RETURN p.id";
    for (CodegenOptions.Mode mode : CodegenOptions.Mode.values()) {
      for (int threads : new int[] {1, 4}) {
        for (InMemoryQueries.Outcome outcome : parameterized(cypher, " 10 ", mode, threads)) {
          assertEquals(List.of(List.of(10L)), outcome.rows(), cypher + " " + mode + " x" + threads);
        }
        RuntimeException error =
            assertThrows(
                RuntimeException.class, () -> parameterized(cypher, "x", mode, threads), cypher);
        assertTrue(
            String.valueOf(error.getMessage())
                .contains("Cast failed. Could not convert \"x\" to INT64."),
            cypher + " " + mode + " x" + threads + ": " + error.getMessage());
      }
    }
  }

  private static List<InMemoryQueries.Outcome> parameterized(
      String cypher, String id, CodegenOptions.Mode mode, int threads) {
    try (Utf8ConstantPool strings = new Utf8ConstantPool()) {
      return InMemoryQueries.executeRepeatedly(
          STORAGE,
          InMemoryStatistics.of(STORAGE),
          cypher,
          ParameterValues.of(Map.of("id", new BoundValue.StringValue(strings.encode(id)))),
          ExecutionOptions.withThreads(threads),
          CodegenOptions.defaults().withMode(mode).withAdaptiveTimeBudget(Duration.ZERO),
          2);
    }
  }

  @Test
  void stringFunctionsCastTheirArguments() {
    check(
        "MATCH (t:T) WHERE t.d CONTAINS '1.5' RETURN t.id, lower(t.d), upper(t.b), size(t.dec)",
        List.of(Arrays.asList(0L, "1.500000", "TRUE", 5L)));
  }
}
