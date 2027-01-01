package io.github.semyonsinchenko.ladybug4j.main;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.binder.bound.ParameterValues;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The expression region feeding an aggregate sink computes the aggregate's argument-only columns
 * inside the sink's generated update instead of writing them (query-specific-simd "Fused aggregate
 * arguments" and "Operator stage error order"). Every query returns the interpreted rows, or fails
 * with the interpreted error, with 1 and 4 workers over more rows than one batch.
 */
@Timeout(900)
class FusedArgumentQueriesTest {

  private static final int ROWS = 5000;
  private static final int ERROR_ROWS = 600;

  private static final InMemoryStorage STORAGE = storage();
  private static final PlannerStatistics STATISTICS = InMemoryStatistics.of(STORAGE);

  private static InMemoryStorage storage() {
    TestCatalog schema =
        new TestCatalog()
            .node(
                "T",
                "id",
                property("id", LogicalTypeId.INT64),
                property("g", LogicalTypeId.INT64),
                property("amount", LogicalTypeId.INT64),
                property("x", LogicalTypeId.INT64),
                property("d", LogicalTypeId.DOUBLE),
                property("f", LogicalTypeId.FLOAT),
                property("i8", LogicalTypeId.INT8),
                property("u32", LogicalTypeId.UINT32),
                property("big", LogicalTypeId.INT128),
                property("s", LogicalTypeId.STRING))
            .node(
                "E",
                "id",
                property("id", LogicalTypeId.INT64),
                property("k", LogicalTypeId.INT64),
                property("huge", LogicalTypeId.INT128),
                property("z", LogicalTypeId.INT64),
                property("v", LogicalTypeId.INT64));
    Object[] ids = new Object[ROWS];
    Object[] groups = new Object[ROWS];
    Object[] amounts = new Object[ROWS];
    Object[] xs = new Object[ROWS];
    Object[] doubles = new Object[ROWS];
    Object[] floats = new Object[ROWS];
    Object[] bytes = new Object[ROWS];
    Object[] unsigned = new Object[ROWS];
    Object[] bigs = new Object[ROWS];
    Object[] strings = new Object[ROWS];
    String[] words = {"", "a", "Jamaica", "привет", "a string longer than twelve bytes"};
    for (int row = 0; row < ROWS; row++) {
      ids[row] = (long) row;
      groups[row] = (long) (row % 37);
      boolean nullRow = row % 11 == 10;
      amounts[row] = nullRow ? null : (long) (row * 7919 % 2001 - 1000);
      xs[row] = (long) (row % 21 - 10);
      doubles[row] = nullRow ? null : row * 0.25 - 300;
      floats[row] = (float) (row % 50) * 0.5f;
      bytes[row] = (long) (row % 200 - 100);
      unsigned[row] = (long) row * 1000;
      bigs[row] = BigInteger.ONE.shiftLeft(70).add(BigInteger.valueOf(row % 7));
      strings[row] = words[row % words.length];
    }
    Object[] errorIds = new Object[ERROR_ROWS];
    Object[] keys = new Object[ERROR_ROWS];
    Object[] huge = new Object[ERROR_ROWS];
    Object[] zs = new Object[ERROR_ROWS];
    Object[] vs = new Object[ERROR_ROWS];
    for (int row = 0; row < ERROR_ROWS; row++) {
      errorIds[row] = (long) row;
      // The update visits entries area by area, in the order the batch first meets each state
      // chunk: row 400 shares row 0's key, so its entry comes before those of rows 260 to 269,
      // whose keys are their own, in a later chunk (300 keys exceed the first chunk's 256 rows) or
      // another hash partition.
      keys[row] = (long) (row < 300 ? row : row == 400 ? 0 : row % 2);
      // Two of these already overflow an INT128 sum, at the second row.
      huge[row] = BigInteger.ONE.shiftLeft(126);
      zs[row] = (long) (row == 50 || row == 51 ? 0 : 1);
      // Out of the INT8 range at rows 260 to 269 and 400; the cast's message names the value.
      vs[row] = (long) (row >= 260 && row < 270 || row == 400 ? 1000 + row : row % 100);
    }
    return InMemoryStorage.of(
        InMemoryTables.builder(schema)
            .column("T", "id", ids)
            .column("T", "g", groups)
            .column("T", "amount", amounts)
            .column("T", "x", xs)
            .column("T", "d", doubles)
            .column("T", "f", floats)
            .column("T", "i8", bytes)
            .column("T", "u32", unsigned)
            .column("T", "big", bigs)
            .column("T", "s", strings)
            .column("E", "id", errorIds)
            .column("E", "k", keys)
            .column("E", "huge", huge)
            .column("E", "z", zs)
            .column("E", "v", vs)
            .build());
  }

  private static final ParameterValues FX =
      ParameterValues.of(Map.of("fx", new BoundValue.IntegerValue(LogicalTypeId.INT64, 3)));

  private static InMemoryQueries.Outcome run(
      String query, ParameterValues values, CodegenOptions.Mode mode, int threads) {
    return InMemoryQueries.executeRepeatedly(
            STORAGE,
            STATISTICS,
            query,
            values,
            ExecutionOptions.withThreads(threads),
            CodegenOptions.defaults().withMode(mode),
            1)
        .getFirst();
  }

  private static List<String> sorted(List<List<Object>> rows) {
    List<String> rendered = new ArrayList<>();
    for (List<Object> row : rows) {
      rendered.add(row.toString());
    }
    rendered.sort(null);
    return rendered;
  }

  /** The aggregate sink whose report names fused arguments, or -1. */
  private static int fusedSink(String report) {
    Matcher sink =
        Pattern.compile("AGGREGATE #(\\d+) status \\w+[^\\n]*\\n    fused arguments")
            .matcher(report);
    return sink.find() ? Integer.parseInt(sink.group(1)) : -1;
  }

  private static void assertFusedAsInterpreted(String query, ParameterValues values, int fused) {
    for (int threads : new int[] {1, 4}) {
      String where = query + " with " + threads + " workers";
      InMemoryQueries.Outcome interpreted =
          run(query, values, CodegenOptions.Mode.INTERPRETED, threads);
      InMemoryQueries.Outcome eager = run(query, values, CodegenOptions.Mode.EAGER, threads);
      assertEquals(sorted(interpreted.rows()), sorted(eager.rows()), where);
      String report = eager.codegenReport();
      int sink = fusedSink(report);
      assertTrue(sink >= 0, () -> where + "\n" + report);
      assertTrue(report.contains("AGGREGATE #" + sink + " status GENERATED"), () -> report);
      int aggregates = 0;
      for (int index = report.indexOf("      aggregate "); index >= 0; ) {
        aggregates++;
        index = report.indexOf("      aggregate ", index + 1);
      }
      assertEquals(fused, aggregates, () -> where + "\n" + report);
      int unwritten = 0;
      for (int index = report.indexOf("fused, not written"); index >= 0; ) {
        unwritten++;
        index = report.indexOf("fused, not written", index + 1);
      }
      assertEquals(fused, unwritten, () -> where + "\n" + report);
    }
  }

  /** Scenario "Argument is not materialized", with a parameter, a CASE and a grouped key. */
  @Test
  void argumentsAreComputedInTheUpdateAndNeverWritten() {
    assertFusedAsInterpreted(
        "MATCH (t:T) RETURN t.g, sum(t.amount * $fx),"
            + " sum(CASE WHEN t.x > 0 THEN t.x ELSE 0 END)",
        FX,
        2);
  }

  @Test
  void everyAggregateFunctionAndValueWidthFusesAsTheInterpretedPath() {
    assertFusedAsInterpreted(
        "MATCH (t:T) RETURN t.g, avg(t.d * 2.0), min(t.i8 + 1), max(t.u32 + 1),"
            + " count(t.amount + 1), sum(t.f * 2.0), sum(t.big + 1), min(t.d - 1.0)",
        ParameterValues.empty(),
        7);
  }

  /** A simple aggregate reduces each argument over the whole selection, fused. */
  @Test
  void ungroupedAggregatesFuseTheirArguments() {
    assertFusedAsInterpreted(
        "MATCH (t:T) RETURN sum(t.amount * 2), min(t.d - 1.0), count(t.x * t.x),"
            + " avg(t.i8 * 2)",
        ParameterValues.empty(),
        4);
  }

  /** A materialized argument next to fused ones keeps reading its vector. */
  @Test
  void materializedAndFusedArgumentsShareOneUpdate() {
    assertFusedAsInterpreted(
        "MATCH (t:T) WHERE t.x <> 3 RETURN t.g, sum(t.amount), sum(t.amount + t.x),"
            + " max(t.x * 2)",
        ParameterValues.empty(),
        2);
  }

  /**
   * Scenario "Bytecode budget exceeded": one fused argument of 48 terms gives the update's reduce
   * method more code than the budget with one aggregate per method and the set-bit loop, which no
   * smaller node cap per run changes; the region falls back and returns the interpreted rows.
   */
  @Test
  void aFusedArgumentOverTheBudgetFallsBackWithBytecodeBudget() {
    StringBuilder sum = new StringBuilder("t.amount % 7");
    for (int term = 1; term < 48; term++) {
      sum.append(" + t.x % ").append(7 + term);
    }
    String query = "MATCH (t:T) RETURN sum(" + sum + ")";
    InMemoryQueries.Outcome interpreted =
        run(query, ParameterValues.empty(), CodegenOptions.Mode.INTERPRETED, 1);
    InMemoryQueries.Outcome eager =
        run(query, ParameterValues.empty(), CodegenOptions.Mode.EAGER, 1);
    assertEquals(sorted(interpreted.rows()), sorted(eager.rows()));
    String report = eager.codegenReport();
    assertTrue(report.contains("BYTECODE_BUDGET"), report);
  }

  /** Scenario "Shared column stays materialized": a key that is also an argument is written. */
  @Test
  void aColumnThatIsAlsoAKeyStaysWritten() {
    String query = "MATCH (t:T) WITH t.amount * 2 AS k RETURN k, sum(k), count(*)";
    for (int threads : new int[] {1, 4}) {
      InMemoryQueries.Outcome interpreted =
          run(query, ParameterValues.empty(), CodegenOptions.Mode.INTERPRETED, threads);
      InMemoryQueries.Outcome eager =
          run(query, ParameterValues.empty(), CodegenOptions.Mode.EAGER, threads);
      assertEquals(sorted(interpreted.rows()), sorted(eager.rows()));
      String report = eager.codegenReport();
      assertFalse(report.contains("fused"), report);
      assertTrue(report.contains("status GENERATED"), report);
    }
  }

  /**
   * Scenario "Argument error outranks an overflow": the INT128 sum overflows at row 1, the fused
   * division fails at row 50; the interpreted projection fails first, so the division error wins.
   */
  @Test
  void aFusedArgumentErrorOutranksAnOverflowOfTheSameBatch() {
    List<String> queries =
        List.of(
            "MATCH (e:E) RETURN sum(e.huge), sum(10 / e.z)",
            "MATCH (e:E) RETURN e.k, sum(e.huge), sum(10 / e.z)",
            // The first failing expression wins, at its lowest row, whatever the area order.
            "MATCH (e:E) RETURN e.k, sum(CAST(e.v AS INT8)), sum(10 / e.z)",
            "MATCH (e:E) RETURN e.k, sum(10 / e.z), sum(CAST(e.v AS INT8))",
            "MATCH (e:E) RETURN sum(e.huge), sum(CAST(e.v AS INT8))",
            // Without an argument error the overflow is reported.
            "MATCH (e:E) RETURN e.k, sum(e.huge), sum(e.z + 1)");
    for (String query : queries) {
      for (int threads : new int[] {1, 4}) {
        String where = query + " with " + threads + " workers";
        RuntimeException interpreted =
            assertThrows(
                RuntimeException.class,
                () -> run(query, ParameterValues.empty(), CodegenOptions.Mode.INTERPRETED, threads),
                where);
        RuntimeException eager =
            assertThrows(
                RuntimeException.class,
                () -> run(query, ParameterValues.empty(), CodegenOptions.Mode.EAGER, threads),
                where);
        assertEquals(describe(interpreted), describe(eager), where);
      }
    }
    // Both failing expressions are fused arguments of the generated unit.
    assertFusedAsInterpreted(
        "MATCH (e:E) WHERE e.z <> 0 AND e.v < 100 RETURN e.k, sum(CAST(e.v AS INT8)),"
            + " sum(10 / e.z)",
        ParameterValues.empty(),
        2);
  }

  /** The failure and its causes, the way a caller sees them. */
  private static String describe(Throwable failure) {
    StringBuilder out = new StringBuilder();
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      out.append(cause.getClass().getSimpleName()).append(": ").append(cause.getMessage());
      out.append('\n');
    }
    return out.toString();
  }

  /**
   * An unsupported node in a fused argument makes the region fall back, and the aggregate with it,
   * with the region's reason on both report lines.
   */
  @Test
  void anUnsupportedFusedNodeMakesTheWholeUnitInterpreted() {
    String query = "MATCH (t:T) RETURN t.g, sum(CASE WHEN t.x > 0 THEN t.big ELSE t.big END)";
    for (int threads : new int[] {1, 4}) {
      InMemoryQueries.Outcome interpreted =
          run(query, ParameterValues.empty(), CodegenOptions.Mode.INTERPRETED, threads);
      InMemoryQueries.Outcome eager =
          run(query, ParameterValues.empty(), CodegenOptions.Mode.EAGER, threads);
      assertEquals(sorted(interpreted.rows()), sorted(eager.rows()));
      String report = eager.codegenReport();
      assertTrue(report.contains("status UNSUPPORTED_NODE: "), report);
      assertTrue(
          Pattern.compile("AGGREGATE #\\d+ status UNSUPPORTED_NODE \\(fused with region #\\d+: ")
              .matcher(report)
              .find(),
          report);
      int sink = fusedSink(report);
      assertTrue(sink >= 0, report);
      assertEquals(0, eager.profile().get(QueryProfile.Metric.GENERATED_BATCHES, sink), report);
    }
  }

  /**
   * Adaptive mode: the sink updates fused exactly on the batches its region runs generated, so
   * every execution returns the interpreted rows while workers switch at morsel boundaries.
   */
  @Test
  void adaptiveWorkersSwitchTheRegionAndTheFusedUpdateTogether() throws Exception {
    String query = "MATCH (t:T) RETURN t.g, sum(t.amount * $fx), max(t.d * 0.5)";
    List<String> expected = sorted(run(query, FX, CodegenOptions.Mode.INTERPRETED, 1).rows());
    try (InMemoryQueries.Prepared statement =
        InMemoryQueries.prepare(
            STORAGE,
            STATISTICS,
            query,
            FX,
            "UTC",
            CodegenOptions.defaults()
                .withMode(CodegenOptions.Mode.ADAPTIVE)
                .withAdaptiveTimeBudget(java.time.Duration.ZERO))) {
      Matcher regionLine =
          Pattern.compile("fused arguments of REGION #(\\d+)").matcher(statement.codegenReport());
      assertTrue(regionLine.find(), statement::codegenReport);
      int region = Integer.parseInt(regionLine.group(1));
      // The region's generated batches leave the arguments unwritten: the rows are right only if
      // the sink updated those batches fused.
      long generated = 0;
      for (int run = 0; run < 40 && generated == 0; run++) {
        InMemoryQueries.Outcome outcome = statement.execute(ExecutionOptions.withThreads(2));
        assertEquals(expected, sorted(outcome.rows()), "run " + run);
        generated = outcome.profile().get(QueryProfile.Metric.GENERATED_BATCHES, region);
        if (generated == 0) {
          Thread.sleep(50);
        }
      }
      assertTrue(generated > 0, statement::codegenReport);
      for (int run = 0; run < 3; run++) {
        InMemoryQueries.Outcome outcome = statement.execute(ExecutionOptions.withThreads(2));
        assertEquals(expected, sorted(outcome.rows()), "after the switch, run " + run);
      }
    }
  }
}
