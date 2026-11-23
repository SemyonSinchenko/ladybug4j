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
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatches;
import io.github.semyonsinchenko.ladybug4j.processor.TaskScheduler;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import io.github.semyonsinchenko.ladybug4j.transaction.Transaction;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Change 123 end to end: INT128, UINT128 and DECIMAL filters, arithmetic and casts over an
 * in-memory table, with 1 and 3 workers in interpreted, eager and adaptive execution, against
 * results derived with {@code BigInteger} and {@code BigDecimal}. Eager execution runs the regions
 * generated.
 *
 * <p>Table {@code T(id, d, e, big, i64, u)} of {@code N} rows: {@code d DECIMAL(9, 2)}, {@code e
 * DECIMAL(9, 4)}, {@code big INT128} with carries between the 64-bit words, {@code i64 INT64} and
 * {@code u UINT128} above 2^127; see the value methods for the nulls.
 */
@Timeout(300)
class ExactNumericQueriesTest {

  private static final int N = 600;
  private static final BigInteger TWO_64 = BigInteger.ONE.shiftLeft(64);
  private static final BigInteger TWO_127 = BigInteger.ONE.shiftLeft(127);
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
                property("d", LogicalTypeId.INT64),
                property("e", LogicalTypeId.INT64),
                property("big", LogicalTypeId.INT128),
                property("i64", LogicalTypeId.INT64),
                property("u", LogicalTypeId.UINT128))
            .node(
                "G",
                "id",
                property("id", LogicalTypeId.INT64),
                property("h", LogicalTypeId.INT128),
                property("u", LogicalTypeId.UINT128),
                property("d", LogicalTypeId.INT64))
            .build();
    catalog = InMemoryTables.withPropertyType(catalog, "T", "d", LogicalType.decimal(9, 2));
    catalog = InMemoryTables.withPropertyType(catalog, "T", "e", LogicalType.decimal(9, 4));
    catalog = InMemoryTables.withPropertyType(catalog, "G", "d", LogicalType.decimal(38, 2));
    InMemoryTables.Builder builder = InMemoryTables.builder(catalog);
    Object[] ids = new Object[N];
    Object[] ds = new Object[N];
    Object[] es = new Object[N];
    Object[] bigs = new Object[N];
    Object[] longs = new Object[N];
    Object[] us = new Object[N];
    for (int i = 0; i < N; i++) {
      ids[i] = (long) i;
      ds[i] = d(i);
      es[i] = e(i);
      bigs[i] = big(i);
      longs[i] = i64(i);
      us[i] = u(i);
    }
    builder
        .column("T", "id", ids)
        .column("T", "d", ds)
        .column("T", "e", es)
        .column("T", "big", bigs)
        .column("T", "i64", longs)
        .column("T", "u", us)
        .column("G", "id", new Object[] {0L, 1L, 2L, 3L, 4L, 5L, 6L})
        .column("G", "h", G_H)
        .column("G", "u", G_U)
        .column("G", "d", G_D);
    tables = builder.build();
    storage = InMemoryStorage.of(tables);
  }

  /**
   * Table {@code G}'s keys: values that share one 64-bit word with another value, so a group or a
   * distinct value that compared one word only would merge them.
   */
  private static final Object[] G_H = {
    TWO_64,
    TWO_64,
    BigInteger.ONE,
    TWO_64.add(BigInteger.ONE),
    null,
    BigInteger.ONE.negate(),
    BigInteger.ONE.negate()
  };

  private static final Object[] G_U = {
    BigInteger.ZERO,
    TWO_64,
    TWO_64,
    BigInteger.ONE,
    TWO_127,
    null,
    BigInteger.ONE.shiftLeft(128).subtract(BigInteger.ONE)
  };
  private static final Object[] G_D = {
    new BigDecimal("1.00"),
    new BigDecimal("1.00"),
    new BigDecimal("-0.01"),
    new BigDecimal("18446744073709551.61"),
    null,
    new BigDecimal("-0.01"),
    new BigDecimal("0.00")
  };

  @AfterAll
  static void closeTables() {
    tables.close();
  }

  /** {@code DECIMAL(9, 2)} from -10.00 to 9.99, with ties at the second decimal; null per 13. */
  private static BigDecimal d(int id) {
    return id % 13 == 0 ? null : BigDecimal.valueOf(id * 37L % 2000 - 1000, 2);
  }

  /** {@code DECIMAL(9, 4)} from -2.0000 to 1.9999; null per 17. */
  private static BigDecimal e(int id) {
    return id % 17 == 0 ? null : BigDecimal.valueOf(id * 53L % 40000 - 20000, 4);
  }

  /** {@code INT128} around ±2^64, so sums carry between the words; null per 11. */
  private static BigInteger big(int id) {
    if (id % 11 == 0) {
      return null;
    }
    BigInteger magnitude = TWO_64.add(BigInteger.valueOf(id - 300));
    return id % 2 == 0 ? magnitude : magnitude.negate();
  }

  private static Long i64(int id) {
    return id * 1_000_003L - 150_000_000L;
  }

  /** {@code UINT128} from 2^127 up; null per 7. */
  private static BigInteger u(int id) {
    return id % 7 == 0 ? null : TWO_127.add(BigInteger.valueOf(id));
  }

  /** Rows of {@code query} in {@code mode} with {@code threads} workers. */
  private static List<List<Object>> run(String query, CodegenOptions.Mode mode, int threads) {
    PhysicalPlan plan = InMemoryQueries.map(storage, InMemoryStatistics.of(storage), query);
    CodegenBackend backend =
        new CodegenBackend(CodegenOptions.defaults().withMode(mode).withAdaptiveBatchThreshold(1));
    try {
      StatementStages stages = backend.prepare(plan);
      if (mode == CodegenOptions.Mode.EAGER) {
        // Every region that evaluates an expression runs generated; none falls back.
        for (String status : stages.regionStatus().values()) {
          assertTrue(
              status.equals("GENERATED") || status.equals("EMPTY"),
              query + " has a region that is not generated:\n" + stages.explain());
        }
      }
      MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
      try (TaskScheduler scheduler = TaskScheduler.create(threads);
          Transaction transaction = storage.transaction()) {
        MemoryScope scope = MemoryScope.create("change 123 queries", ScopeRole.QUERY);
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

  private static void assertRows(String query, List<String> expected) {
    List<String> sortedExpected = new ArrayList<>(expected);
    sortedExpected.sort(null);
    for (CodegenOptions.Mode mode : MODES) {
      for (int threads : new int[] {1, 3}) {
        List<String> actual = new ArrayList<>();
        for (List<Object> row : run(query, mode, threads)) {
          actual.add(row.toString());
        }
        actual.sort(null);
        assertEquals(sortedExpected, actual, mode + ", " + threads + " workers: " + query);
      }
    }
  }

  private static void assertFails(String query, String message) {
    for (CodegenOptions.Mode mode : MODES) {
      for (int threads : new int[] {1, 3}) {
        QueryExecutionException failure =
            assertThrows(QueryExecutionException.class, () -> run(query, mode, threads));
        assertTrue(
            failure.getMessage().contains(message),
            mode + ", " + threads + ": " + failure.getMessage());
      }
    }
  }

  private static String row(Object... values) {
    return java.util.Arrays.asList(values).toString();
  }

  /**
   * Spec scenario "Decimal filter and projection": {@code d > e} compares at {@code DECIMAL(11,
   * 4)}, {@code d + e} is a {@code DECIMAL(12, 4)} (native's sum type is {@code DECIMAL(12, 5)};
   * change 135.17, D13 adds the digit to the integer part), and {@code -d} keeps {@code DECIMAL(9,
   * 2)}.
   */
  @Test
  void decimalFilterAndProjection() {
    List<String> expected = new ArrayList<>();
    for (int i = 0; i < N; i++) {
      BigDecimal d = d(i);
      BigDecimal e = e(i);
      if (d != null && e != null && d.compareTo(e) > 0) {
        expected.add(row((long) i, d.setScale(4).add(e), d.negate()));
      }
    }
    assertTrue(expected.size() > 100);
    assertRows("MATCH (n:T) WHERE n.d > n.e RETURN n.id, n.d + n.e, -n.d", expected);
  }

  /** Spec scenario "128-bit arithmetic generated", without its overflowing row. */
  @Test
  void int128ArithmeticWithCarries() {
    List<String> expected = new ArrayList<>();
    for (int i = 0; i < N; i++) {
      BigInteger big = big(i);
      if (big != null && big.signum() > 0) {
        expected.add(
            row(
                (long) i,
                big.multiply(BigInteger.valueOf(3)),
                big.add(BigInteger.valueOf(i64(i)))));
      }
    }
    assertRows("MATCH (n:T) WHERE n.big > 0 RETURN n.id, n.big * 3, n.big + n.i64", expected);
  }

  /** Spec scenario "128-bit arithmetic generated": the overflow fails the query in every mode. */
  @Test
  void anInt128OverflowFailsTheQueryInEveryMode() {
    assertFails(
        "MATCH (n:T) WHERE n.big > 0 RETURN n.big * " + BigInteger.ONE.shiftLeft(64),
        "INT128 is out of range: cannot multiply.");
  }

  @Test
  void uint128ArithmeticAndComparisons() {
    BigInteger bound = TWO_127.add(BigInteger.valueOf(N - 20));
    List<String> expected = new ArrayList<>();
    for (int i = 0; i < N; i++) {
      BigInteger u = u(i);
      if (u != null && u.compareTo(bound) > 0) {
        expected.add(row((long) i, u.subtract(TWO_127), u.add(u.subtract(TWO_127))));
      }
    }
    assertTrue(expected.size() > 10);
    assertRows(
        // Both literals exceed the INT128 range, so they bind as UINT128.
        "MATCH (n:T) WHERE n.u > "
            + bound
            + " RETURN n.id, n.u - "
            + TWO_127
            + ", n.u + (n.u - "
            + TWO_127
            + ")",
        expected);
    assertFails("MATCH (n:T) RETURN n.u + n.u", "UINT128 is out of range: cannot add.");
  }

  /** Spec scenario "Exact numeric group keys", with COUNT(*) and COUNT(DISTINCT). */
  @Test
  void exactNumericGroupKeys() {
    for (String column : List.of("h", "u", "d")) {
      Object[] values = column.equals("h") ? G_H : column.equals("u") ? G_U : G_D;
      java.util.Map<Object, Long> groups = new java.util.HashMap<>();
      for (Object value : values) {
        groups.merge(value == null ? "null" : value, 1L, Long::sum);
      }
      List<String> expected = new ArrayList<>();
      for (var group : groups.entrySet()) {
        expected.add(row(group.getKey().equals("null") ? null : group.getKey(), group.getValue()));
      }
      assertRows("MATCH (g:G) RETURN g." + column + ", count(*)", expected);
      long distinct = groups.keySet().stream().filter(key -> !key.equals("null")).count();
      assertRows("MATCH (g:G) RETURN count(DISTINCT g." + column + ")", List.of(row(distinct)));
    }
  }

  /** Spec scenario "Exact numeric keys" end to end: ORDER BY, both directions, nulls last. */
  @Test
  void exactNumericOrderBy() {
    for (String column : List.of("h", "u", "d")) {
      Object[] values = column.equals("h") ? G_H : column.equals("u") ? G_U : G_D;
      for (boolean descending : new boolean[] {false, true}) {
        List<Integer> ids = new ArrayList<>();
        for (int i = 0; i < values.length; i++) {
          ids.add(i);
        }
        java.util.Comparator<Integer> byValue =
            java.util.Comparator.comparing(
                i -> (Comparable<Object>) values[i],
                java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder()));
        ids.sort(
            (descending ? byValue.reversed() : byValue)
                .thenComparing(java.util.Comparator.naturalOrder()));
        List<List<Object>> expected = new ArrayList<>();
        for (int i : ids) {
          expected.add(java.util.Arrays.asList((long) i, values[i]));
        }
        String query =
            "MATCH (g:G) RETURN g.id, g."
                + column
                + " ORDER BY g."
                + column
                + (descending ? " DESC" : "")
                + ", g.id";
        for (CodegenOptions.Mode mode : MODES) {
          for (int threads : new int[] {1, 3}) {
            assertEquals(expected, run(query, mode, threads), mode + ", " + threads + ": " + query);
          }
        }
      }
    }
  }

  /**
   * SUM, MIN and MAX over the 128-bit columns, grouped and ungrouped; SUM over INT64 still returns
   * its INT128 sum; an unsigned sum past 2^128 - 1 fails in every mode.
   */
  @Test
  void exactNumericAggregates() {
    BigInteger sum = BigInteger.ZERO;
    BigInteger min = null;
    BigInteger max = null;
    BigInteger longs = BigInteger.ZERO;
    for (int i = 0; i < N; i++) {
      longs = longs.add(BigInteger.valueOf(i64(i)));
      BigInteger big = big(i);
      if (big == null) {
        continue;
      }
      sum = sum.add(big);
      min = min == null || big.compareTo(min) < 0 ? big : min;
      max = max == null || big.compareTo(max) > 0 ? big : max;
    }
    BigInteger uMin = TWO_127.add(BigInteger.ONE);
    BigInteger uMax = TWO_127.add(BigInteger.valueOf(N - 1));
    assertRows(
        "MATCH (n:T) RETURN SUM(n.big), MIN(n.big), MAX(n.big), SUM(n.i64), MIN(n.u), MAX(n.u)",
        List.of(row(sum, min, max, longs, uMin, uMax)));
    List<String> grouped = new ArrayList<>();
    for (long key = 0; key < 3; key++) {
      BigInteger groupSum = BigInteger.ZERO;
      BigInteger groupMax = null;
      for (int i = 0; i < N; i++) {
        BigInteger big = big(i);
        if (i % 3 == key && big != null) {
          groupSum = groupSum.add(big);
          groupMax = groupMax == null || big.compareTo(groupMax) > 0 ? big : groupMax;
        }
      }
      grouped.add(row(key, groupSum, groupMax));
    }
    assertRows("MATCH (n:T) RETURN n.id % 3, SUM(n.big), MAX(n.big)", grouped);
    assertRows(
        "MATCH (g:G) RETURN SUM(DISTINCT g.h), MIN(DISTINCT g.u)",
        List.of(
            row(
                TWO_64.add(BigInteger.ONE).add(TWO_64.add(BigInteger.ONE)).subtract(BigInteger.ONE),
                BigInteger.ZERO)));
    assertFails("MATCH (n:T) RETURN SUM(n.u)", "UINT128 is out of range: cannot add.");
  }

  /** Rescaling casts round half away from zero; a cast to an integer divides by 10^s. */
  @Test
  void decimalCastsRoundHalfAwayFromZero() {
    List<String> expected = new ArrayList<>();
    for (int i = 0; i < N; i++) {
      BigDecimal d = d(i);
      if (d != null && i < 100) {
        expected.add(
            row(
                (long) i,
                d.setScale(1, RoundingMode.HALF_UP),
                d.setScale(0, RoundingMode.HALF_UP).longValueExact(),
                d.setScale(5)));
      }
    }
    assertRows(
        "MATCH (n:T) WHERE n.id < 100 AND n.d IS NOT NULL RETURN n.id, CAST(n.d AS DECIMAL(8,"
            + " 1)), CAST(n.d AS INT64), CAST(n.d AS DECIMAL(20, 5))",
        expected);
  }
}
