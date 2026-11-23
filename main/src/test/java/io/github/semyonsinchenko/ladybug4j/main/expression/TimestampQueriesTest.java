package io.github.semyonsinchenko.ladybug4j.main.expression;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.BoundValue;
import io.github.semyonsinchenko.ladybug4j.binder.ParameterValues;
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
import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import io.github.semyonsinchenko.ladybug4j.main.pipeline.PipelineFixture;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.parser.Parser;
import io.github.semyonsinchenko.ladybug4j.parser.query.RegularQuery;
import io.github.semyonsinchenko.ladybug4j.processor.ConstantExpressionEvaluator;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.ExpressionMapper;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatches;
import io.github.semyonsinchenko.ladybug4j.processor.TaskScheduler;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import io.github.semyonsinchenko.ladybug4j.transaction.Transaction;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Change 124, the query-specific-simd scenarios end to end: timestamp filters, casts and constants
 * over an in-memory table, with 1 and 3 workers in interpreted, eager and adaptive execution,
 * against results derived from native's conversion rules. Eager execution runs every region
 * generated. Constant folding of a timestamp cast goes through the constant evaluator (design D7).
 *
 * <p>Table {@code T(id, d, ts, ns, ms, sec, tz)} of {@code N} rows around 2024-06-01, with values
 * before and after a day boundary and nanosecond remainders of both signs; see the value methods
 * for the nulls. Table {@code O(id, sec)} holds one {@code TIMESTAMP_SEC} beyond the µs range.
 */
@Timeout(300)
class TimestampQueriesTest {

  private static final int N = 600;

  /** {@code 2024-06-01 00:00:00} in µs; day 19875. */
  private static final long JUNE_2024 = 1_717_200_000_000_000L;

  private static final long MICROS_PER_DAY = 86_400_000_000L;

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
                property("d", LogicalTypeId.DATE),
                property("ts", LogicalTypeId.INT64),
                property("ns", LogicalTypeId.INT64),
                property("ms", LogicalTypeId.INT64),
                property("sec", LogicalTypeId.INT64),
                property("tz", LogicalTypeId.INT64))
            .node(
                "O",
                "id",
                property("id", LogicalTypeId.INT64),
                property("sec", LogicalTypeId.INT64))
            .build();
    for (Map.Entry<String, LogicalTypeId> column :
        Map.of(
                "ts", LogicalTypeId.TIMESTAMP,
                "ns", LogicalTypeId.TIMESTAMP_NS,
                "ms", LogicalTypeId.TIMESTAMP_MS,
                "sec", LogicalTypeId.TIMESTAMP_SEC,
                "tz", LogicalTypeId.TIMESTAMP_TZ)
            .entrySet()) {
      catalog =
          InMemoryTables.withPropertyType(
              catalog, "T", column.getKey(), LogicalType.of(column.getValue()));
    }
    catalog =
        InMemoryTables.withPropertyType(
            catalog, "O", "sec", LogicalType.of(LogicalTypeId.TIMESTAMP_SEC));
    Object[] ids = new Object[N];
    Object[] ds = new Object[N];
    Object[] tss = new Object[N];
    Object[] nss = new Object[N];
    Object[] mss = new Object[N];
    Object[] secs = new Object[N];
    Object[] tzs = new Object[N];
    for (int i = 0; i < N; i++) {
      ids[i] = (long) i;
      ds[i] = d(i) == null ? null : java.time.LocalDate.ofEpochDay(d(i));
      tss[i] = ts(i);
      nss[i] = ns(i);
      mss[i] = ms(i);
      secs[i] = sec(i);
      tzs[i] = tz(i);
    }
    tables =
        InMemoryTables.builder(catalog)
            .column("T", "id", ids)
            .column("T", "d", ds)
            .column("T", "ts", tss)
            .column("T", "ns", nss)
            .column("T", "ms", mss)
            .column("T", "sec", secs)
            .column("T", "tz", tzs)
            .column("O", "id", new Object[] {0L, 1L})
            .column("O", "sec", new Object[] {1L, 10_000_000_000_000L})
            .build();
    storage = InMemoryStorage.of(tables);
  }

  @AfterAll
  static void closeTables() {
    tables.close();
  }

  /** Days around 2024-06-01; null per 13. */
  private static Integer d(int id) {
    return id % 13 == 0 ? null : 19_870 + id % 11;
  }

  /** µs from 2024-05-19 in steps just over an hour; null per 17. */
  private static Long ts(int id) {
    return id % 17 == 0 ? null : JUNE_2024 + (id - 300) * 3_600_000_123L;
  }

  /** ns one hour apart with remainders of -500, 0 and 500 ns; null per 19. */
  private static Long ns(int id) {
    return id % 19 == 0
        ? null
        : (JUNE_2024 + (id - 300) * 3_600_000_000L) * 1000 + (id % 3 - 1) * 500L;
  }

  private static Long ms(int id) {
    return JUNE_2024 / 1000 + (id - 300) * 3_599_999L;
  }

  private static Long sec(int id) {
    return id % 7 == 0 ? null : JUNE_2024 / 1_000_000 + (id - 300) * 3601L;
  }

  private static Long tz(int id) {
    return JUNE_2024 + (id - 300) * 1_000_000L;
  }

  /** Rows of {@code query} in {@code mode} with {@code threads} workers. */
  private static List<List<Object>> run(
      String query,
      ParameterValues parameters,
      CodegenBackend backend,
      CodegenOptions.Mode mode,
      int threads) {
    PhysicalPlan plan =
        InMemoryQueries.map(storage, InMemoryStatistics.of(storage), query, parameters);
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
      MemoryScope scope = MemoryScope.create("change 124 queries", ScopeRole.QUERY);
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
    }
  }

  private static CodegenBackend backend(CodegenOptions.Mode mode) {
    return new CodegenBackend(
        CodegenOptions.defaults().withMode(mode).withAdaptiveBatchThreshold(1));
  }

  /**
   * Rows of {@code query} on a fresh backend for {@code mode}, closed once the rows are drained.
   */
  private static List<List<Object>> run(
      String query, ParameterValues parameters, CodegenOptions.Mode mode, int threads) {
    CodegenBackend backend = backend(mode);
    try {
      return run(query, parameters, backend, mode, threads);
    } finally {
      PipelineFixture.closeBackend(backend);
    }
  }

  private static void assertRows(String query, ParameterValues parameters, List<String> expected) {
    List<String> sortedExpected = new ArrayList<>(expected);
    sortedExpected.sort(null);
    for (CodegenOptions.Mode mode : MODES) {
      for (int threads : new int[] {1, 3}) {
        List<String> actual = new ArrayList<>();
        for (List<Object> row : run(query, parameters, mode, threads)) {
          actual.add(row.toString());
        }
        actual.sort(null);
        assertEquals(sortedExpected, actual, mode + ", " + threads + " workers: " + query);
      }
    }
  }

  private static String row(Object... values) {
    return java.util.Arrays.asList(values).toString();
  }

  /**
   * Spec scenario "Mixed-unit filter": {@code n.d < n.ts} compares at {@code TIMESTAMP} with the
   * date cast, {@code n.ns >= n.ts} with {@code ns} truncated to µs, and {@code CAST(n.ns AS DATE)}
   * truncates to µs, then floors by day.
   */
  @Test
  void mixedUnitFilterAndProjection() {
    List<String> expected = new ArrayList<>();
    for (int i = 0; i < N; i++) {
      Integer d = d(i);
      Long ts = ts(i);
      Long ns = ns(i);
      if (d == null || ts == null || ns == null) {
        continue;
      }
      if (d * MICROS_PER_DAY < ts && ns / 1000 >= ts) {
        expected.add(row((long) i, Math.floorDiv(ns / 1000, MICROS_PER_DAY)));
      }
    }
    assertTrue(expected.size() > 10, "rows " + expected.size());
    assertRows(
        "MATCH (n:T) WHERE n.d < n.ts AND n.ns >= n.ts RETURN n.id, CAST(n.ns AS DATE)",
        ParameterValues.empty(),
        expected);
  }

  /**
   * Spec scenario "Timestamp constants" end to end: a folded {@code timestamp('…')} and a {@code
   * TIMESTAMP_TZ} parameter in one filter.
   */
  @Test
  void timestampConstantAndParameterInAFilter() {
    long bound = JUNE_2024 + 120_000_000L;
    List<String> expected = new ArrayList<>();
    for (int i = 0; i < N; i++) {
      Long ts = ts(i);
      if (ts != null && ts >= JUNE_2024 && tz(i) < bound) {
        expected.add(row((long) i, ts));
      }
    }
    assertTrue(expected.size() > 5, "rows " + expected.size());
    assertRows(
        "MATCH (n:T) WHERE n.ts >= timestamp('2024-06-01 00:00:00') AND n.tz < $tz"
            + " RETURN n.id, n.ts",
        ParameterValues.of(
            Map.of("tz", new BoundValue.TimestampValue(LogicalTypeId.TIMESTAMP_TZ, bound))),
        expected);
  }

  /**
   * Spec scenario "Units separate cache keys" end to end: one shared eager backend compiles the
   * same shape over {@code TIMESTAMP_MS} and over {@code TIMESTAMP_SEC}; a stage shared between
   * them would scale one unit by the other's factor.
   */
  @Test
  void oneBackendKeepsTheUnitsApart() {
    CodegenBackend shared = backend(CodegenOptions.Mode.EAGER);
    try {
      for (String column : List.of("ms", "sec", "ms")) {
        List<String> expected = new ArrayList<>();
        for (int i = 0; i < N; i++) {
          Long ts = ts(i);
          Long value = column.equals("ms") ? ms(i) : sec(i);
          long micros = value == null ? 0 : column.equals("ms") ? value * 1000 : value * 1_000_000;
          if (ts != null && value != null && micros > ts) {
            expected.add(row((long) i, micros));
          }
        }
        String query =
            "MATCH (n:T) WHERE CAST(n."
                + column
                + " AS TIMESTAMP) > n.ts RETURN n.id, CAST(n."
                + column
                + " AS TIMESTAMP)";
        List<String> actual = new ArrayList<>();
        for (List<Object> row :
            run(query, ParameterValues.empty(), shared, CodegenOptions.Mode.EAGER, 1)) {
          actual.add(row.toString());
        }
        actual.sort(null);
        expected.sort(null);
        assertTrue(expected.size() > 10, column + " rows " + expected.size());
        assertEquals(expected, actual, query);
      }
    } finally {
      PipelineFixture.closeBackend(shared);
    }
  }

  /** An overflowing conversion fails the query in every mode, beyond native, which wraps. */
  @Test
  void anOverflowingCastFailsTheQueryInEveryMode() {
    for (CodegenOptions.Mode mode : MODES) {
      for (int threads : new int[] {1, 3}) {
        QueryExecutionException failure =
            assertThrows(
                QueryExecutionException.class,
                () ->
                    run(
                        "MATCH (o:O) RETURN CAST(o.sec AS TIMESTAMP)",
                        ParameterValues.empty(),
                        mode,
                        threads));
        assertTrue(
            failure
                .getMessage()
                .contains("Value 10000000000000 * 1000000 is not within INT64 range."),
            mode + ", " + threads + ": " + failure.getMessage());
      }
    }
  }

  /**
   * Design D7: the constant evaluator folds a timestamp-typed constant expression to a {@link
   * BoundValue.TimestampValue} of the result's type, and an overflowing one fails with the
   * conversion's message.
   */
  @Test
  void theConstantEvaluatorFoldsTimestampCasts() {
    io.github.semyonsinchenko.ladybug4j.function.string.Utf8ConstantPool pool =
        new io.github.semyonsinchenko.ladybug4j.function.string.Utf8ConstantPool();
    MemoryGovernor governor = new MemoryGovernor(1L << 20, new MemoryMetrics());
    try (ConstantExpressionEvaluator evaluator = new ConstantExpressionEvaluator(() -> governor)) {
      assertEquals(
          new BoundValue.TimestampValue(LogicalTypeId.TIMESTAMP_NS, -86_400_000_000_000L),
          evaluator.evaluate(
              Shapes.cast(Shapes.date(-1), LogicalType.of(LogicalTypeId.TIMESTAMP_NS)), pool));
      assertEquals(
          new BoundValue.TimestampValue(LogicalTypeId.TIMESTAMP_MS, 0L),
          evaluator.evaluate(
              Shapes.cast(
                  Shapes.timestamp(LogicalTypeId.TIMESTAMP, -1L),
                  LogicalType.of(LogicalTypeId.TIMESTAMP_MS)),
              pool));
      assertEquals(
          new BoundValue.DateValue(0),
          evaluator.evaluate(
              Shapes.cast(
                  Shapes.timestamp(LogicalTypeId.TIMESTAMP_NS, -1L),
                  LogicalType.of(LogicalTypeId.DATE)),
              pool));
      FunctionValueException failure =
          assertThrows(
              FunctionValueException.class,
              () ->
                  evaluator.evaluate(
                      Shapes.cast(
                          Shapes.timestamp(LogicalTypeId.TIMESTAMP_SEC, 10_000_000_000_000L),
                          LogicalType.of(LogicalTypeId.TIMESTAMP)),
                      pool));
      assertEquals(
          "Overflow exception: Value 10000000000000 * 1000000 is not within INT64 range.",
          failure.nativeMessage());
    } finally {
      governor.close();
    }
  }
}
