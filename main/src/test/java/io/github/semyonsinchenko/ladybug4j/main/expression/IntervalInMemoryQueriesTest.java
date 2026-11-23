package io.github.semyonsinchenko.ladybug4j.main.expression;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static io.github.semyonsinchenko.ladybug4j.main.expression.Shapes.call;
import static io.github.semyonsinchenko.ladybug4j.main.expression.Shapes.cast;
import static io.github.semyonsinchenko.ladybug4j.main.expression.Shapes.column;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundValue;
import io.github.semyonsinchenko.ladybug4j.binder.ParameterValues;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenBackend;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.codegen.StatementStages;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.types.IntervalMath;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import io.github.semyonsinchenko.ladybug4j.main.pipeline.PipelineFixture;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.parser.Parser;
import io.github.semyonsinchenko.ladybug4j.parser.query.RegularQuery;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.ExpressionMapper;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatches;
import io.github.semyonsinchenko.ladybug4j.processor.TaskScheduler;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.processor.testing.RowReferenceEvaluator;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import io.github.semyonsinchenko.ladybug4j.transaction.Transaction;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Change 144 end to end over in-memory tables of seeded values: every interval operator and sign
 * through binding, planning and execution, with 1 and 3 workers in interpreted, eager and adaptive
 * execution, against the independent row oracle. Table {@code T} holds values on which every
 * operator succeeds; table {@code X} holds field extremes, on which they fail with their errors.
 */
@Timeout(600)
class IntervalInMemoryQueriesTest {

  private static final int ROWS = 1500;
  private static final long DAY = 86_400_000_000L;
  private static final long YEAR_2020 = 1_577_836_800_000_000L;

  private static final List<CodegenOptions.Mode> MODES =
      List.of(
          CodegenOptions.Mode.INTERPRETED, CodegenOptions.Mode.EAGER, CodegenOptions.Mode.ADAPTIVE);

  private static final PropertyExpression I = column("n", "i", LogicalTypeId.INTERVAL);
  private static final PropertyExpression J = column("n", "j", LogicalTypeId.INTERVAL);
  private static final PropertyExpression D = column("n", "d", LogicalTypeId.DATE);
  private static final PropertyExpression E = column("n", "e", LogicalTypeId.DATE);
  private static final PropertyExpression TS = column("n", "t", LogicalTypeId.TIMESTAMP);
  private static final PropertyExpression U = column("n", "u", LogicalTypeId.TIMESTAMP);
  private static final PropertyExpression NS = column("n", "ns", LogicalTypeId.TIMESTAMP_NS);
  private static final PropertyExpression MS = column("n", "ms", LogicalTypeId.TIMESTAMP_MS);
  private static final PropertyExpression SEC = column("n", "sec", LogicalTypeId.TIMESTAMP_SEC);
  private static final PropertyExpression TZ = column("n", "tz", LogicalTypeId.TIMESTAMP_TZ);
  private static final PropertyExpression F = column("n", "f", LogicalTypeId.INT64);

  private static final List<PropertyExpression> COLUMNS =
      List.of(I, J, D, E, TS, U, NS, MS, SEC, TZ, F);

  private record Operator(String text, BoundExpression shape) {}

  private static InMemoryTables tables;
  private static InMemoryStorage storage;
  private static List<Map<String, Object>> safeRows;
  private static List<Map<String, Object>> extremeRows;

  private static LogicalType timestamp() {
    return LogicalType.of(LogicalTypeId.TIMESTAMP);
  }

  private static List<Operator> operators() {
    List<Operator> out = new ArrayList<>();
    out.add(new Operator("n.i + n.j", call("+", I, J)));
    out.add(new Operator("n.i - n.j", call("-", I, J)));
    out.add(new Operator("n.i * n.f", call("*", I, F)));
    out.add(new Operator("n.f * n.i", call("*", F, I)));
    out.add(new Operator("n.i / n.f", call("/", I, F)));
    out.add(new Operator("n.d + n.i", call("+", D, I)));
    out.add(new Operator("n.i + n.d", call("+", I, D)));
    out.add(new Operator("n.d - n.i", call("-", D, I)));
    out.add(new Operator("n.t + n.i", call("+", TS, I)));
    out.add(new Operator("n.i + n.t", call("+", I, TS)));
    out.add(new Operator("n.t - n.i", call("-", TS, I)));
    out.add(new Operator("n.d - n.e", call("-", D, E)));
    out.add(new Operator("n.t - n.u", call("-", TS, U)));
    out.add(new Operator("n.ns + n.i", call("+", cast(NS, timestamp()), I)));
    out.add(new Operator("n.ms - n.i", call("-", cast(MS, timestamp()), I)));
    out.add(new Operator("n.sec + n.i", call("+", cast(SEC, timestamp()), I)));
    out.add(new Operator("n.i + n.tz", call("+", I, cast(TZ, timestamp()))));
    out.add(new Operator("n.ns - n.ms", call("-", cast(NS, timestamp()), cast(MS, timestamp()))));
    for (String[] comparison :
        new String[][] {
          {"=", "EQUALS"},
          {"<>", "NOT_EQUALS"},
          {"<", "LESS_THAN"},
          {"<=", "LESS_THAN_EQUALS"},
          {">", "GREATER_THAN"},
          {">=", "GREATER_THAN_EQUALS"}
        }) {
      out.add(new Operator("n.i " + comparison[0] + " n.j", call(comparison[1], I, J)));
    }
    return out;
  }

  private static RowReferenceEvaluator.Interval safeInterval(Random random) {
    return switch (random.nextInt(4)) {
      case 0 ->
          new RowReferenceEvaluator.Interval[] {
                new RowReferenceEvaluator.Interval(1, 0, 0),
                new RowReferenceEvaluator.Interval(0, 30, 0),
                new RowReferenceEvaluator.Interval(0, 0, 720 * 3_600_000_000L),
                new RowReferenceEvaluator.Interval(0, 29, DAY),
                new RowReferenceEvaluator.Interval(-1, 0, 0),
                new RowReferenceEvaluator.Interval(0, 30, -1)
              }
              [random.nextInt(6)];
      default ->
          new RowReferenceEvaluator.Interval(
              random.nextInt(49) - 24,
              random.nextInt(121) - 60,
              (random.nextInt(97) - 48) * 3_600_000_000L + random.nextInt(2001) - 1000);
    };
  }

  private static RowReferenceEvaluator.Interval extremeInterval(Random random) {
    int[] ints = {Integer.MIN_VALUE, Integer.MIN_VALUE + 1, -1, 0, 1, Integer.MAX_VALUE};
    long[] longs = {Long.MIN_VALUE, Long.MIN_VALUE + 1, -DAY, -1, 0, 1, DAY, Long.MAX_VALUE};
    return new RowReferenceEvaluator.Interval(
        ints[random.nextInt(ints.length)],
        ints[random.nextInt(ints.length)],
        longs[random.nextInt(longs.length)]);
  }

  private static Map<String, Object> row(long id, Random random, boolean extreme) {
    Map<String, Object> row = new HashMap<>();
    row.put("id", id);
    boolean nulls = id % 11 == 0;
    row.put(
        I.uniqueName(), nulls ? null : extreme ? extremeInterval(random) : safeInterval(random));
    row.put(
        J.uniqueName(),
        id % 13 == 0 ? null : extreme ? extremeInterval(random) : safeInterval(random));
    int days = extreme ? new int[] {-106_751_991, 0, 106_751_991}[random.nextInt(3)] : 0;
    row.put(
        D.uniqueName(),
        id % 17 == 0
            ? null
            : new RowReferenceEvaluator.Date(extreme ? days : 18_000 + random.nextInt(800)));
    row.put(E.uniqueName(), new RowReferenceEvaluator.Date(18_000 + random.nextInt(800)));
    long micros =
        extreme
            ? new long[] {Long.MIN_VALUE + 1, 0, Long.MAX_VALUE - 1}[random.nextInt(3)]
            : YEAR_2020 + random.nextInt(1_000_000) * 1_000_003L;
    row.put(
        TS.uniqueName(),
        id % 19 == 0 ? null : new RowReferenceEvaluator.Timestamp(LogicalTypeId.TIMESTAMP, micros));
    row.put(
        U.uniqueName(),
        new RowReferenceEvaluator.Timestamp(
            LogicalTypeId.TIMESTAMP, YEAR_2020 + random.nextInt(1_000_000) * 999_983L));
    long base = YEAR_2020 + random.nextInt(1_000_000) * 1_000_000L;
    row.put(
        NS.uniqueName(),
        new RowReferenceEvaluator.Timestamp(
            LogicalTypeId.TIMESTAMP_NS, base * 1000 + random.nextInt(1000)));
    row.put(
        MS.uniqueName(),
        new RowReferenceEvaluator.Timestamp(LogicalTypeId.TIMESTAMP_MS, base / 1000));
    row.put(
        SEC.uniqueName(),
        new RowReferenceEvaluator.Timestamp(LogicalTypeId.TIMESTAMP_SEC, base / 1_000_000));
    row.put(TZ.uniqueName(), new RowReferenceEvaluator.Timestamp(LogicalTypeId.TIMESTAMP_TZ, base));
    long factor =
        extreme
            ? new long[] {0, -1, 2, Long.MAX_VALUE, Long.MIN_VALUE}[random.nextInt(5)]
            : (random.nextBoolean() ? 1 : -1) * (random.nextInt(9) + 1L);
    row.put(F.uniqueName(), factor);
    return row;
  }

  private static Object stored(Object value) {
    return switch (value) {
      case null -> null;
      case RowReferenceEvaluator.Interval interval ->
          new Int128(IntervalMath.word0(interval.months(), interval.days()), interval.micros());
      case RowReferenceEvaluator.Date date -> LocalDate.ofEpochDay(date.days());
      case RowReferenceEvaluator.Timestamp timestamp -> timestamp.value();
      default -> value;
    };
  }

  private static InMemoryTables.Builder columns(
      InMemoryTables.Builder builder, String table, List<Map<String, Object>> rows) {
    Object[] ids = new Object[rows.size()];
    for (int r = 0; r < ids.length; r++) {
      ids[r] = rows.get(r).get("id");
    }
    builder.column(table, "id", ids);
    for (PropertyExpression column : COLUMNS) {
      Object[] values = new Object[rows.size()];
      for (int r = 0; r < values.length; r++) {
        values[r] = stored(rows.get(r).get(column.uniqueName()));
      }
      builder.column(table, column.propertyName(), values);
    }
    return builder;
  }

  @BeforeAll
  static void createTables() {
    safeRows = new ArrayList<>();
    extremeRows = new ArrayList<>();
    Random random = new Random(144);
    for (int id = 0; id < ROWS; id++) {
      safeRows.add(row(id, random, false));
      extremeRows.add(row(id, random, true));
    }
    TestCatalog declared = new TestCatalog();
    for (String table : List.of("T", "X")) {
      declared.node(
          table,
          "id",
          property("id", LogicalTypeId.INT64),
          property("i", LogicalTypeId.INT64),
          property("j", LogicalTypeId.INT64),
          property("d", LogicalTypeId.DATE),
          property("e", LogicalTypeId.DATE),
          property("t", LogicalTypeId.INT64),
          property("u", LogicalTypeId.INT64),
          property("ns", LogicalTypeId.INT64),
          property("ms", LogicalTypeId.INT64),
          property("sec", LogicalTypeId.INT64),
          property("tz", LogicalTypeId.INT64),
          property("f", LogicalTypeId.INT64));
    }
    CatalogSnapshot catalog = declared.build();
    for (String table : List.of("T", "X")) {
      for (PropertyExpression column : COLUMNS) {
        if (column.type().id() != LogicalTypeId.DATE && column.type().id() != LogicalTypeId.INT64) {
          catalog =
              InMemoryTables.withPropertyType(catalog, table, column.propertyName(), column.type());
        }
      }
    }
    InMemoryTables.Builder builder = InMemoryTables.builder(catalog);
    columns(builder, "T", safeRows);
    columns(builder, "X", extremeRows);
    tables = builder.build();
    storage = InMemoryStorage.of(tables);
  }

  @AfterAll
  static void closeTables() {
    tables.close();
  }

  private static List<List<Object>> run(
      String query, ParameterValues parameters, CodegenOptions.Mode mode, int threads) {
    CodegenBackend backend =
        new CodegenBackend(CodegenOptions.defaults().withMode(mode).withAdaptiveBatchThreshold(1));
    PhysicalPlan plan =
        InMemoryQueries.map(storage, InMemoryStatistics.of(storage), query, parameters);
    StatementStages stages = backend.prepare(plan);
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    try (TaskScheduler scheduler = TaskScheduler.create(threads);
        Transaction transaction = storage.transaction()) {
      MemoryScope scope = MemoryScope.create("change 144 queries", ScopeRole.QUERY);
      ExecutionContext context =
          ExecutionContext.create(
              transaction,
              governor,
              scope,
              ExecutionOptions.withThreads(threads),
              stages.bindingsForExecution(),
              0,
              ExpressionMapper.executionParameters(
                  ((RegularQuery) Parser.parseQuery(query).getFirst()).parameterNames(),
                  parameters));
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
      PipelineFixture.closeBackend(backend);
    }
  }

  /** The oracle's value in the form the result rows hold it. */
  private static Object result(Object value) {
    return switch (value) {
      case RowReferenceEvaluator.Date date -> (long) date.days();
      case RowReferenceEvaluator.Timestamp timestamp -> timestamp.value();
      case null, default -> value;
    };
  }

  private static String message(FunctionValueException failure) {
    String text = failure.nativeMessage();
    int prefix = text.indexOf(" exception: ");
    return prefix < 0 ? text : text.substring(prefix + " exception: ".length());
  }

  /**
   * One operator over {@code rows}: the rows the oracle computes, or a failure whose message is the
   * oracle's for one of the failing rows, since workers meet those rows in any order.
   */
  private static void check(
      String table, Operator operator, List<Map<String, Object>> rows, String filter, int modulo) {
    List<String> expected = new ArrayList<>();
    Set<String> errors = new LinkedHashSet<>();
    for (Map<String, Object> row : rows) {
      long id = (Long) row.get("id");
      if (modulo > 1 && id % modulo != 0) {
        continue;
      }
      try {
        expected.add(
            java.util.Arrays.asList(
                    id, result(RowReferenceEvaluator.evaluate(operator.shape(), row)))
                .toString());
      } catch (FunctionValueException failure) {
        errors.add(message(failure));
      }
    }
    expected.sort(null);
    String query = "MATCH (n:" + table + ")" + filter + " RETURN n.id, " + operator.text();
    for (CodegenOptions.Mode mode : MODES) {
      for (int threads : new int[] {1, 3}) {
        String context = mode + ", " + threads + " workers: " + query;
        if (errors.isEmpty()) {
          List<String> actual = new ArrayList<>();
          for (List<Object> values : run(query, ParameterValues.empty(), mode, threads)) {
            actual.add(values.toString());
          }
          actual.sort(null);
          assertEquals(expected, actual, context);
        } else {
          QueryExecutionException failure =
              assertThrows(
                  QueryExecutionException.class,
                  () -> run(query, ParameterValues.empty(), mode, threads),
                  context);
          String text = String.valueOf(failure.getMessage());
          assertTrue(errors.stream().anyMatch(text::contains), context + " failed with " + text);
        }
      }
    }
  }

  @Test
  void everyOperatorEqualsTheOracleOnEveryTier() {
    for (Operator operator : operators()) {
      check("T", operator, safeRows, "", 1);
    }
  }

  @Test
  void aSelectionReachesTheOperatorsOnEveryTier() {
    for (Operator operator : operators()) {
      check("T", operator, safeRows, " WHERE n.id % 7 = 0", 7);
    }
  }

  @Test
  void fieldExtremesFailWithTheOracleErrorOnEveryTier() {
    int failing = 0;
    for (Operator operator : operators()) {
      boolean fails = false;
      for (Map<String, Object> row : extremeRows) {
        try {
          RowReferenceEvaluator.evaluate(operator.shape(), row);
        } catch (FunctionValueException failure) {
          fails = true;
          break;
        }
      }
      failing += fails ? 1 : 0;
      check("X", operator, extremeRows, "", 1);
    }
    assertTrue(failing >= 10, failing + " operators reached their errors");
  }

  @Test
  void aParameterChangesBetweenExecutionsOnEveryTier() {
    String query = "MATCH (n:T) WHERE n.i = $p RETURN n.id";
    for (BoundValue.IntervalValue value :
        List.of(
            new BoundValue.IntervalValue(1, 0, 0),
            new BoundValue.IntervalValue(0, 30, 0),
            new BoundValue.IntervalValue(0, 0, 720 * 3_600_000_000L))) {
      List<String> expected = new ArrayList<>();
      for (Map<String, Object> row : safeRows) {
        RowReferenceEvaluator.Interval stored =
            (RowReferenceEvaluator.Interval) row.get(I.uniqueName());
        if (stored != null
            && 30L * stored.months() * DAY + stored.days() * DAY + stored.micros() == 30 * DAY) {
          expected.add(List.of(row.get("id")).toString());
        }
      }
      assertFalse(expected.isEmpty());
      expected.sort(null);
      for (CodegenOptions.Mode mode : MODES) {
        for (int threads : new int[] {1, 3}) {
          List<String> actual = new ArrayList<>();
          for (List<Object> values :
              run(query, ParameterValues.of(Map.of("p", value)), mode, threads)) {
            actual.add(values.toString());
          }
          actual.sort(null);
          assertEquals(expected, actual, mode + ", " + threads + " workers");
        }
      }
    }
  }

  @Test
  void aCaseWithAnIntervalResultRunsOnTheScalarEvaluatorsInEveryMode() {
    String query =
        "MATCH (n:T) WHERE n.id < 200 RETURN n.id,"
            + " CASE WHEN n.id % 2 = 0 THEN n.i ELSE interval('1 day') END";
    List<String> expected = new ArrayList<>();
    for (Map<String, Object> row : safeRows) {
      long id = (Long) row.get("id");
      if (id < 200) {
        Object value =
            id % 2 == 0 ? row.get(I.uniqueName()) : new RowReferenceEvaluator.Interval(0, 1, 0);
        expected.add(java.util.Arrays.asList(id, value).toString());
      }
    }
    expected.sort(null);
    for (CodegenOptions.Mode mode : MODES) {
      for (int threads : new int[] {1, 3}) {
        List<String> actual = new ArrayList<>();
        for (List<Object> values : run(query, ParameterValues.empty(), mode, threads)) {
          actual.add(values.toString());
        }
        actual.sort(null);
        assertEquals(expected, actual, mode + ", " + threads + " workers");
      }
    }
    PhysicalPlan plan = InMemoryQueries.map(storage, InMemoryStatistics.of(storage), query);
    CodegenBackend backend =
        new CodegenBackend(CodegenOptions.defaults().withMode(CodegenOptions.Mode.EAGER));
    try {
      String explain = backend.prepare(plan).explain();
      assertTrue(explain.contains("CASE result is an INTERVAL value"), explain);
    } finally {
      PipelineFixture.closeBackend(backend);
    }
  }
}
