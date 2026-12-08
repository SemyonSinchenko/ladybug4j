package io.github.semyonsinchenko.ladybug4j.main;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.ParameterValues;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Change 136 tasks 3.2: grouping, {@code DISTINCT} and {@code COUNT(DISTINCT)} over every scalar
 * key type run with a generated key hash stage in eager mode and return the interpreted rows, with
 * 1 and 4 workers over more rows than one batch; the code generation report names the aggregate's
 * stage as generated and the profile counts its generated rows (hash-aggregate spec "Grouping and
 * distinct equivalence").
 */
@Timeout(900)
class OperatorStageQueriesTest {

  private static final int ROWS = 5000;

  private static final List<String> COLUMNS =
      List.of("b", "i8", "u16", "i32", "u64", "d", "f", "s", "big", "dt", "ts");
  private static final List<LogicalTypeId> TYPES =
      List.of(
          LogicalTypeId.BOOL,
          LogicalTypeId.INT8,
          LogicalTypeId.UINT16,
          LogicalTypeId.INT32,
          LogicalTypeId.UINT64,
          LogicalTypeId.DOUBLE,
          LogicalTypeId.FLOAT,
          LogicalTypeId.STRING,
          LogicalTypeId.INT128,
          LogicalTypeId.DATE,
          LogicalTypeId.TIMESTAMP);

  private static final InMemoryStorage STORAGE = storage();
  private static final PlannerStatistics STATISTICS = InMemoryStatistics.of(STORAGE);

  private static InMemoryStorage storage() {
    List<TestCatalog.Property> properties = new ArrayList<>();
    properties.add(property("id", LogicalTypeId.INT64));
    for (int c = 0; c < COLUMNS.size(); c++) {
      properties.add(property(COLUMNS.get(c), TYPES.get(c)));
    }
    TestCatalog schema =
        new TestCatalog().node("T", "id", properties.toArray(new TestCatalog.Property[0]));
    SplittableRandom random = new SplittableRandom(136);
    Object[] ids = new Object[ROWS];
    for (int row = 0; row < ROWS; row++) {
      ids[row] = (long) row;
    }
    InMemoryTables.Builder builder = InMemoryTables.builder(schema).column("T", "id", ids);
    double[] doubles = {1.5, -0.0, 0.0, Double.NaN, -Double.NaN, Double.POSITIVE_INFINITY, 7.25};
    String[] strings = {"", "a", "Jamaica", "привет", "a string longer than twelve bytes"};
    for (int c = 0; c < COLUMNS.size(); c++) {
      Object[] values = new Object[ROWS];
      for (int row = 0; row < ROWS; row++) {
        if (row % 13 == 12) {
          continue; // null
        }
        int pick = random.nextInt(40);
        values[row] =
            switch (TYPES.get(c)) {
              case BOOL -> pick % 2 == 0;
              case INT8 -> (long) (pick - 20);
              case UINT16 -> (long) (pick * 1500);
              case INT32 -> (long) (pick - 20) * 100_000;
              case UINT64 ->
                  pick == 0 ? new BigInteger("18446744073709551615") : (Object) (long) pick;
              case DOUBLE -> doubles[pick % doubles.length];
              case FLOAT -> (float) doubles[pick % doubles.length];
              case STRING -> strings[pick % strings.length] + (pick % 3);
              case INT128 -> BigInteger.ONE.shiftLeft(64).add(BigInteger.valueOf(pick % 7));
              case DATE -> java.time.LocalDate.ofEpochDay(pick * 30L - 400);
              case TIMESTAMP -> (long) pick * 86_400_000_000L;
              default -> throw new AssertionError(TYPES.get(c));
            };
      }
      builder.column("T", COLUMNS.get(c), values);
    }
    return InMemoryStorage.of(builder.build());
  }

  private static InMemoryQueries.Outcome run(String query, CodegenOptions.Mode mode, int threads) {
    return InMemoryQueries.executeRepeatedly(
            STORAGE,
            STATISTICS,
            query,
            ParameterValues.empty(),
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

  /** The hash aggregate sink: the aggregate whose report line the backend writes. */
  private static int aggregateId(InMemoryQueries.Outcome outcome) {
    for (int id = 0; id < outcome.plan().operatorCount(); id++) {
      PhysicalOperator operator = outcome.plan().operator(id);
      if (operator != null
          && operator.type() == PhysicalOperatorType.AGGREGATE
          && operator.isSink()
          && (outcome.codegenReport().contains("AGGREGATE #" + id + " ")
              || outcome.codegenReport().contains("DISTINCT #" + id + " "))) {
        return id;
      }
    }
    throw new AssertionError(
        "no aggregate sink in\n" + outcome.plan().explain() + "\n" + outcome.codegenReport());
  }

  /** Whether the report lists the sink's stage, aggregate or distinct, as generated. */
  private static boolean generated(String report, int sink) {
    return report.contains("AGGREGATE #" + sink + " status GENERATED")
        || report.contains("DISTINCT #" + sink + " status GENERATED");
  }

  /**
   * Adaptive mode (query-specific-simd "Operator stages follow the compilation modes"): with a zero
   * budget the sink's first flush requests its stage, a later execution adopts it, and every
   * execution returns the interpreted rows; with the default budget a short query never compiles.
   */
  @Test
  void adaptiveSinksSwitchOnlyOnceTheirMeasuredTimeReachesTheBudget() throws Exception {
    String query = "MATCH (n:T) RETURN n.s, n.i32, count(*), count(DISTINCT n.u16)";
    List<String> expected = sorted(run(query, CodegenOptions.Mode.INTERPRETED, 1).rows());
    try (InMemoryQueries.Prepared statement =
        InMemoryQueries.prepare(
            STORAGE,
            STATISTICS,
            query,
            ParameterValues.empty(),
            "UTC",
            CodegenOptions.defaults()
                .withMode(CodegenOptions.Mode.ADAPTIVE)
                .withAdaptiveTimeBudget(java.time.Duration.ZERO))) {
      long generated = 0;
      int sink = -1;
      for (int run = 0; run < 40 && generated == 0; run++) {
        InMemoryQueries.Outcome outcome = statement.execute(ExecutionOptions.withThreads(2));
        assertEquals(expected, sorted(outcome.rows()), "run " + run);
        sink = aggregateId(outcome);
        generated = outcome.profile().get(QueryProfile.Metric.GENERATED_BATCHES, sink);
        if (generated == 0) {
          Thread.sleep(50);
        }
      }
      assertTrue(generated > 0, () -> "never switched:\n" + statement.codegenReport());
    }
    try (InMemoryQueries.Prepared statement =
        InMemoryQueries.prepare(
            STORAGE,
            STATISTICS,
            "MATCH (n:T) WHERE n.id < 10 RETURN n.b, count(*)",
            ParameterValues.empty(),
            "UTC",
            CodegenOptions.defaults().withMode(CodegenOptions.Mode.ADAPTIVE))) {
      InMemoryQueries.Outcome outcome = statement.execute(ExecutionOptions.withThreads(1));
      int sink = aggregateId(outcome);
      assertEquals(0, outcome.profile().get(QueryProfile.Metric.GENERATED_BATCHES, sink));
      assertTrue(
          outcome.codegenReport().contains("AGGREGATE #" + sink + " status NOT_COMPILED"),
          outcome::codegenReport);
    }
  }

  @Test
  void ungroupedDistinctAggregatesAndTheDistinctCapRunGenerated() {
    for (String column : COLUMNS) {
      for (int threads : new int[] {1, 4}) {
        String where = column + " with " + threads + " workers";
        String query = "MATCH (n:T) RETURN count(DISTINCT n." + column + "), count(*)";
        InMemoryQueries.Outcome interpreted = run(query, CodegenOptions.Mode.INTERPRETED, threads);
        InMemoryQueries.Outcome eager = run(query, CodegenOptions.Mode.EAGER, threads);
        assertEquals(interpreted.rows(), eager.rows(), where);
        int sink = aggregateId(eager);
        assertTrue(
            generated(eager.codegenReport(), sink), () -> where + "\n" + eager.codegenReport());

        String capped = "MATCH (n:T) RETURN DISTINCT n." + column + " LIMIT 5";
        List<String> all =
            sorted(
                run("MATCH (n:T) RETURN DISTINCT n." + column, CodegenOptions.Mode.INTERPRETED, 1)
                    .rows());
        List<String> rows = sorted(run(capped, CodegenOptions.Mode.EAGER, threads).rows());
        int expected = Math.min(5, all.size());
        assertEquals(expected, rows.size(), where);
        assertEquals(expected, new java.util.HashSet<>(rows).size(), where);
        assertTrue(all.containsAll(rows), where);
      }
    }
  }

  @Test
  void everyScalarKeyTypeGroupsAsTheInterpretedPath() {
    List<String> queries = new ArrayList<>();
    for (String column : COLUMNS) {
      queries.add("MATCH (n:T) RETURN n." + column + ", count(*)");
      queries.add("MATCH (n:T) RETURN DISTINCT n." + column);
      queries.add("MATCH (n:T) RETURN n.i32 % 7, count(DISTINCT n." + column + ")");
      queries.add("MATCH (n:T) RETURN n." + column + ", n.s, sum(n.id), min(n.i32)");
    }
    for (String query : queries) {
      for (int threads : new int[] {1, 4}) {
        InMemoryQueries.Outcome interpreted = run(query, CodegenOptions.Mode.INTERPRETED, threads);
        InMemoryQueries.Outcome eager = run(query, CodegenOptions.Mode.EAGER, threads);
        String where = query + " with " + threads + " workers";
        assertEquals(sorted(interpreted.rows()), sorted(eager.rows()), where);
        int sink = aggregateId(eager);
        assertTrue(
            generated(eager.codegenReport(), sink), () -> where + "\n" + eager.codegenReport());
        QueryProfile profile = eager.profile();
        assertEquals(
            profile.get(QueryProfile.Metric.AGGREGATE_INPUT_ROWS, sink),
            profile.get(QueryProfile.Metric.GENERATED_ROWS, sink),
            where);
        assertEquals(
            interpreted.profile().get(QueryProfile.Metric.AGGREGATE_ENTRIES, sink) > 0,
            profile.get(QueryProfile.Metric.AGGREGATE_ENTRIES, sink) > 0,
            where);
      }
    }
  }
}
