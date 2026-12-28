package io.github.semyonsinchenko.ladybug4j.main.graph;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.binder.bound.ParameterValues;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerRules;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The {@code graph/time-respecting-expansion} requirements: every recognized time-respecting form
 * returns the rows of enumerate-then-filter in every code generation mode, with one worker (in
 * order where the query orders) and four (as a multiset). The oracle is the same query with the
 * always-true conjunct {@code size(nodes(p)) >= 0}, which reads the path value and so keeps path
 * tracking and the post-filter.
 *
 * <p>Data: seeded random graphs of {@code N(id)} and {@code T(ts TIMESTAMP, w INT64, d DATE)} with
 * self-loops, cycles, parallel edges, equal timestamps from a small set of hours, and nulls in
 * every property, at bounds 1..k.
 */
@Timeout(600)
class TimeRespectingPathsTest {

  private static final int NODES = 36;
  private static final long HOUR = 3_600_000_000L;
  private static final long EPOCH_2024 = 1_704_067_200_000_000L;
  private static final String ORACLE = " AND size(nodes(p)) >= 0";

  private static final String TS_UP =
      "all(i IN range(1, length(p) - 1) WHERE properties(rels(p), 'ts')[i + 1] >"
          + " properties(rels(p), 'ts')[i])";

  private static final List<String> CONDITIONS =
      List.of(
          TS_UP,
          "all(i IN range(1, length(p) - 1) WHERE properties(rels(p), 'ts')[i] <="
              + " properties(rels(p), 'ts')[i + 1])",
          "all(i IN range(1, length(p) - 1) WHERE properties(rels(p), 'ts')[i + 1] <"
              + " properties(rels(p), 'ts')[i])",
          "all(i IN range(1, length(p) - 1) WHERE properties(rels(p), 'ts')[i + 1] >"
              + " properties(rels(p), 'ts')[i] AND properties(rels(p), 'ts')[i + 1] -"
              + " properties(rels(p), 'ts')[i] <= INTERVAL('3 hours'))",
          "all(i IN range(1, length(p) - 1) WHERE INTERVAL('2 hours') > properties(rels(p),"
              + " 'ts')[1 + i] - properties(rels(p), 'ts')[i])",
          TS_UP
              + " AND properties(rels(p), 'ts')[length(p)] - properties(rels(p), 'ts')[1] <"
              + " INTERVAL('5 hours')",
          "properties(rels(p), 'ts')[length(p)] - properties(rels(p), 'ts')[1] <="
              + " INTERVAL('4 hours')",
          TS_UP
              + " AND INTERVAL('2 hours') <= properties(rels(p), 'ts')[length(p)] -"
              + " properties(rels(p), 'ts')[1]",
          "all(i IN range(1, length(p) - 1) WHERE properties(rels(p), 'w')[i + 1] >="
              + " properties(rels(p), 'w')[i])",
          // The index form from 2, INT32 and DATE orders, DATE gaps and windows.
          "all(i IN range(2, length(p)) WHERE properties(rels(p), 'ts')[i] >"
              + " properties(rels(p), 'ts')[i - 1])",
          "all(i IN range(1, length(p) - 1) WHERE properties(rels(p), 'n')[i + 1] >"
              + " properties(rels(p), 'n')[i])",
          "all(i IN range(1, length(p) - 1) WHERE properties(rels(p), 'd')[i + 1] >="
              + " properties(rels(p), 'd')[i] AND properties(rels(p), 'd')[i + 1] -"
              + " properties(rels(p), 'd')[i] <= 1)",
          "properties(rels(p), 'd')[length(p)] - properties(rels(p), 'd')[1] < 2");

  private static final List<String> PATTERNS =
      List.of(
          "MATCH p = (a:N)-[:T*1..1]->(b:N)",
          "MATCH p = (a:N)-[:T*1..3]->(b:N)",
          "MATCH p = (a:N)-[:T*2..4 (r, _ | WHERE r.w > 1)]->(b:N)",
          "MATCH p = (a:N)<-[:T*3..3]-(b:N)");

  private static final List<String> RETURNS =
      List.of(
          " RETURN count(*)",
          " RETURN count(DISTINCT a)",
          " RETURN a.id, b.id, length(p)",
          " AND a.id < 12 RETURN DISTINCT a.id AS s, b.id AS t ORDER BY s, t");

  private static final List<CodegenOptions> MODES =
      List.of(
          CodegenOptions.defaults().withMode(CodegenOptions.Mode.INTERPRETED),
          CodegenOptions.defaults().withMode(CodegenOptions.Mode.EAGER));

  private static InMemoryTables graph(long seed) {
    Random random = new Random(seed);
    TestCatalog schema =
        new TestCatalog()
            .node("N", "id", property("id", LogicalTypeId.INT64))
            .rel(
                "T",
                "N",
                "N",
                TestCatalog.StoredDirections.BOTH,
                TestCatalog.Multiplicity.MANY,
                TestCatalog.Multiplicity.MANY,
                property("ts", LogicalTypeId.TIMESTAMP),
                property("w", LogicalTypeId.INT64),
                property("d", LogicalTypeId.DATE),
                property("n", LogicalTypeId.INT32),
                property("s", LogicalTypeId.STRING));
    Object[] ids = new Object[NODES];
    for (int i = 0; i < NODES; i++) {
      ids[i] = (long) i;
    }
    InMemoryTables.Builder builder = InMemoryTables.builder(schema).column("N", "id", ids);
    for (int src = 0; src < NODES; src++) {
      int degree = random.nextInt(4);
      for (int k = 0; k < degree; k++) {
        int target = random.nextInt(6) == 0 ? src : (src + 1 + random.nextInt(4)) % NODES;
        int copies = random.nextInt(5) == 0 ? 2 : 1;
        Object ts = random.nextInt(7) == 0 ? null : EPOCH_2024 + random.nextInt(12) * HOUR;
        Object w = random.nextInt(9) == 0 ? null : (long) random.nextInt(5);
        Object d = random.nextInt(9) == 0 ? null : java.time.LocalDate.of(2024, 1, 1);
        // Derived without further draws, so the other seeded values stay unchanged.
        Object day =
            ts == null
                ? null
                : java.time.LocalDate.of(2024, 1, 1).plusDays(((Long) ts - EPOCH_2024) / HOUR / 2);
        Object n = w == null ? null : (int) (long) (Long) w;
        for (int c = 0; c < copies; c++) {
          builder.edge("T", src, target, ts, w, day == null ? d : day, n, "s" + src);
        }
      }
    }
    return builder.build();
  }

  private static List<String> rendered(List<List<Object>> rows, boolean sorted) {
    List<String> out = new ArrayList<>();
    for (List<Object> row : rows) {
      out.add(row.toString());
    }
    if (sorted) {
      out.sort(null);
    }
    return out;
  }

  private static String extendLine(String explain) {
    for (String line : explain.split("\n")) {
      if (line.contains(" RECURSIVE_EXTEND rel=")) {
        return line;
      }
    }
    throw new AssertionError("no recursive extend in\n" + explain);
  }

  @Test
  void everyRecognizedFormReturnsTheRowsOfEnumerateThenFilter() {
    int compared = 0;
    int nonEmpty = 0;
    for (long seed : new long[] {1501, 1502, 1503}) {
      try (InMemoryTables tables = graph(seed)) {
        InMemoryStorage storage = InMemoryStorage.of(tables);
        PlannerStatistics statistics = InMemoryStatistics.of(storage);
        for (String pattern : PATTERNS) {
          for (String condition : CONDITIONS) {
            for (String returned : RETURNS) {
              String query = pattern + " WHERE " + condition + returned;
              String oracle = pattern + " WHERE " + condition + ORACLE + returned;
              String line =
                  extendLine(
                      InMemoryQueries.map(storage, statistics, query, ParameterValues.empty())
                          .explain());
              assertTrue(line.contains("timeRespecting=[") && !line.contains("declined"), line);
              String oracleLine =
                  extendLine(
                      InMemoryQueries.map(storage, statistics, oracle, ParameterValues.empty())
                          .explain());
              assertTrue(
                  oracleLine.contains("declined: the path value is read elsewhere"), oracleLine);
              boolean ordered = returned.contains("ORDER BY");
              List<List<Object>> expected;
              try {
                expected =
                    InMemoryQueries.execute(
                            storage,
                            statistics,
                            oracle,
                            ExecutionOptions.withThreads(1),
                            MODES.getFirst())
                        .rows();
              } catch (RuntimeException failure) {
                throw new AssertionError(oracle, failure);
              }
              for (CodegenOptions mode : MODES) {
                for (int threads : new int[] {1, 4}) {
                  InMemoryQueries.Outcome outcome =
                      InMemoryQueries.execute(
                          storage, statistics, query, ExecutionOptions.withThreads(threads), mode);
                  assertEquals(
                      rendered(expected, !ordered),
                      rendered(outcome.rows(), !ordered),
                      mode.mode() + " threads=" + threads + ": " + query);
                }
              }
              compared++;
              if (!expected.isEmpty() && !"[[0]]".equals(expected.toString())) {
                nonEmpty++;
              }
            }
          }
        }
      }
    }
    assertEquals(3 * PATTERNS.size() * CONDITIONS.size() * RETURNS.size(), compared);
    assertTrue(nonEmpty > compared / 2, nonEmpty + " of " + compared + " results non-empty");
  }

  @Test
  void theSearchMergesWalksAndRejectsSteps() {
    try (InMemoryTables tables = graph(1501)) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      PlannerStatistics statistics = InMemoryStatistics.of(storage);
      InMemoryQueries.Outcome outcome =
          InMemoryQueries.execute(
              storage,
              statistics,
              "MATCH p = (a:N)-[:T*1..4]->(b:N) WHERE "
                  + TS_UP
                  + " AND properties(rels(p), 'ts')[length(p)] - properties(rels(p), 'ts')[1] <"
                  + " INTERVAL('6 hours') RETURN count(*)",
              ExecutionOptions.withThreads(1),
              MODES.getFirst());
      QueryProfile profile = outcome.profile();
      int extend = 0;
      assertTrue(profile.get(QueryProfile.Metric.RECURSIVE_SOURCE_RUNS, extend) == NODES);
      assertTrue(profile.get(QueryProfile.Metric.TIME_RESPECTING_REJECTED_STEPS, extend) > 0);
      assertTrue(profile.get(QueryProfile.Metric.TIME_RESPECTING_MERGED_ENTRIES, extend) > 0);
      assertTrue(profile.get(QueryProfile.Metric.FRONTIER_ENTRIES, extend) > 0);
    }
  }

  @Test
  void formsThatMustNotBeRewrittenKeepThePostFilter() {
    try (InMemoryTables tables = graph(1502)) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      PlannerStatistics statistics = InMemoryStatistics.of(storage);
      String window =
          " AND properties(rels(p), 'ts')[length(p)] - properties(rels(p), 'ts')[1] <"
              + " INTERVAL('5 hours')";
      List<String[]> declined =
          List.of(
              new String[] {
                "MATCH p = (a:N)-[:T* TRAIL 1..3]->(b:N) WHERE " + TS_UP.replace("] >", "] >="),
                "TRAIL"
              },
              new String[] {
                "MATCH p = (a:N)-[:T* TRAIL 1..3]->(b:N) WHERE " + window.substring(5), "TRAIL"
              },
              new String[] {"MATCH p = (a:N)-[:T* ACYCLIC 1..3]->(b:N) WHERE " + TS_UP, "ACYCLIC"},
              new String[] {"MATCH p = (a:N)-[:T*0..3]->(b:N) WHERE " + TS_UP, "lower bound 0"},
              new String[] {
                "MATCH p = (a:N)-[:T*1..3 (r, n | WHERE n.id > 2)]->(b:N) WHERE " + TS_UP,
                "a node predicate"
              },
              new String[] {
                "MATCH p = (a:N)-[:T*1..3]->(b:N) WHERE " + TS_UP.replace("'ts'", "'s'"),
                "property type STRING"
              },
              new String[] {
                "MATCH p = (a:N)-[:T*1..3]->(b:N) WHERE properties(rels(p), 'w')[length(p)] -"
                    + " properties(rels(p), 'w')[1] < 3",
                "a INT64 difference may overflow"
              },
              new String[] {
                "MATCH p = (a:N)-[:T*1..3]->(b:N) WHERE " + TS_UP + window + " RETURN p",
                "the path value is read elsewhere"
              });
      for (String[] form : declined) {
        String query = form[0].contains("RETURN") ? form[0] : form[0] + " RETURN count(*)";
        String explain =
            InMemoryQueries.map(storage, statistics, query, ParameterValues.empty()).explain();
        String line = extendLine(explain);
        assertTrue(line.contains("trackPath"), query + "\n" + line);
        if (form[1] == null) {
          assertFalse(line.contains("timeRespecting"), line);
        } else {
          assertTrue(line.contains("declined: " + form[1]), line);
        }
        assertTrue(explain.contains(" FILTER predicate="), explain);
      }
    }
  }

  @Test
  void aLimitStopsTheSearchAtTheLimit() {
    try (InMemoryTables tables = graph(1503)) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      PlannerStatistics statistics = InMemoryStatistics.of(storage);
      String query = "MATCH p = (a:N)-[:T*1..3]->(b:N) WHERE " + TS_UP + " RETURN a.id, b.id";
      int all =
          InMemoryQueries.execute(
                  storage, statistics, query, ExecutionOptions.withThreads(1), MODES.getFirst())
              .rows()
              .size();
      assertTrue(all > 5, "rows " + all);
      InMemoryQueries.Outcome limited =
          InMemoryQueries.execute(
              storage,
              statistics,
              query + " LIMIT 5",
              ExecutionOptions.withThreads(1),
              MODES.getFirst());
      assertEquals(5, limited.rows().size());
    }
  }

  // Wider forms.

  @Test
  void theIndexFormFromTwoIsTheSameCondition() {
    try (InMemoryTables tables = graph(1501)) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      PlannerStatistics statistics = InMemoryStatistics.of(storage);
      String fromTwo =
          "all(i IN range(2, length(p)) WHERE properties(rels(p), 'ts')[i] >"
              + " properties(rels(p), 'ts')[i - 1])";
      for (String condition : new String[] {TS_UP, fromTwo}) {
        String line =
            extendLine(
                InMemoryQueries.map(
                        storage,
                        statistics,
                        "MATCH p = (a:N)-[:T*1..3]->(b:N) WHERE " + condition + " RETURN count(*)",
                        ParameterValues.empty())
                    .explain());
        assertTrue(line.contains("timeRespecting=[ts: next > prev]"), line);
        assertFalse(line.contains("trackPath"), line);
      }
    }
  }

  @Test
  void integerAndDateFormsAreRewritten() {
    try (InMemoryTables tables = graph(1501)) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      PlannerStatistics statistics = InMemoryStatistics.of(storage);
      String[][] cases = {
        {
          "all(i IN range(1, length(p) - 1) WHERE properties(rels(p), 'n')[i + 1] >"
              + " properties(rels(p), 'n')[i])",
          "n: next > prev"
        },
        {
          "all(i IN range(1, length(p) - 1) WHERE properties(rels(p), 'd')[i + 1] >"
              + " properties(rels(p), 'd')[i])",
          "d: next > prev"
        },
        {
          "all(i IN range(1, length(p) - 1) WHERE properties(rels(p), 'd')[i + 1] -"
              + " properties(rels(p), 'd')[i] <= 1)",
          "d: gap <= 1"
        },
        {"properties(rels(p), 'd')[length(p)] - properties(rels(p), 'd')[1] < 2", "d: window < 2"},
      };
      for (String[] form : cases) {
        String line =
            extendLine(
                InMemoryQueries.map(
                        storage,
                        statistics,
                        "MATCH p = (a:N)-[:T*1..3]->(b:N) WHERE " + form[0] + " RETURN count(*)",
                        ParameterValues.empty())
                    .explain());
        assertTrue(line.contains("timeRespecting=[" + form[1] + "]"), line);
        assertFalse(line.contains("trackPath"), line);
      }
      String int32Window =
          "MATCH p = (a:N)-[:T*1..3]->(b:N) WHERE properties(rels(p), 'n')[length(p)] -"
              + " properties(rels(p), 'n')[1] < 3 RETURN count(*)";
      String line =
          extendLine(
              InMemoryQueries.map(storage, statistics, int32Window, ParameterValues.empty())
                  .explain());
      // The binder casts the INT32 difference for the INT64 literal: no form, a plain filter.
      assertTrue(line.contains("trackPath") && !line.contains("timeRespecting"), line);
    }
  }

  @Test
  void parameterBoundsAreReadPerExecution() {
    String window =
        "MATCH p = (a:N)-[:T*1..3]->(b:N) WHERE "
            + TS_UP
            + " AND properties(rels(p), 'ts')[length(p)] - properties(rels(p), 'ts')[1] < BOUND"
            + " RETURN a.id, b.id, length(p)";
    String gap =
        "MATCH p = (a:N)-[:T*1..3]->(b:N) WHERE all(i IN range(1, length(p) - 1) WHERE"
            + " properties(rels(p), 'd')[i + 1] - properties(rels(p), 'd')[i] <= BOUND)"
            + " RETURN a.id, b.id, length(p)";
    Object[][] cases = {
      {window, "INTERVAL('24 hours')", new BoundValue.IntervalValue(0, 0, 24 * HOUR)},
      {window, "INTERVAL('1 hours')", new BoundValue.IntervalValue(0, 0, HOUR)},
      {window, "INTERVAL('1 days')", new BoundValue.IntervalValue(0, 1, 0)},
      {gap, "1", new BoundValue.IntegerValue(LogicalTypeId.INT64, 1)},
      {gap, "0", new BoundValue.IntegerValue(LogicalTypeId.INT64, 0)},
    };
    for (long seed : new long[] {1501, 1502}) {
      try (InMemoryTables tables = graph(seed)) {
        InMemoryStorage storage = InMemoryStorage.of(tables);
        PlannerStatistics statistics = InMemoryStatistics.of(storage);
        for (Object[] form : cases) {
          String literal = ((String) form[0]).replace("BOUND", (String) form[1]);
          String prepared = ((String) form[0]).replace("BOUND", "$bound");
          ParameterValues values =
              ParameterValues.of(java.util.Map.of("bound", (BoundValue) form[2]));
          String line =
              extendLine(InMemoryQueries.map(storage, statistics, prepared, values).explain());
          assertTrue(line.contains("$bound]") && !line.contains("trackPath"), line);
          List<String> expected =
              rendered(
                  InMemoryQueries.execute(
                          storage,
                          statistics,
                          literal,
                          ExecutionOptions.withThreads(1),
                          MODES.getFirst())
                      .rows(),
                  true);
          for (InMemoryQueries.Outcome outcome :
              InMemoryQueries.executeRepeatedly(
                  storage,
                  statistics,
                  prepared,
                  values,
                  ExecutionOptions.withThreads(1),
                  MODES.getFirst(),
                  2)) {
            assertEquals(expected, rendered(outcome.rows(), true), prepared + " " + form[1]);
          }
        }
        ParameterValues nothing =
            ParameterValues.of(java.util.Map.of("bound", new BoundValue.NullValue()));
        String prepared = window.replace("BOUND", "$bound");
        assertEquals(
            List.of(),
            InMemoryQueries.executeRepeatedly(
                    storage,
                    statistics,
                    prepared,
                    nothing,
                    ExecutionOptions.withThreads(1),
                    MODES.getFirst(),
                    1)
                .getFirst()
                .rows(),
            "a null bound");
      }
    }
  }

  /** Execution settings with the optimizer sequence that marks or leaves ordered steps. */
  private record Mechanism(
      ExecutionOptions.TimeRespectingSettings settings, PassSequence sequence) {
    @Override
    public String toString() {
      return settings + (sequence == ORDERED ? " + ordered steps" : "");
    }
  }

  @Test
  void everyMechanismReturnsTheRowsOfEnumerateThenFilter() {
    ExecutionOptions.TimeRespectingSettings all = ExecutionOptions.TimeRespectingSettings.DEFAULTS;
    PassSequence plain = PassSequence.nativeOrder();
    List<Mechanism> settings =
        List.of(
            new Mechanism(ExecutionOptions.TimeRespectingSettings.SINGLE_SOURCE_PER_WALK, plain),
            new Mechanism(all, plain),
            new Mechanism(all, ORDERED),
            new Mechanism(all.withSourceBatch(3).withDominance(false), plain),
            new Mechanism(all.withSourceBatch(1).withDominance(false), ORDERED),
            new Mechanism(all.withResultForms(false).withSourceBatch(5), plain));
    int compared = 0;
    try (InMemoryTables tables = graph(1502)) {
      final int[] count = {0};
      withStores(
          tables,
          1L << 30,
          (enabled, disabled, statistics) -> {
            for (String pattern : PATTERNS) {
              for (String condition : CONDITIONS) {
                for (String returned : RETURNS) {
                  String query = pattern + " WHERE " + condition + returned;
                  String oracle = pattern + " WHERE " + condition + ORACLE + returned;
                  boolean ordered = returned.contains("ORDER BY");
                  List<String> expected =
                      rendered(
                          InMemoryQueries.execute(
                                  disabled,
                                  statistics,
                                  oracle,
                                  ExecutionOptions.withThreads(1),
                                  MODES.getFirst())
                              .rows(),
                          !ordered);
                  for (InMemoryStorage storage : new InMemoryStorage[] {enabled, disabled}) {
                    for (Mechanism setting : settings) {
                      List<String> rows =
                          rendered(
                              InMemoryQueries.execute(
                                      storage,
                                      statistics,
                                      query,
                                      ExecutionOptions.withThreads(1)
                                          .withTimeRespecting(setting.settings()),
                                      MODES.getFirst(),
                                      setting.sequence())
                                  .rows(),
                              !ordered);
                      assertEquals(expected, rows, setting + ": " + query);
                    }
                  }
                  count[0]++;
                }
              }
            }
          });
      compared = count[0];
    }
    assertEquals(PATTERNS.size() * CONDITIONS.size() * RETURNS.size(), compared);
  }

  /**
   * There is no generated step kernel: the time-respecting step runs the build-time kernels in
   * every mode, with equal results.
   */
  @Test
  void theStepRunsBuildTimeKernelsInEveryMode() {
    try (InMemoryTables tables = graph(1502)) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      PlannerStatistics statistics = InMemoryStatistics.of(storage);
      String query = PATTERNS.get(2) + " WHERE " + TS_UP + " RETURN count(*)";
      List<List<Object>> first = null;
      for (CodegenOptions.Mode mode :
          new CodegenOptions.Mode[] {
            CodegenOptions.Mode.INTERPRETED, CodegenOptions.Mode.EAGER, CodegenOptions.Mode.ADAPTIVE
          }) {
        InMemoryQueries.Outcome outcome =
            InMemoryQueries.execute(
                storage,
                statistics,
                query,
                ExecutionOptions.withThreads(1),
                CodegenOptions.defaults().withMode(mode));
        assertTrue(
            outcome.codegenReport().contains("EDGE STEP build-time kernels"),
            mode + " report:\n" + outcome.codegenReport());
        if (first == null) {
          first = outcome.rows();
        }
        assertEquals(first, outcome.rows(), mode.name());
      }
    }
  }

  // Source batches.

  private static ExecutionOptions batched(int sources) {
    return ExecutionOptions.withThreads(1)
        .withTimeRespecting(
            ExecutionOptions.TimeRespectingSettings.DEFAULTS.withSourceBatch(sources));
  }

  @Test
  void batchSizesKeepTheRowsAndTheirOrder() {
    for (long seed : new long[] {1501, 1502}) {
      try (InMemoryTables tables = graph(seed)) {
        InMemoryStorage storage = InMemoryStorage.of(tables);
        PlannerStatistics statistics = InMemoryStatistics.of(storage);
        for (String pattern : PATTERNS) {
          for (String condition : CONDITIONS) {
            String query = pattern + " WHERE " + condition + " RETURN a.id, b.id, length(p)";
            List<String> expected = null;
            for (int sources : new int[] {1, 3, 0}) {
              InMemoryQueries.Outcome outcome =
                  InMemoryQueries.execute(
                      storage, statistics, query, batched(sources), MODES.getFirst());
              List<String> rows = rendered(outcome.rows(), false);
              if (expected == null) {
                expected = rows;
              }
              assertEquals(expected, rows, "batch " + sources + ": " + query);
              int extend = extendId(outcome);
              long batches =
                  outcome.profile().get(QueryProfile.Metric.TIME_RESPECTING_SOURCE_BATCHES, extend);
              long runs = outcome.profile().get(QueryProfile.Metric.RECURSIVE_SOURCE_RUNS, extend);
              assertEquals(NODES, runs, query);
              if (sources == 1) {
                assertEquals(NODES, batches, query);
              } else if (sources == 3) {
                assertEquals((NODES + 2) / 3, batches, query);
              }
            }
          }
        }
      }
    }
  }

  @Test
  void batchedSourcesHonourTheInputMask() {
    try (InMemoryTables tables = graph(1503)) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      PlannerStatistics statistics = InMemoryStatistics.of(storage);
      String query =
          "MATCH p = (a:N)-[:T*1..3]->(b:N) WHERE a.id < 12 AND "
              + TS_UP
              + " RETURN DISTINCT a.id AS s, b.id AS t ORDER BY s, t";
      InMemoryQueries.Outcome outcome =
          InMemoryQueries.execute(storage, statistics, query, batched(5), MODES.getFirst());
      int extend = extendId(outcome);
      assertEquals(12, outcome.profile().get(QueryProfile.Metric.RECURSIVE_SOURCE_RUNS, extend));
      assertTrue(
          outcome.profile().get(QueryProfile.Metric.TIME_RESPECTING_SOURCE_BATCHES, extend) <= 3,
          "batches of five over twelve masked sources");
    }
  }

  @Test
  void aLimitStartsNoBatchAfterTheLimit() {
    try (InMemoryTables tables = graph(1503)) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      PlannerStatistics statistics = InMemoryStatistics.of(storage);
      String query =
          "MATCH p = (a:N)-[:T*1..3]->(b:N) WHERE " + TS_UP + " RETURN a.id, b.id LIMIT 5";
      InMemoryQueries.Outcome limited =
          InMemoryQueries.execute(storage, statistics, query, batched(0), MODES.getFirst());
      assertEquals(5, limited.rows().size());
      int extend = extendId(limited);
      assertTrue(
          limited.profile().get(QueryProfile.Metric.RECURSIVE_SOURCE_RUNS, extend) < NODES,
          "source runs");
      assertTrue(limited.profile().get(QueryProfile.Metric.EARLY_COMPLETIONS, extend) > 0);
    }
  }

  @Test
  void aDeadlineStopsTheSearchBetweenBatches() {
    int nodes = 200_000;
    TestCatalog schema =
        new TestCatalog()
            .node("N", "id", property("id", LogicalTypeId.INT64))
            .rel(
                "T",
                "N",
                "N",
                TestCatalog.StoredDirections.FWD,
                TestCatalog.Multiplicity.MANY,
                TestCatalog.Multiplicity.MANY,
                property("ts", LogicalTypeId.TIMESTAMP));
    Object[] ids = new Object[nodes];
    for (int i = 0; i < nodes; i++) {
      ids[i] = (long) i;
    }
    InMemoryTables.Builder builder = InMemoryTables.builder(schema).column("N", "id", ids);
    for (int i = 0; i < nodes; i++) {
      builder.edge("T", i, (i + 1) % nodes, EPOCH_2024 + (i % 24) * HOUR);
    }
    try (InMemoryTables tables = builder.build()) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      PlannerStatistics statistics = InMemoryStatistics.of(storage);
      ExecutionOptions deadline =
          new ExecutionOptions(1, java.time.Duration.ofMillis(50), java.time.Duration.ofSeconds(30))
              .withTimeRespecting(
                  ExecutionOptions.TimeRespectingSettings.DEFAULTS.withSourceBatch(1));
      RuntimeException failure =
          org.junit.jupiter.api.Assertions.assertThrows(
              RuntimeException.class,
              () ->
                  InMemoryQueries.execute(
                      storage,
                      statistics,
                      "MATCH p = (a:N)-[:T*1..4]->(b:N) WHERE " + TS_UP + " RETURN count(*)",
                      deadline,
                      MODES.getFirst()));
      assertTrue(
          String.valueOf(failure.getMessage()).contains("LBJ-processor-execution-timeout")
              || String.valueOf(failure.getCause()).contains("LBJ-processor-execution-timeout"),
          String.valueOf(failure));
    }
  }

  // Result forms.

  @Test
  void theResultFormFollowsTheConsumers() {
    String match = "MATCH p = (a:N)-[:T*1..3 (r, _ | WHERE r.w > 0)]->(b:N) WHERE " + TS_UP;
    String[][] cases = {
      {" RETURN count(DISTINCT a)", "distinct-sources"},
      {" RETURN count(*)", null},
      {" AND a.id < 12 RETURN DISTINCT a.id AS s, b.id AS t ORDER BY s, t", "distinct-endpoints"},
      {" AND b.id > 5 RETURN DISTINCT a.id AS s, b.id AS t ORDER BY s, t", "distinct-endpoints"},
      {" RETURN count(DISTINCT b)", "distinct-endpoints"},
      {" RETURN min(b.id), max(a.id)", "distinct-endpoints"},
      {" RETURN DISTINCT a.id AS s, length(p) AS l ORDER BY s, l", "distinct-endpoints"},
      {" RETURN sum(b.id)", null},
      {" WITH a, b LIMIT 100000 RETURN DISTINCT a.id AS s ORDER BY s", null},
      {" WITH a, b SKIP 0 RETURN DISTINCT a.id AS s ORDER BY s", null},
      {" WITH a, b ORDER BY a.id, b.id LIMIT 100000 RETURN DISTINCT a.id AS s ORDER BY s", null},
    };
    for (long seed : new long[] {1501, 1502}) {
      try (InMemoryTables tables = graph(seed)) {
        InMemoryStorage storage = InMemoryStorage.of(tables);
        PlannerStatistics statistics = InMemoryStatistics.of(storage);
        for (String[] form : cases) {
          String query = match + form[0];
          String line =
              extendLine(
                  InMemoryQueries.map(storage, statistics, query, ParameterValues.empty())
                      .explain());
          if (form[1] == null) {
            assertFalse(line.contains("form="), query + "\n" + line);
          } else {
            assertTrue(line.contains("form=" + form[1]), query + "\n" + line);
          }
          String oracle = match + ORACLE + form[0];
          List<List<Object>> expected =
              InMemoryQueries.execute(
                      storage,
                      statistics,
                      oracle,
                      ExecutionOptions.withThreads(1),
                      MODES.getFirst())
                  .rows();
          ExecutionOptions.TimeRespectingSettings all =
              ExecutionOptions.TimeRespectingSettings.DEFAULTS;
          for (ExecutionOptions.TimeRespectingSettings forms :
              List.of(all, all.withDominance(false), all.withResultForms(false))) {
            ExecutionOptions options = ExecutionOptions.withThreads(1).withTimeRespecting(forms);
            List<List<Object>> rows =
                InMemoryQueries.execute(storage, statistics, query, options, MODES.getFirst())
                    .rows();
            boolean ordered = form[0].contains("ORDER BY");
            assertEquals(
                rendered(expected, !ordered), rendered(rows, !ordered), forms + ": " + query);
          }
        }
      }
    }
  }

  @Test
  void dominanceDropsEntriesWithoutChangingTheResult() {
    try (InMemoryTables tables = graph(1502)) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      PlannerStatistics statistics = InMemoryStatistics.of(storage);
      String query =
          "MATCH p = (a:N)-[:T*1..4]->(b:N) WHERE "
              + TS_UP
              + " AND properties(rels(p), 'ts')[length(p)] - properties(rels(p), 'ts')[1] <"
              + " INTERVAL('6 hours') RETURN DISTINCT a.id AS s, b.id AS t ORDER BY s, t";
      ExecutionOptions.TimeRespectingSettings all =
          ExecutionOptions.TimeRespectingSettings.DEFAULTS;
      InMemoryQueries.Outcome on =
          InMemoryQueries.execute(
              storage,
              statistics,
              query,
              ExecutionOptions.withThreads(1).withTimeRespecting(all),
              MODES.getFirst());
      InMemoryQueries.Outcome off =
          InMemoryQueries.execute(
              storage,
              statistics,
              query,
              ExecutionOptions.withThreads(1).withTimeRespecting(all.withDominance(false)),
              MODES.getFirst());
      assertEquals(off.rows(), on.rows());
      assertTrue(
          on.profile().get(QueryProfile.Metric.TIME_RESPECTING_DOMINATED_ENTRIES, extendId(on)) > 0,
          "dominated entries");
      assertEquals(
          0,
          off.profile().get(QueryProfile.Metric.TIME_RESPECTING_DOMINATED_ENTRIES, extendId(off)));
    }
  }

  @Test
  void markedFormsEmitFewerRowsThanWalks() {
    try (InMemoryTables tables = graph(1501)) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      PlannerStatistics statistics = InMemoryStatistics.of(storage);
      String match = "MATCH p = (a:N)-[:T*1..4]->(b:N) WHERE " + TS_UP;
      for (String returned :
          new String[] {
            " RETURN count(DISTINCT a)", " RETURN DISTINCT a.id AS s, b.id AS t ORDER BY s, t"
          }) {
        long[] emitted = new long[2];
        List<String> results = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
          ExecutionOptions options =
              ExecutionOptions.withThreads(1)
                  .withTimeRespecting(
                      ExecutionOptions.TimeRespectingSettings.DEFAULTS.withResultForms(i == 0));
          InMemoryQueries.Outcome outcome =
              InMemoryQueries.execute(
                  storage, statistics, match + returned, options, MODES.getFirst());
          int extend = extendId(outcome);
          emitted[i] = outcome.profile().get(QueryProfile.Metric.OUTPUT_ROWS, extend);
          results.add(outcome.rows().toString());
          if (i == 0 && returned.contains("count")) {
            assertTrue(
                outcome
                        .profile()
                        .get(QueryProfile.Metric.TIME_RESPECTING_SOURCES_COMPLETED_EARLY, extend)
                    > 0,
                "sources completed early");
          }
        }
        assertEquals(results.get(1), results.get(0), returned);
        assertTrue(emitted[0] < emitted[1], returned + ": " + emitted[0] + " vs " + emitted[1]);
      }
    }
  }

  // Ordered steps through the temporal adjacency, an opt-in rule.

  /** The default sequence with the opt-in rule {@code TimeRespectingOrderedSteps}. */
  private static final PassSequence ORDERED =
      OptimizerRules.only(List.of("TimeRespectingOrderedSteps")).sequence();

  /** Node 0 reaches the hub 1 at 1950 h; the hub has 2000 edges at 0..1999 h. */
  private static InMemoryTables hub() {
    TestCatalog schema =
        new TestCatalog()
            .node("N", "id", property("id", LogicalTypeId.INT64))
            .rel(
                "T",
                "N",
                "N",
                TestCatalog.StoredDirections.BOTH,
                TestCatalog.Multiplicity.MANY,
                TestCatalog.Multiplicity.MANY,
                property("ts", LogicalTypeId.TIMESTAMP),
                property("w", LogicalTypeId.INT64),
                property("d", LogicalTypeId.DATE));
    Object[] ids = new Object[NODES];
    for (int i = 0; i < NODES; i++) {
      ids[i] = (long) i;
    }
    InMemoryTables.Builder builder = InMemoryTables.builder(schema).column("N", "id", ids);
    builder.edge("T", 0, 1, EPOCH_2024 + 1950 * HOUR, 1L, null);
    for (int i = 0; i < 2000; i++) {
      builder.edge("T", 1, 2 + i % (NODES - 2), EPOCH_2024 + i * HOUR, (long) i, null);
    }
    return builder.build();
  }

  /** {@code body} over {@code tables} with an enabled store, then with a disabled one. */
  private interface WithStores {
    void run(InMemoryStorage enabled, InMemoryStorage disabled, PlannerStatistics statistics);
  }

  private static void withStores(InMemoryTables tables, long derivedBytes, WithStores body) {
    var governor =
        new io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor(
            derivedBytes, new io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics());
    try (var scope =
            io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope.create(
                "time-respecting adjacency",
                io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole.QUERY);
        var store =
            new io.github.semyonsinchenko.ladybug4j.storage.TemporalAdjacencyStore(
                governor, scope, true);
        var off =
            new io.github.semyonsinchenko.ladybug4j.storage.TemporalAdjacencyStore(
                governor, scope, false)) {
      InMemoryStorage plain = InMemoryStorage.of(tables);
      body.run(
          plain.withTemporalAdjacency(store),
          plain.withTemporalAdjacency(off),
          InMemoryStatistics.of(plain));
    } finally {
      governor.close();
    }
  }

  @Test
  void orderedStepsReadOnlyTheEdgesThatCanPass() {
    String query =
        "MATCH p = (a:N)-[:T*2..2]->(b:N) WHERE a.id = 0 AND " + TS_UP + " RETURN count(*)";
    try (InMemoryTables tables = hub()) {
      withStores(
          tables,
          1L << 30,
          (enabled, disabled, statistics) -> {
            ParameterValues none = ParameterValues.empty();
            assertTrue(
                extendLine(
                        InMemoryQueries.map(enabled, statistics, query, none, "UTC", ORDERED)
                            .explain())
                    .contains(" orderedSteps"));
            assertFalse(
                extendLine(InMemoryQueries.map(enabled, statistics, query, none).explain())
                    .contains("orderedSteps"),
                "off by default");
            assertFalse(
                extendLine(
                        InMemoryQueries.map(disabled, statistics, query, none, "UTC", ORDERED)
                            .explain())
                    .contains("orderedSteps"),
                "adjacency unavailable");
            long[] scanned = new long[3];
            List<List<Object>> expected = null;
            int run = 0;
            for (InMemoryStorage storage : new InMemoryStorage[] {enabled, enabled, disabled}) {
              // Ordered steps are an opt-in rule: the second run takes the default sequence, the
              // third has the rule over a disabled adjacency.
              PassSequence sequence = run == 1 ? PassSequence.nativeOrder() : ORDERED;
              InMemoryQueries.Outcome outcome =
                  InMemoryQueries.execute(
                      storage,
                      statistics,
                      query,
                      ExecutionOptions.withThreads(1),
                      MODES.getFirst(),
                      sequence);
              int extend = extendId(outcome);
              scanned[run] =
                  outcome.profile().get(QueryProfile.Metric.RECURSIVE_EDGES_SCANNED, extend);
              if (run == 0) {
                assertEquals("REBUILT", outcome.profile().adjacencyMode(extend));
                expected = outcome.rows();
                assertEquals("[[49]]", expected.toString());
              } else {
                assertEquals(expected, outcome.rows());
                assertEquals(null, outcome.profile().adjacencyMode(extend), "off by default");
              }
              run++;
            }
            assertTrue(scanned[0] < scanned[1], scanned[0] + " vs " + scanned[1]);
            assertEquals(scanned[1], scanned[2]);
          });
    }
  }

  @Test
  void orderedStepsKeepTheRowsOfRandomGraphs() {
    for (long seed : new long[] {1501, 1503}) {
      try (InMemoryTables tables = graph(seed)) {
        withStores(
            tables,
            1L << 30,
            (enabled, disabled, statistics) -> {
              for (String pattern : PATTERNS) {
                for (String condition : CONDITIONS) {
                  String query = pattern + " WHERE " + condition + " RETURN a.id, b.id, length(p)";
                  List<String> expected =
                      rendered(
                          InMemoryQueries.execute(
                                  disabled,
                                  statistics,
                                  query,
                                  ExecutionOptions.withThreads(1),
                                  MODES.getFirst())
                              .rows(),
                          false);
                  List<String> rows =
                      rendered(
                          InMemoryQueries.execute(
                                  enabled,
                                  statistics,
                                  query,
                                  ExecutionOptions.withThreads(1),
                                  MODES.getFirst(),
                                  ORDERED)
                              .rows(),
                          false);
                  assertEquals(expected, rows, query);
                }
              }
            });
      }
    }
  }

  @Test
  void aDeniedAdjacencyReadsEveryEdgeAndSaysWhy() {
    String query =
        "MATCH p = (a:N)-[:T*2..2]->(b:N) WHERE a.id = 0 AND " + TS_UP + " RETURN count(*)";
    try (InMemoryTables tables = hub()) {
      withStores(
          tables,
          4096,
          (enabled, disabled, statistics) -> {
            InMemoryQueries.Outcome outcome =
                InMemoryQueries.execute(
                    enabled,
                    statistics,
                    query,
                    ExecutionOptions.withThreads(1),
                    MODES.getFirst(),
                    ORDERED);
            assertEquals("[[49]]", outcome.rows().toString());
            String mode = outcome.profile().adjacencyMode(extendId(outcome));
            assertTrue(mode.startsWith("SCAN(memory denied"), mode);
          });
    }
  }

  /** The operator ID of the plan's recursive extend. */
  private static int extendId(InMemoryQueries.Outcome outcome) {
    for (var pipeline : outcome.plan().pipelines()) {
      if (pipeline.sink().type().name().equals("RECURSIVE_EXTEND")) {
        return pipeline.sink().id();
      }
    }
    throw new AssertionError("no recursive extend");
  }

  /**
   * A strict order over one property gives every relationship of a passing path a distinct value,
   * so a {@code TRAIL} pattern is searched as a walk; and the forms in the predicate of the next
   * {@code WITH}, over a carried path or a {@code properties(rels(p), 'x')} alias with {@code
   * size(alias)} for the length, are recognized when that {@code WITH} keeps its rows. Each returns
   * the rows of enumerate-then-filter, whose oracle adds a path-value read to the same predicate.
   */
  @Test
  void trailAndWithFormsReturnTheRowsOfEnumerateThenFilter() {
    String ts = "properties(rels(p), 'ts')";
    List<String[]> queries =
        List.of(
            new String[] {
              "MATCH p = (a:N)-[:T* TRAIL 1..3]->(b:N) WHERE " + TS_UP,
              " RETURN a.id, b.id, length(p)"
            },
            new String[] {
              "MATCH p = (a:N)-[:T* TRAIL 2..4 (r, _ | WHERE r.w > 0)]->(b:N) WHERE "
                  + TS_UP.replace("] >", "] <")
                  + " AND "
                  + ts
                  + "[length(p)] - "
                  + ts
                  + "[1] <= INTERVAL('0 hours')",
              " RETURN count(*)"
            },
            new String[] {
              "MATCH p = (a:N)-[:T* TRAIL 1..3]->(b:N) WITH p, b, "
                  + ts
                  + " AS ts WHERE all(i IN range(1, size(ts) - 1) WHERE ts[i] < ts[i + 1])",
              " WITH DISTINCT b, length(p) AS d RETURN b.id, d"
            },
            new String[] {
              "MATCH p = (a:N)<-[:T*1..3]-(b:N) WITH p, a, b, "
                  + ts
                  + " AS ts WHERE a.id < 30 AND all(i IN range(2, size(ts)) WHERE ts[i] > ts[i -"
                  + " 1]) AND ts[size(ts)] - ts[1] <= INTERVAL('4 hours')",
              " RETURN a.id, b.id, length(p)"
            },
            new String[] {
              "MATCH (c:N) WHERE c.id < 20 MATCH p = (c)-[:T* TRAIL 1..3]->(b:N) WITH c, p"
                  + " WHERE all(i IN range(1, size(rels(p)) - 1) WHERE "
                  + ts
                  + "[i + 1] > "
                  + ts
                  + "[i])",
              " RETURN c.id, count(*)"
            });
    int nonEmpty = 0;
    for (long seed : new long[] {1501, 1502, 1503}) {
      try (InMemoryTables tables = graph(seed)) {
        InMemoryStorage storage = InMemoryStorage.of(tables);
        PlannerStatistics statistics = InMemoryStatistics.of(storage);
        for (String[] parts : queries) {
          String query = parts[0] + parts[1];
          String oracle = parts[0] + ORACLE + parts[1];
          String line =
              extendLine(
                  InMemoryQueries.map(storage, statistics, query, ParameterValues.empty())
                      .explain());
          assertTrue(
              line.contains("timeRespecting=[") && !line.contains("declined"), query + "\n" + line);
          assertFalse(line.contains("trackPath"), line);
          assertTrue(line.contains("semantic=WALK"), line);
          String oracleLine =
              extendLine(
                  InMemoryQueries.map(storage, statistics, oracle, ParameterValues.empty())
                      .explain());
          assertTrue(oracleLine.contains("trackPath"), oracleLine);
          List<List<Object>> expected =
              InMemoryQueries.execute(
                      storage,
                      statistics,
                      oracle,
                      ExecutionOptions.withThreads(1),
                      MODES.getFirst())
                  .rows();
          if (!expected.isEmpty() && !"[[0]]".equals(expected.toString())) {
            nonEmpty++;
          }
          for (CodegenOptions mode : MODES) {
            for (int threads : new int[] {1, 4}) {
              assertEquals(
                  rendered(expected, true),
                  rendered(
                      InMemoryQueries.execute(
                              storage,
                              statistics,
                              query,
                              ExecutionOptions.withThreads(threads),
                              mode)
                          .rows(),
                      true),
                  mode.mode() + " threads=" + threads + ": " + query);
            }
          }
        }
      }
    }
    assertTrue(nonEmpty >= 3 * queries.size() - 2, nonEmpty + " non-empty results");
  }

  /**
   * A {@code WITH} predicate is not moved below a {@code WITH} that deduplicates, aggregates,
   * orders or limits, nor into an optional match; a later read of the carried path keeps tracking.
   */
  @Test
  void withFormsThatMustNotBeRewrittenKeepTheFilter() {
    String ts = "properties(rels(p), 'ts')";
    String carried = " AS ts WHERE all(i IN range(1, size(ts) - 1) WHERE ts[i] < ts[i + 1])";
    List<String> queries =
        List.of(
            "MATCH p = (a:N)-[:T*1..3]->(b:N) WITH DISTINCT b, "
                + ts
                + carried
                + " RETURN count(*)",
            "MATCH p = (a:N)-[:T*1..3]->(b:N) WITH p, b, "
                + ts
                + carried.replace(" AS ts WHERE", " AS ts ORDER BY b.id LIMIT 50 WHERE")
                + " RETURN count(*)",
            "MATCH (c:N) OPTIONAL MATCH p = (c)-[:T*1..3]->(b:N) WITH c, p, "
                + ts
                + carried
                + " RETURN count(*)",
            "MATCH p = (a:N)-[:T*1..3]->(b:N) WITH p, b, "
                + ts
                + carried
                + " RETURN size(nodes(p))");
    try (InMemoryTables tables = graph(1501)) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      PlannerStatistics statistics = InMemoryStatistics.of(storage);
      for (String query : queries) {
        String explain =
            InMemoryQueries.map(storage, statistics, query, ParameterValues.empty()).explain();
        String line = extendLine(explain);
        assertTrue(
            !line.contains("timeRespecting=[") || line.contains("declined"), query + "\n" + line);
        assertTrue(explain.contains(" FILTER predicate="), query + "\n" + explain);
      }
    }
  }
}
