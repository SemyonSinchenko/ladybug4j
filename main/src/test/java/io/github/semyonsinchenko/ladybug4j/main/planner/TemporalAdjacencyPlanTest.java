package io.github.semyonsinchenko.ladybug4j.main.planner;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.BoundValue;
import io.github.semyonsinchenko.ladybug4j.binder.ParameterValues;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.optimizer.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.PlannerStatistics.ValueRange;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import io.github.semyonsinchenko.ladybug4j.storage.TemporalAdjacencyStore;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Change 149, design D6 and the {@code optimizer/graph-aware} requirement "Windowed extend access
 * path": with temporal adjacency enabled, an extend that owns a narrow range conjunct on a
 * timestamp, {@code DATE} or integer relationship property plans the temporal adjacency and
 * discloses it as {@code adjacency=REBUILT(<property>)} on its explain line; a whole-range window,
 * a window in a filter the extend does not own, and {@code INTERVAL}, {@code DOUBLE} and {@code
 * STRING} windows do not; parameter bounds always plan it. Every planned query returns the rows of
 * temporal adjacency {@code OFF} in every code generation mode with one worker (in order) and four
 * (as a multiset).
 *
 * <p>Data: forward and backward {@code T(ts TIMESTAMP, d DATE, i INT32, w INT64, x DOUBLE, s
 * STRING, span INTERVAL)} over 2024, with two hubs longer than a batch, ties, parallel edges, and
 * nulls at every 17th edge.
 */
@Timeout(300)
class TemporalAdjacencyPlanTest {

  private static final int NODES = 200;
  private static final long HOUR = 3_600_000_000L;
  private static final long DAY = 24 * HOUR;
  private static final long EPOCH_2024 = 1_704_067_200_000_000L;
  private static final int EPOCH_DAY_2024 = 19_723;

  private static InMemoryTables tables;
  private static InMemoryStorage plain;
  private static InMemoryStorage adjacency;
  private static InMemoryStorage disabled;
  private static PlannerStatistics statistics;
  private static int edges;
  private static MemoryGovernor governor;
  private static MemoryScope scope;
  private static TemporalAdjacencyStore store;
  private static TemporalAdjacencyStore offStore;

  private static final String NARROW =
      "MATCH (a:N)-[t:T]->(b:N) WHERE t.ts >= timestamp('2024-10-01') AND t.ts <"
          + " timestamp('2024-10-03') RETURN a.id, b.id, t.ts, t.w, t.s";

  @BeforeAll
  static void open() {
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
                property("d", LogicalTypeId.DATE),
                property("i", LogicalTypeId.INT32),
                property("w", LogicalTypeId.INT64),
                property("x", LogicalTypeId.DOUBLE),
                property("s", LogicalTypeId.STRING),
                property("span", LogicalTypeId.INTERVAL));
    Object[] ids = new Object[NODES];
    for (int i = 0; i < NODES; i++) {
      ids[i] = (long) i;
    }
    InMemoryTables.Builder builder = InMemoryTables.builder(schema).column("N", "id", ids);
    int edge = 0;
    for (int src = 0; src < NODES; src++) {
      int degree = src == 3 ? 5_000 : src == 7 ? 2_049 : (src * 7) % 13;
      for (int k = 0; k < degree; k++) {
        boolean isNull = edge % 17 == 5;
        // Every 5th edge repeats the previous one's values: ties and parallel edges.
        int at = edge % 5 == 4 ? edge - 1 : edge;
        long day = (at * 7919L) % 366;
        builder.edge(
            "T",
            src,
            (src + k % 11) % NODES,
            isNull ? null : EPOCH_2024 + day * DAY + (at % 24) * HOUR,
            isNull ? null : LocalDate.ofEpochDay(EPOCH_DAY_2024 + day),
            isNull ? null : (int) ((at * 31L) % 1000),
            (long) at,
            isNull ? null : (double) (at % 100),
            "s" + at,
            new Int128(at % 3, at * 1000L));
        edge++;
      }
    }
    edges = edge;
    tables = builder.build();
    plain = InMemoryStorage.of(tables);
    governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    scope = MemoryScope.create("temporal adjacency plans", ScopeRole.QUERY);
    store = new TemporalAdjacencyStore(governor, scope, true);
    offStore = new TemporalAdjacencyStore(governor, scope, false);
    adjacency = plain.withTemporalAdjacency(store);
    disabled = plain.withTemporalAdjacency(offStore);
    statistics = withRelationshipRanges(InMemoryStatistics.of(plain));
  }

  @AfterAll
  static void close() {
    store.close();
    offStore.close();
    scope.close();
    governor.close();
    tables.close();
  }

  /**
   * The in-memory statistics plus the relationship ranges native chunk metadata would give: the
   * whole year for {@code ts} and {@code d}, {@code [0, 999]} for {@code i}, the edge numbers for
   * {@code w}.
   */
  private static PlannerStatistics withRelationshipRanges(PlannerStatistics base) {
    CatalogEntry rel = plain.catalog().catalog().relGroups().getFirst();
    Map<Integer, ValueRange> ranges = new java.util.TreeMap<>();
    for (CatalogEntry.PropertyDefinition definition : rel.payload().properties().definitions()) {
      switch (definition.name()) {
        case "ts" ->
            ranges.put(
                definition.propertyId(),
                new ValueRange(EPOCH_2024, EPOCH_2024 + 365 * DAY + 23 * HOUR));
        case "d" ->
            ranges.put(
                definition.propertyId(), new ValueRange(EPOCH_DAY_2024, EPOCH_DAY_2024 + 365));
        case "i" -> ranges.put(definition.propertyId(), new ValueRange(0, 999));
        case "w" -> ranges.put(definition.propertyId(), new ValueRange(0, edges - 1));
        default -> {}
      }
    }
    return new PlannerStatistics(
        base.snapshotId(), base.nodeTables(), base.relGroups(), Map.of(rel.oid().value(), ranges));
  }

  private static String explain(InMemoryStorage storage, String cypher, ParameterValues values) {
    PhysicalPlan plan = InMemoryQueries.map(storage, statistics, cypher, values);
    return plan.explain();
  }

  private static String extendLine(String explain) {
    for (String line : explain.split("\n")) {
      if (line.contains("SCAN_REL_TABLE")) {
        return line;
      }
    }
    throw new AssertionError("no extend in\n" + explain);
  }

  private static void assertPlanned(String property, String cypher, ParameterValues values) {
    String line = extendLine(explain(adjacency, cypher, values));
    assertTrue(line.contains(" adjacency=REBUILT(" + property + ")"), line);
    assertFalse(extendLine(explain(plain, cypher, values)).contains("adjacency="));
    assertFalse(extendLine(explain(disabled, cypher, values)).contains("adjacency="));
  }

  private static void assertNotPlanned(String cypher) {
    String explain = explain(adjacency, cypher, ParameterValues.empty());
    for (String line : explain.split("\n")) {
      assertFalse(line.contains("adjacency="), explain);
    }
  }

  @Test
  void aNarrowWindowPlansTheTemporalAdjacency() {
    assertPlanned("ts", NARROW, ParameterValues.empty());
    assertPlanned(
        "ts",
        "MATCH (a:N)<-[t:T]-(b:N) WHERE timestamp('2024-03-05') > t.ts AND t.ts >"
            + " timestamp('2024-03-01') RETURN a.id, b.id, t.w",
        ParameterValues.empty());
    assertPlanned(
        "d",
        "MATCH (a:N)-[t:T]->(b:N) WHERE t.d >= date('2024-06-01') AND t.d <= date('2024-06-08')"
            + " RETURN a.id, t.d",
        ParameterValues.empty());
    assertPlanned(
        "i",
        "MATCH (a:N)-[t:T]->(b:N) WHERE t.i >= 100 AND t.i < 120 RETURN a.id, t.i",
        ParameterValues.empty());
    assertPlanned(
        "w",
        "MATCH (a:N)-[t:T]->(b:N) WHERE t.w >= 0 AND t.w < 40 RETURN a.id, t.w",
        ParameterValues.empty());
  }

  @Test
  void aWholeRangeWindowReadsEveryEdge() {
    assertNotPlanned(
        "MATCH (a:N)-[t:T]->(b:N) WHERE t.ts >= timestamp('2024-01-01') AND t.ts <"
            + " timestamp('2025-01-01') RETURN a.id, b.id, t.w");
    assertNotPlanned(
        "MATCH (a:N)-[t:T]->(b:N) WHERE t.ts >= timestamp('2024-02-01') RETURN a.id, t.w");
  }

  @Test
  void aWindowTheExtendDoesNotOwnPlansNothing() {
    // The window is applied above the LIMIT, not in a filter chain over the extend.
    String aboveLimit =
        "MATCH (a:N)-[t:T]->(b:N) WITH a, t LIMIT 1000000 WITH a, t WHERE t.ts >="
            + " timestamp('2024-10-01') AND t.ts < timestamp('2024-10-03') RETURN a.id, t.w";
    assertNotPlanned(aboveLimit);
    // The same window as the limited WITH's own predicate, which filters the rows the limit kept.
    assertNotPlanned(
        "MATCH (a:N)-[t:T]->(b:N) WITH a, t LIMIT 1000000 WHERE t.ts >= timestamp('2024-10-01')"
            + " AND t.ts < timestamp('2024-10-03') RETURN a.id, t.w");
    assertTrue(
        explain(adjacency, aboveLimit, ParameterValues.empty())
            .contains("FILTER predicate=AND(GREATER_THAN_EQUALS(t.ts,"));
    // A bound read from the neighbor, not a literal or parameter.
    assertNotPlanned(
        "MATCH (a:N)-[t:T]->(b:N)-[u:T]->(c:N) WHERE a.id = 3 AND t.ts < u.ts RETURN b.id, c.id");
  }

  @Test
  void intervalDoubleAndStringWindowsPlanNothing() {
    assertNotPlanned(
        "MATCH (a:N)-[t:T]->(b:N) WHERE t.span > interval('1 day') AND t.span < interval('2"
            + " days') RETURN a.id, t.w");
    assertNotPlanned("MATCH (a:N)-[t:T]->(b:N) WHERE t.x >= 10.0 AND t.x < 11.0 RETURN a.id, t.w");
    assertNotPlanned("MATCH (a:N)-[t:T]->(b:N) WHERE t.s >= 's10' AND t.s < 's11' RETURN t.w");
  }

  private static final String PARAMETERS =
      "MATCH (a:N)-[t:T]->(b:N) WHERE t.ts >= $lo AND t.ts < $hi RETURN a.id, b.id, t.ts, t.w";

  private static ParameterValues window(long lo, long hi) {
    return ParameterValues.of(
        Map.of(
            "lo", new BoundValue.TimestampValue(LogicalTypeId.TIMESTAMP, lo),
            "hi", new BoundValue.TimestampValue(LogicalTypeId.TIMESTAMP, hi)));
  }

  @Test
  void parameterBoundsPlanTheTemporalAdjacencyForAnyWindow() {
    assertPlanned("ts", PARAMETERS, window(EPOCH_2024, EPOCH_2024 + 400 * DAY));
    assertPlanned(
        "ts",
        "MATCH (a:N)-[t:T]->(b:N) WHERE t.ts >= timestamp('2024-01-01') AND t.ts < $hi RETURN"
            + " t.w",
        ParameterValues.of(
            Map.of("hi", new BoundValue.TimestampValue(LogicalTypeId.TIMESTAMP, EPOCH_2024))));
  }

  /** The queries of the differential, with their parameter values. */
  private record Case(String property, String cypher, ParameterValues values) {}

  private static List<Case> cases() {
    return List.of(
        new Case("ts", NARROW, ParameterValues.empty()),
        new Case(
            "ts",
            "MATCH (a:N)<-[t:T]-(b:N) WHERE t.ts > timestamp('2024-03-01') AND t.ts <="
                + " timestamp('2024-03-09 05:00:00') AND t.w % 3 <> 0 RETURN a.id, b.id, t.w, t.s",
            ParameterValues.empty()),
        new Case(
            "d",
            "MATCH (a:N)-[t:T]->(b:N) WHERE t.d >= date('2024-06-01') AND t.d < date('2024-06-08')"
                + " RETURN a.id, b.id, t.d, t.w",
            ParameterValues.empty()),
        new Case(
            "i",
            "MATCH (a:N)<-[t:T]-(b:N) WHERE t.i >= 100 AND t.i <= 120 AND t.i <> 110 RETURN a.id,"
                + " b.id, t.i",
            ParameterValues.empty()),
        new Case(
            "ts",
            "MATCH (a:N)-[t:T]->(b:N) WHERE t.ts >= timestamp('2025-01-01') RETURN a.id, t.w",
            ParameterValues.empty()),
        new Case("ts", PARAMETERS, window(EPOCH_2024 + 100 * DAY, EPOCH_2024 + 103 * DAY)),
        new Case("ts", PARAMETERS, window(EPOCH_2024 + 103 * DAY, EPOCH_2024 + 100 * DAY)),
        new Case(
            "ts",
            "MATCH (a:N)-[t:T]->(b:N) WHERE t.ts >= $lo AND t.ts < $hi RETURN count(*), sum(t.w)",
            window(EPOCH_2024 - DAY, EPOCH_2024 + 400 * DAY)));
  }

  private static final List<CodegenOptions> MODES =
      List.of(
          CodegenOptions.defaults().withMode(CodegenOptions.Mode.INTERPRETED),
          CodegenOptions.defaults().withMode(CodegenOptions.Mode.EAGER),
          CodegenOptions.defaults().withMode(CodegenOptions.Mode.TIERED),
          CodegenOptions.defaults()
              .withMode(CodegenOptions.Mode.ADAPTIVE)
              .withAdaptiveTimeBudget(java.time.Duration.ZERO));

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

  @Test
  void plannedQueriesReturnTheRowsOfTemporalAdjacencyOffInEveryMode() {
    for (Case query : cases()) {
      List<List<Object>> expected =
          InMemoryQueries.executeRepeatedly(
                  plain,
                  statistics,
                  query.cypher(),
                  query.values(),
                  ExecutionOptions.withThreads(1),
                  MODES.getFirst(),
                  1)
              .getFirst()
              .rows();
      assertPlanned(query.property(), query.cypher(), query.values());
      for (CodegenOptions mode : MODES) {
        for (int threads : new int[] {1, 4}) {
          List<InMemoryQueries.Outcome> outcomes =
              InMemoryQueries.executeRepeatedly(
                  adjacency,
                  statistics,
                  query.cypher(),
                  query.values(),
                  ExecutionOptions.withThreads(threads),
                  mode,
                  3);
          String label = mode.mode() + " threads=" + threads + ": " + query.cypher();
          for (InMemoryQueries.Outcome outcome : outcomes) {
            assertEquals(
                rendered(expected, threads > 1),
                rendered(outcome.rows(), threads > 1),
                label + "\n" + outcome.profile().render(outcome.plan()));
          }
          QueryProfile last = outcomes.getLast().profile();
          String profile = last.render(outcomes.getLast().plan());
          assertTrue(profile.contains("adjacency=REBUILT"), label + "\n" + profile);
        }
      }
    }
  }

  @Test
  void aNarrowWindowSkipsEdgesThroughTheStructure() {
    List<InMemoryQueries.Outcome> outcomes =
        InMemoryQueries.executeRepeatedly(
            adjacency,
            statistics,
            NARROW,
            ParameterValues.empty(),
            ExecutionOptions.withThreads(1),
            MODES.getFirst(),
            2);
    QueryProfile profile = outcomes.getLast().profile();
    // Only the two hubs (5,000 and 2,049 edges) are long enough to narrow; a two-day window keeps
    // about 0.5 % of their edges.
    assertTrue(
        profile.total(QueryProfile.Metric.ADJACENCY_EDGES_SKIPPED) > 6_900,
        profile.render(outcomes.getLast().plan()));
  }
}
