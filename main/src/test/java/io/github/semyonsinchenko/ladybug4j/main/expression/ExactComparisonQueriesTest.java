package io.github.semyonsinchenko.ladybug4j.main.expression;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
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
import io.github.semyonsinchenko.ladybug4j.transaction.Transaction;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.IntPredicate;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Change 135.17 (D5) end to end: comparisons between mismatched exact types, whose native common
 * type is {@code DOUBLE}, are exact in interpreted, eager and adaptive execution with 1 and 3
 * workers, as filters and as projected results, against {@code BigDecimal} comparisons.
 *
 * <p>Table {@code T} has one column per exact type. Each row draws a base value (0, ±1, values
 * around 2^53, 2^63 and 2^64, the {@code INT128} limits, {@code UINT128} max, decimal fractions)
 * and each column adds its own small offset (0, ±1 or a decimal fraction) to it; a column whose
 * type cannot hold the result, and every ninth value, is null. Columns of one row are therefore
 * often equal or one unit apart where {@code DOUBLE} cannot tell them apart.
 */
@Timeout(600)
class ExactComparisonQueriesTest {

  private static final BigInteger TWO_53 = BigInteger.ONE.shiftLeft(53);
  private static final BigInteger TWO_63 = BigInteger.ONE.shiftLeft(63);
  private static final BigInteger TWO_64 = BigInteger.ONE.shiftLeft(64);
  private static final BigInteger TWO_127 = BigInteger.ONE.shiftLeft(127);
  private static final BigInteger TWO_128 = BigInteger.ONE.shiftLeft(128);

  private static final List<CodegenOptions.Mode> MODES =
      List.of(
          CodegenOptions.Mode.INTERPRETED, CodegenOptions.Mode.EAGER, CodegenOptions.Mode.ADAPTIVE);

  private static final List<String> OPERATORS = List.of("=", "<>", "<", "<=", ">", ">=");

  /** The columns of {@code T} and their types. */
  private static final Map<String, LogicalType> COLUMNS = columns();

  private static Map<String, LogicalType> columns() {
    Map<String, LogicalType> columns = new LinkedHashMap<>();
    columns.put("h", LogicalType.of(LogicalTypeId.INT128));
    columns.put("u", LogicalType.of(LogicalTypeId.UINT128));
    columns.put("i64", LogicalType.of(LogicalTypeId.INT64));
    columns.put("i8", LogicalType.of(LogicalTypeId.INT8));
    columns.put("u64", LogicalType.of(LogicalTypeId.UINT64));
    columns.put("g", LogicalType.decimal(38, 20));
    columns.put("s2", LogicalType.decimal(18, 2));
    columns.put("z", LogicalType.decimal(38, 0));
    columns.put("w", LogicalType.decimal(38, 37));
    return columns;
  }

  /**
   * The pairs whose native common type is {@code DOUBLE}: 128-bit with the other signedness,
   * decimals with 128-bit and with integers past precision 38, and decimals at scales whose union
   * exceeds precision 38.
   */
  private static final List<String[]> PAIRS =
      List.of(
          new String[] {"h", "u"},
          new String[] {"u", "h"},
          new String[] {"i64", "u"},
          new String[] {"u", "i8"},
          new String[] {"g", "i64"},
          new String[] {"u64", "g"},
          new String[] {"g", "h"},
          new String[] {"s2", "h"},
          new String[] {"h", "z"},
          new String[] {"s2", "u"},
          new String[] {"u", "g"},
          new String[] {"z", "w"},
          new String[] {"w", "s2"},
          new String[] {"g", "z"});

  private static final List<BigDecimal> BASES =
      List.of(
          BigDecimal.ZERO,
          BigDecimal.ONE,
          BigDecimal.ONE.negate(),
          new BigDecimal(TWO_53),
          new BigDecimal(TWO_53).negate(),
          new BigDecimal(TWO_63),
          new BigDecimal(TWO_63).negate(),
          new BigDecimal(TWO_64),
          new BigDecimal(TWO_127).negate(),
          new BigDecimal(TWO_127.subtract(BigInteger.ONE)),
          new BigDecimal(TWO_128.subtract(BigInteger.ONE)),
          new BigDecimal(TWO_127),
          new BigDecimal("1.5"),
          new BigDecimal("-0.25"),
          new BigDecimal("99999999999999999"),
          new BigDecimal("0.1"));

  private static final List<BigDecimal> OFFSETS =
      List.of(
          BigDecimal.ZERO,
          BigDecimal.ZERO,
          BigDecimal.ONE,
          BigDecimal.ONE.negate(),
          new BigDecimal("0.01"),
          new BigDecimal("1E-20"));

  private static final int ROWS = BASES.size() * 6;

  /** The values of each column by row; null where the type cannot hold the value. */
  private static final Map<String, BigDecimal[]> VALUES = new LinkedHashMap<>();

  private static InMemoryTables tables;
  private static InMemoryStorage storage;

  @BeforeAll
  static void createTables() {
    Random random = new Random(13517);
    TestCatalog builder = new TestCatalog();
    List<TestCatalog.Property> properties = new ArrayList<>();
    properties.add(property("id", LogicalTypeId.INT64));
    for (Map.Entry<String, LogicalType> column : COLUMNS.entrySet()) {
      LogicalType type = column.getValue();
      properties.add(
          property(
              column.getKey(),
              type.id() == LogicalTypeId.DECIMAL ? LogicalTypeId.INT64 : type.id()));
    }
    CatalogSnapshot catalog =
        builder.node("T", "id", properties.toArray(TestCatalog.Property[]::new)).build();
    for (Map.Entry<String, LogicalType> column : COLUMNS.entrySet()) {
      if (column.getValue().id() == LogicalTypeId.DECIMAL) {
        catalog = InMemoryTables.withPropertyType(catalog, "T", column.getKey(), column.getValue());
      }
    }
    InMemoryTables.Builder tableBuilder = InMemoryTables.builder(catalog);
    Object[] ids = new Object[ROWS];
    for (int row = 0; row < ROWS; row++) {
      ids[row] = (long) row;
    }
    tableBuilder.column("T", "id", ids);
    for (Map.Entry<String, LogicalType> column : COLUMNS.entrySet()) {
      BigDecimal[] values = new BigDecimal[ROWS];
      Object[] stored = new Object[ROWS];
      for (int row = 0; row < ROWS; row++) {
        BigDecimal value =
            BASES.get(row % BASES.size()).add(OFFSETS.get(random.nextInt(OFFSETS.size())));
        if (random.nextInt(9) == 0 || !fits(value, column.getValue())) {
          continue;
        }
        values[row] = value;
        stored[row] = stored(value, column.getValue());
      }
      VALUES.put(column.getKey(), values);
      tableBuilder.column("T", column.getKey(), stored);
    }
    tables = tableBuilder.build();
    storage = InMemoryStorage.of(tables);
  }

  @AfterAll
  static void closeTables() {
    tables.close();
  }

  private static boolean fits(BigDecimal value, LogicalType type) {
    if (type.extraTypeInfo() instanceof LogicalType.DecimalTypeInfo decimal) {
      BigDecimal stripped = value.stripTrailingZeros();
      return Math.max(stripped.scale(), 0) <= decimal.scale()
          && value
                  .setScale(decimal.scale())
                  .unscaledValue()
                  .abs()
                  .compareTo(BigInteger.TEN.pow(decimal.precision()))
              < 0;
    }
    if (value.stripTrailingZeros().scale() > 0) {
      return false;
    }
    BigInteger integer = value.toBigIntegerExact();
    BigInteger min;
    BigInteger max;
    switch (type.id()) {
      case INT128 -> {
        min = TWO_127.negate();
        max = TWO_127.subtract(BigInteger.ONE);
      }
      case UINT128 -> {
        min = BigInteger.ZERO;
        max = TWO_128.subtract(BigInteger.ONE);
      }
      case INT64 -> {
        min = TWO_63.negate();
        max = TWO_63.subtract(BigInteger.ONE);
      }
      case INT8 -> {
        min = BigInteger.valueOf(Byte.MIN_VALUE);
        max = BigInteger.valueOf(Byte.MAX_VALUE);
      }
      case UINT64 -> {
        min = BigInteger.ZERO;
        max = TWO_64.subtract(BigInteger.ONE);
      }
      default -> throw new IllegalArgumentException(type.toString());
    }
    return integer.compareTo(min) >= 0 && integer.compareTo(max) <= 0;
  }

  private static Object stored(BigDecimal value, LogicalType type) {
    if (type.extraTypeInfo() instanceof LogicalType.DecimalTypeInfo decimal) {
      return value.setScale(decimal.scale());
    }
    BigInteger integer = value.toBigIntegerExact();
    return switch (type.id()) {
      case INT64, INT8 -> integer.longValueExact();
      default -> integer;
    };
  }

  /** Rows of {@code query} in {@code mode} with {@code threads} workers. */
  private static List<List<Object>> run(String query, CodegenOptions.Mode mode, int threads) {
    PhysicalPlan plan = InMemoryQueries.map(storage, InMemoryStatistics.of(storage), query);
    CodegenBackend backend =
        new CodegenBackend(CodegenOptions.defaults().withMode(mode).withAdaptiveBatchThreshold(1));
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
        MemoryScope scope = MemoryScope.create("change 135.17 D5 queries", ScopeRole.QUERY);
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

  /** The exact result of {@code left <operator> right}, null for a null operand. */
  private static Boolean compare(String operator, BigDecimal left, BigDecimal right) {
    if (left == null || right == null) {
      return null;
    }
    int order = left.compareTo(right);
    return switch (operator) {
      case "=" -> order == 0;
      case "<>" -> order != 0;
      case "<" -> order < 0;
      case "<=" -> order <= 0;
      case ">" -> order > 0;
      case ">=" -> order >= 0;
      default -> throw new IllegalArgumentException(operator);
    };
  }

  /** Every pair, all six operators projected per row: exact values and nulls. */
  @Test
  void projectedComparisonsAreExact() {
    int equal = 0;
    for (String[] pair : PAIRS) {
      BigDecimal[] left = VALUES.get(pair[0]);
      BigDecimal[] right = VALUES.get(pair[1]);
      List<String> expected = new ArrayList<>();
      for (int row = 0; row < ROWS; row++) {
        List<Object> values = new ArrayList<>();
        values.add((long) row);
        for (String operator : OPERATORS) {
          values.add(compare(operator, left[row], right[row]));
        }
        equal += Boolean.TRUE.equals(values.get(1)) ? 1 : 0;
        expected.add(values.toString());
      }
      StringBuilder query = new StringBuilder("MATCH (n:T) RETURN n.id");
      for (String operator : OPERATORS) {
        query.append(", n.").append(pair[0]).append(' ').append(operator);
        query.append(" n.").append(pair[1]);
      }
      assertRows(query.toString(), expected);
    }
    assertTrue(equal > 20, "equal pairs " + equal);
  }

  /**
   * Every pair as a filter over the whole table and over the rows an earlier conjunct leaves, so
   * the comparison refines an existing selection.
   */
  @Test
  void filteredComparisonsAreExact() {
    for (int i = 0; i < PAIRS.size(); i++) {
      String[] pair = PAIRS.get(i);
      String operator = OPERATORS.get(i % OPERATORS.size());
      for (boolean refine : new boolean[] {false, true}) {
        IntPredicate first = row -> !refine || row % 3 != 1;
        List<String> expected = new ArrayList<>();
        for (int row = 0; row < ROWS; row++) {
          if (first.test(row)
              && Boolean.TRUE.equals(
                  compare(operator, VALUES.get(pair[0])[row], VALUES.get(pair[1])[row]))) {
            expected.add(List.of((long) row).toString());
          }
        }
        assertRows(
            "MATCH (n:T) WHERE "
                + (refine ? "n.id % 3 <> 1 AND " : "")
                + "n."
                + pair[0]
                + " "
                + operator
                + " n."
                + pair[1]
                + " RETURN n.id",
            expected);
      }
    }
  }

  /**
   * Constants of a mismatched exact type compare exactly as filters too: around 2^53, where the
   * {@code DOUBLE} casts of native make {@code n.u = 9007199254740992} true for 2^53 + 1.
   */
  @Test
  void constantComparisonsAreExact() {
    BigDecimal[] u = VALUES.get("u");
    BigDecimal[] g = VALUES.get("g");
    BigDecimal twoTo53 = new BigDecimal(TWO_53);
    List<String> equalU = new ArrayList<>();
    List<String> aboveG = new ArrayList<>();
    for (int row = 0; row < ROWS; row++) {
      if (u[row] != null && u[row].compareTo(twoTo53) == 0) {
        equalU.add(List.of((long) row).toString());
      }
      if (g[row] != null && g[row].compareTo(BigDecimal.ONE) > 0) {
        aboveG.add(List.of((long) row).toString());
      }
    }
    assertTrue(!equalU.isEmpty());
    assertRows("MATCH (n:T) WHERE n.u = 9007199254740992 RETURN n.id", equalU);
    assertRows("MATCH (n:T) WHERE 1 < n.g RETURN n.id", aboveG);
  }
}
