package io.github.semyonsinchenko.ladybug4j.main.graph;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.ParameterValues;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.PlannerStatistics;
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
 * Change 150, the {@code graph/time-respecting-expansion} requirements: every recognized
 * time-respecting form returns the rows of enumerate-then-filter in every code generation mode,
 * with one worker (in order where the query orders) and four (as a multiset). The oracle is the
 * same query with the always-true conjunct {@code size(nodes(p)) >= 0}, which reads the path value
 * and so keeps path tracking and the post-filter.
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
              + " properties(rels(p), 'w')[i])");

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
                property("d", LogicalTypeId.DATE));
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
        for (int c = 0; c < copies; c++) {
          builder.edge("T", src, target, ts, w, d);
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
              new String[] {"MATCH p = (a:N)-[:T* TRAIL 1..3]->(b:N) WHERE " + TS_UP, "TRAIL"},
              new String[] {"MATCH p = (a:N)-[:T* ACYCLIC 1..3]->(b:N) WHERE " + TS_UP, "ACYCLIC"},
              new String[] {"MATCH p = (a:N)-[:T*0..3]->(b:N) WHERE " + TS_UP, "lower bound 0"},
              new String[] {
                "MATCH p = (a:N)-[:T*1..3 (r, n | WHERE n.id > 2)]->(b:N) WHERE " + TS_UP,
                "a node predicate"
              },
              new String[] {
                "MATCH p = (a:N)-[:T*1..3]->(b:N) WHERE " + TS_UP.replace("'ts'", "'d'"),
                "property type DATE"
              },
              new String[] {
                "MATCH p = (a:N)-[:T*1..3]->(b:N) WHERE properties(rels(p), 'w')[length(p)] -"
                    + " properties(rels(p), 'w')[1] < 3",
                null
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
        assertTrue(explain.contains("FILTER predicate=ALL") || form[1] == null, explain);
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
}
