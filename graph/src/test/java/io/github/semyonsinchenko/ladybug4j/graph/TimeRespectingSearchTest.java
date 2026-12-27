package io.github.semyonsinchenko.ladybug4j.graph;

import static io.github.semyonsinchenko.ladybug4j.graph.RecursiveTestSupport.graph;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.common.testing.TestVectorCapacity;
import io.github.semyonsinchenko.ladybug4j.graph.TimeRespectingSearch.Comparison;
import io.github.semyonsinchenko.ladybug4j.graph.TimeRespectingSearch.Condition;
import io.github.semyonsinchenko.ladybug4j.graph.TimeRespectingSearch.IntervalBound;
import io.github.semyonsinchenko.ladybug4j.graph.TimeRespectingSearch.Values;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import io.github.semyonsinchenko.ladybug4j.storage.TemporalAdjacencyStore;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code graph/time-respecting-expansion}: the state-carrying search over hand-checked graphs. A
 * level lists (node, multiplicity, emits) entries; values are microseconds.
 */
class TimeRespectingSearchTest {

  @TempDir java.nio.file.Path directory;

  private static final long HOUR = 3_600_000_000L;

  private static RecursiveGraph topology(InMemoryTables tables, int nodes, RelDirection direction) {
    return new RecursiveGraph(
        List.of(new RecursiveGraph.NodeExtent(0, nodes - 1)),
        List.of(
            new RecursiveGraph.RelStep(
                tables.relTable("E"), List.of(direction), 0, 0, List.of(0, 2))));
  }

  private static TimeRespectingSearch search(
      RecursiveTestSupport.Env env,
      InMemoryTables tables,
      int nodes,
      Condition condition,
      int maxLevel,
      RelDirection direction) {
    return search(
        env,
        tables,
        nodes,
        condition,
        maxLevel,
        TimeRespectingSearch.Mode.walks(),
        TimeRespectingSearch.ENTRY_CAP,
        direction);
  }

  private static TimeRespectingSearch search(
      RecursiveTestSupport.Env env,
      InMemoryTables tables,
      int nodes,
      Condition condition,
      int maxLevel,
      TimeRespectingSearch.Mode mode,
      int entryCap) {
    return search(env, tables, nodes, condition, maxLevel, mode, entryCap, RelDirection.FWD);
  }

  private static TimeRespectingSearch search(
      RecursiveTestSupport.Env env,
      InMemoryTables tables,
      int nodes,
      Condition condition,
      int maxLevel,
      TimeRespectingSearch.Mode mode,
      int entryCap,
      RelDirection direction) {
    return search(
        env,
        tables,
        nodes,
        condition,
        maxLevel,
        mode,
        entryCap,
        TimeRespectingSearch.RADIX_MIN_ENTRIES,
        direction);
  }

  private static TimeRespectingSearch search(
      RecursiveTestSupport.Env env,
      InMemoryTables tables,
      int nodes,
      Condition condition,
      int maxLevel,
      TimeRespectingSearch.Mode mode,
      int entryCap,
      int radixMinEntries,
      RelDirection direction) {
    return new TimeRespectingSearch(
        topology(tables, nodes, direction),
        condition,
        new int[] {1},
        maxLevel,
        mode,
        null,
        entryCap,
        radixMinEntries,
        env.snapshot,
        env.governor,
        env.scope,
        TestVectorCapacity.rows(),
        null);
  }

  /** Every level from {@code source}: "level:node*multiplicity" per emitting entry. */
  private static List<String> levels(TimeRespectingSearch search, long source) {
    List<String> out = new ArrayList<>();
    search.start(0, source);
    while (search.advance(() -> false)) {
      for (int i = 0; i < search.size(); i++) {
        if (search.emits(i)) {
          out.add(search.level() + ":" + search.offset(i) + "*" + search.multiplicity(i));
        }
      }
    }
    return out;
  }

  /**
   * Runs {@code sources} (node offsets) in batches of {@code batch} and lists every emission as
   * "source:level:node*multiplicity", in emission order.
   */
  private static List<String> emissions(TimeRespectingSearch search, int batch, int... sources) {
    List<String> out = new ArrayList<>();
    int[] tables = new int[batch];
    long[] offsets = new long[batch];
    for (int from = 0; from < sources.length; from += batch) {
      int count = Math.min(batch, sources.length - from);
      for (int i = 0; i < count; i++) offsets[i] = sources[from + i];
      search.startBatch(tables, offsets, count);
      while (search.advance(() -> false)) {}
      search.finishBatch();
      for (int i = 0; i < search.emissionCount(); i++) {
        out.add(
            offsets[search.emittedSource(i)]
                + ":"
                + search.emittedLevel(i)
                + ":"
                + search.emittedOffset(i)
                + "*"
                + search.emittedMultiplicity(i));
      }
    }
    return out;
  }

  private static TimeRespectingSearch.Mode batches(int maxBatch) {
    return new TimeRespectingSearch.Mode(1, TimeRespectingSearch.ResultForm.WALKS, false, maxBatch);
  }

  private static Condition increasing() {
    return new Condition(Values.INTEGER, false, Comparison.GREATER, null, null);
  }

  @Test
  void increasingValuesFollowOnlyLaterEdges() throws Exception {
    // 0 -(1)-> 1 -(2)-> 2 -(1)-> 3, and 1 -(5)-> 3: 0,1,2 is increasing, 0,1,2,3 is not.
    try (InMemoryTables tables =
            graph(4)
                .edge("E", 0, 1, 1L)
                .edge("E", 1, 2, 2L)
                .edge("E", 2, 3, 1L)
                .edge("E", 1, 3, 5L)
                .build();
        RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory);
        TimeRespectingSearch search = search(env, tables, 4, increasing(), 3, RelDirection.FWD)) {
      assertEquals(List.of("1:1*1", "2:2*1", "2:3*1"), levels(search, 0));
      assertEquals(1, search.rejectedSteps());
      // From node 1 the walk 1,2,3 starts at 2 and falls to 1.
      assertEquals(List.of("1:2*1", "1:3*1"), levels(search, 1));
    }
  }

  @Test
  void equalStatesMergeByAddingMultiplicities() throws Exception {
    // Three parallel edges 0 -> 1 with value 1, then 1 -> 2 with value 2: one entry of three walks.
    try (InMemoryTables tables =
            graph(3)
                .edge("E", 0, 1, 1L)
                .edge("E", 0, 1, 1L)
                .edge("E", 0, 1, 1L)
                .edge("E", 1, 2, 2L)
                .build();
        RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory);
        TimeRespectingSearch search = search(env, tables, 3, increasing(), 2, RelDirection.FWD)) {
      assertEquals(List.of("1:1*3", "2:2*3"), levels(search, 0));
      assertEquals(2, search.mergedEntries());
    }
  }

  @Test
  void aWindowPrunesPrefixesThatCanNeverPass() throws Exception {
    // Values 0h, 2h, 5h along 0 -> 1 -> 2 -> 3; the window last - first < 3h keeps 0,1,2 only.
    try (InMemoryTables tables =
            graph(4)
                .edge("E", 0, 1, 0L)
                .edge("E", 1, 2, 2 * HOUR)
                .edge("E", 2, 3, 5 * HOUR)
                .build();
        RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory);
        TimeRespectingSearch search =
            search(
                env,
                tables,
                4,
                new Condition(
                    Values.TIMESTAMP,
                    false,
                    Comparison.GREATER,
                    null,
                    new IntervalBound(Comparison.LESS, 0, 3 * HOUR)),
                3,
                RelDirection.FWD)) {
      assertEquals(List.of("1:1*1", "2:2*1"), levels(search, 0));
      assertEquals(1, search.rejectedSteps());
    }
  }

  @Test
  void aGapBoundsEachStep() throws Exception {
    // Gaps of 1h and 3h; next - previous <= 2h stops after the first step.
    try (InMemoryTables tables =
            graph(3).edge("E", 0, 1, HOUR).edge("E", 1, 2, 4 * HOUR).edge("E", 0, 2, 0L).build();
        RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory);
        TimeRespectingSearch search =
            search(
                env,
                tables,
                3,
                new Condition(
                    Values.TIMESTAMP,
                    false,
                    null,
                    new IntervalBound(Comparison.LESS_EQUALS, 0, 2 * HOUR),
                    null),
                2,
                RelDirection.FWD)) {
      assertEquals(List.of("1:1*1", "1:2*1"), levels(search, 0));
    }
  }

  @Test
  void nullValuesPassOnlyWhereNoConjunctReadsThem() throws Exception {
    // 0 -(null)-> 1 -(2)-> 2: the null edge is a length-1 path of a pairwise condition only.
    try (InMemoryTables tables =
            graph(3).edge("E", 0, 1, (Object) null).edge("E", 1, 2, 2L).build();
        RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory)) {
      try (TimeRespectingSearch search =
          search(env, tables, 3, increasing(), 2, RelDirection.FWD)) {
        assertEquals(List.of("1:1*1"), levels(search, 0));
      }
      Condition windowOnly =
          new Condition(
              Values.TIMESTAMP, false, null, null, new IntervalBound(Comparison.LESS, 0, HOUR));
      try (TimeRespectingSearch search = search(env, tables, 3, windowOnly, 2, RelDirection.FWD)) {
        // The first value is null, so no walk from 0 passes the window.
        assertEquals(List.of(), levels(search, 0));
        // From 1 the walk 1 -> 2 passes alone.
        assertEquals(List.of("1:2*1"), levels(search, 1));
      }
    }
  }

  @Test
  void aReversedWalkComparesInPathOrder() throws Exception {
    // Edges 0 -(1)-> 1 -(2)-> 2 searched backward from 2: the walk meets 2 first, then 1, and the
    // path from 0 to 2 increases, so both reversed steps pass.
    try (InMemoryTables tables = graph(3).edge("E", 0, 1, 1L).edge("E", 1, 2, 2L).build();
        RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory);
        TimeRespectingSearch search =
            search(
                env,
                tables,
                3,
                new Condition(Values.INTEGER, true, Comparison.GREATER, null, null),
                2,
                RelDirection.BWD)) {
      assertEquals(List.of("1:1*1", "2:0*1"), levels(search, 2));
    }
    try (InMemoryTables tables = graph(3).edge("E", 0, 1, 2L).edge("E", 1, 2, 1L).build();
        RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory);
        TimeRespectingSearch search =
            search(
                env,
                tables,
                3,
                new Condition(Values.INTEGER, true, Comparison.GREATER, null, null),
                2,
                RelDirection.BWD)) {
      assertEquals(List.of("1:1*1"), levels(search, 2));
    }
  }

  @Test
  void aStopRequestEndsTheLevel() throws Exception {
    try (InMemoryTables tables = graph(2).edge("E", 0, 1, 1L).build();
        RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory);
        TimeRespectingSearch search = search(env, tables, 2, increasing(), 2, RelDirection.FWD)) {
      search.start(0, 0);
      assertFalse(search.advance(() -> true));
      search.start(0, 0);
      assertTrue(search.advance(() -> false));
      assertEquals(1, search.size());
    }
  }

  @Test
  void sourcesSharingANodeKeepTheirOwnEntries() throws Exception {
    // 0 -(1)-> 2 and 1 -(1)-> 2 reach node 2 in equal state; 2 -(2)-> 3 extends both.
    try (InMemoryTables tables =
            graph(4).edge("E", 0, 2, 1L).edge("E", 1, 2, 1L).edge("E", 2, 3, 2L).build();
        RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory);
        TimeRespectingSearch search =
            search(env, tables, 4, increasing(), 2, batches(4), TimeRespectingSearch.ENTRY_CAP)) {
      assertEquals(List.of("0:1:2*1", "0:2:3*1", "1:1:2*1", "1:2:3*1"), emissions(search, 4, 0, 1));
      assertEquals(0, search.mergedEntries());
      assertEquals(1, search.sourceBatches());
      assertEquals(2, search.sourceRuns());
      // One bound batch per level reads node 2's edges once for both sources.
      assertEquals(3, search.edgesScanned());
      assertEquals(4, search.nextBatchSize(2, 4), "a batch below a quarter of the cap doubles");
      assertEquals(4, search.nextBatchSize(4, 4), "up to the maximum");
    }
  }

  @Test
  void batchSizesDoNotChangeTheEmissions() throws Exception {
    java.util.Random random = new java.util.Random(1501);
    var builder = graph(24);
    for (int edge = 0; edge < 120; edge++)
      builder.edge("E", random.nextInt(24), random.nextInt(24), (long) random.nextInt(8));
    int[] sources = new int[24];
    for (int i = 0; i < sources.length; i++) sources[i] = i;
    try (InMemoryTables tables = builder.build();
        RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory)) {
      List<String> expected = null;
      for (int batch : new int[] {1, 3, 24}) {
        try (TimeRespectingSearch search =
            search(
                env, tables, 24, increasing(), 3, batches(batch), TimeRespectingSearch.ENTRY_CAP)) {
          List<String> rows = emissions(search, batch, sources);
          if (expected == null) expected = rows;
          assertEquals(expected, rows, "batch " + batch);
        }
      }
      assertTrue(expected.size() > 24, "emissions " + expected.size());
    }
  }

  /**
   * The radix level sort and the heapsort give the same emissions, in the same order, with and
   * without dominance. Hubs of parallel edges put dozens of states on one (node, source) key, so
   * runs of equal keys take both the insertion sort and the heapsort.
   */
  @Test
  void theRadixLevelSortOrdersLikeTheHeapsort() throws Exception {
    java.util.Random random = new java.util.Random(39);
    int nodes = 60;
    var builder = graph(nodes);
    for (int edge = 0; edge < 400; edge++)
      builder.edge("E", random.nextInt(nodes), random.nextInt(nodes), random.nextInt(48) * HOUR);
    for (int hop = 0; hop < 3; hop++)
      for (int edge = 0; edge < 24; edge++)
        builder.edge("E", hop, hop + 1, (long) (hop * 30 + random.nextInt(30)) * HOUR);
    int[] sources = new int[nodes];
    for (int i = 0; i < sources.length; i++) sources[i] = i;
    Condition window =
        new Condition(
            Values.TIMESTAMP, false, Comparison.GREATER, null, hours(Comparison.LESS, 40));
    long radixLevels = 0;
    try (InMemoryTables tables = builder.build();
        RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory)) {
      for (boolean dominance : new boolean[] {false, true}) {
        TimeRespectingSearch.Mode mode =
            new TimeRespectingSearch.Mode(
                1,
                dominance
                    ? TimeRespectingSearch.ResultForm.DISTINCT_ENDPOINTS
                    : TimeRespectingSearch.ResultForm.WALKS,
                dominance,
                16);
        List<String> heap;
        try (TimeRespectingSearch search =
            search(
                env,
                tables,
                nodes,
                window,
                4,
                mode,
                TimeRespectingSearch.ENTRY_CAP,
                Integer.MAX_VALUE,
                RelDirection.FWD)) {
          heap = emissions(search, 16, sources);
        }
        try (TimeRespectingSearch search =
            search(
                env,
                tables,
                nodes,
                window,
                4,
                mode,
                TimeRespectingSearch.ENTRY_CAP,
                2,
                RelDirection.FWD)) {
          assertEquals(heap, emissions(search, 16, sources), "dominance " + dominance);
          radixLevels += search.levels();
        }
        assertTrue(heap.size() > 1_000, "emissions " + heap.size());
      }
    }
    assertTrue(radixLevels > 0, "levels");
  }

  @Test
  void aBatchPastTheEntryCapHalvesTheNextOne() throws Exception {
    // Source 0 reaches 1..6 at level 1: six entries, past a cap of four.
    var builder = graph(8);
    for (int target = 1; target <= 6; target++) builder.edge("E", 0, target, (long) target);
    try (InMemoryTables tables = builder.build();
        RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory);
        TimeRespectingSearch search = search(env, tables, 8, increasing(), 2, batches(8), 4)) {
      assertEquals(6, emissions(search, 2, 0, 7).size());
      assertEquals(1, search.nextBatchSize(2, 8));
      assertEquals(1, search.batchSplits());
      assertEquals(1, search.nextBatchSize(1, 8), "one source cannot split");
      emissions(search, 2, 7);
      assertEquals(2, search.nextBatchSize(2, 8), "between a quarter of the cap and the cap");
    }
  }

  // Dominance.

  private static IntervalBound hours(Comparison comparison, long hours) {
    return new IntervalBound(comparison, 0, hours * HOUR);
  }

  @Test
  void everyConjunctGivesItsPreferenceDirection() {
    TimeRespectingSearch.Preference low = TimeRespectingSearch.Preference.LOW;
    TimeRespectingSearch.Preference high = TimeRespectingSearch.Preference.HIGH;
    TimeRespectingSearch.Preference free = TimeRespectingSearch.Preference.FREE;
    TimeRespectingSearch.Preference equal = TimeRespectingSearch.Preference.EQUAL;
    Object[][] rows = {
      // order, gap, window, reversed -> first, last
      {Comparison.GREATER, null, null, false, free, low},
      {Comparison.GREATER_EQUALS, null, null, false, free, low},
      {Comparison.LESS, null, null, false, free, high},
      {Comparison.LESS_EQUALS, null, null, false, free, high},
      {null, hours(Comparison.LESS, 2), null, false, free, high},
      {null, hours(Comparison.GREATER_EQUALS, 2), null, false, free, low},
      {null, null, hours(Comparison.LESS, 24), false, high, low},
      {null, null, hours(Comparison.GREATER, 1), false, low, high},
      {Comparison.GREATER, null, hours(Comparison.LESS, 24), false, high, low},
      {Comparison.GREATER, hours(Comparison.LESS_EQUALS, 3), null, false, free, equal},
      {Comparison.LESS, null, hours(Comparison.LESS, 24), false, high, equal},
      {Comparison.GREATER, null, hours(Comparison.LESS, 24), true, low, high},
      {Comparison.LESS, null, null, true, free, low},
    };
    for (Object[] row : rows) {
      IntervalBound gap = (IntervalBound) row[1];
      IntervalBound window = (IntervalBound) row[2];
      Condition condition =
          new Condition(
              gap != null || window != null ? Values.TIMESTAMP : Values.INTEGER,
              (Boolean) row[3],
              (Comparison) row[0],
              gap,
              window);
      assertEquals(row[4], TimeRespectingSearch.firstPreference(condition), condition.toString());
      assertEquals(row[5], TimeRespectingSearch.lastPreference(condition), condition.toString());
    }
  }

  private static TimeRespectingSearch.Mode endpoints(boolean dominance) {
    return new TimeRespectingSearch.Mode(
        2, TimeRespectingSearch.ResultForm.DISTINCT_ENDPOINTS, dominance, 1);
  }

  @Test
  void aWindowStateWithALaterFirstAndAnEarlierLastDominates() throws Exception {
    // 0 -(10h)-> 1 -(20h)-> 3 and 0 -(12h)-> 2 -(18h)-> 3: states (10h, 20h) and (12h, 18h) at 3.
    try (InMemoryTables tables =
            graph(4)
                .edge("E", 0, 1, 10 * HOUR)
                .edge("E", 1, 3, 20 * HOUR)
                .edge("E", 0, 2, 12 * HOUR)
                .edge("E", 2, 3, 18 * HOUR)
                .build();
        RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory)) {
      Condition condition =
          new Condition(
              Values.TIMESTAMP, false, Comparison.GREATER, null, hours(Comparison.LESS, 24));
      try (TimeRespectingSearch search =
          search(env, tables, 4, condition, 2, endpoints(true), TimeRespectingSearch.ENTRY_CAP)) {
        assertEquals(List.of("0:2:3*1"), emissions(search, 1, 0));
        assertEquals(1, search.dominatedEntries());
      }
      try (TimeRespectingSearch search =
          search(env, tables, 4, condition, 2, endpoints(false), TimeRespectingSearch.ENTRY_CAP)) {
        assertEquals(List.of("0:2:3*1", "0:2:3*1"), emissions(search, 1, 0));
        assertEquals(0, search.dominatedEntries());
      }
    }
  }

  @Test
  void conflictingPreferencesNeedEqualValues() throws Exception {
    // Increasing with gap <= 3h: lasts 18h and 20h with equal firsts at node 3 are incomparable.
    try (InMemoryTables tables =
            graph(4)
                .edge("E", 0, 1, 17 * HOUR)
                .edge("E", 1, 3, 20 * HOUR)
                .edge("E", 0, 2, 17 * HOUR)
                .edge("E", 2, 3, 18 * HOUR)
                .build();
        RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory);
        TimeRespectingSearch search =
            search(
                env,
                tables,
                4,
                new Condition(
                    Values.TIMESTAMP,
                    false,
                    Comparison.GREATER,
                    hours(Comparison.LESS_EQUALS, 3),
                    null),
                2,
                endpoints(true),
                TimeRespectingSearch.ENTRY_CAP)) {
      assertEquals(List.of("0:2:3*1", "0:2:3*1"), emissions(search, 1, 0));
      assertEquals(0, search.dominatedEntries());
    }
  }

  @Test
  void dominanceKeepsTheEmittedEndpointsOfRandomGraphs() throws Exception {
    java.util.Random random = new java.util.Random(1502);
    var builder = graph(20);
    for (int edge = 0; edge < 160; edge++)
      builder.edge("E", random.nextInt(20), random.nextInt(20), random.nextInt(12) * HOUR);
    int[] sources = new int[20];
    for (int i = 0; i < sources.length; i++) sources[i] = i;
    Condition[] conditions = {
      new Condition(Values.TIMESTAMP, false, Comparison.GREATER, null, hours(Comparison.LESS, 5)),
      new Condition(
          Values.TIMESTAMP, false, Comparison.GREATER_EQUALS, hours(Comparison.LESS, 3), null),
      new Condition(Values.TIMESTAMP, false, Comparison.LESS, null, hours(Comparison.GREATER, -4)),
      new Condition(
          Values.TIMESTAMP, true, Comparison.GREATER, null, hours(Comparison.LESS_EQUALS, 6)),
      new Condition(Values.TIMESTAMP, false, null, null, hours(Comparison.LESS, 2)),
    };
    long dominatedTotal = 0;
    try (InMemoryTables tables = builder.build();
        RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory)) {
      for (Condition condition : conditions) {
        java.util.Set<String> expected;
        try (TimeRespectingSearch search =
            search(
                env,
                tables,
                20,
                condition,
                4,
                new TimeRespectingSearch.Mode(
                    2, TimeRespectingSearch.ResultForm.DISTINCT_ENDPOINTS, false, 7),
                TimeRespectingSearch.ENTRY_CAP)) {
          expected = new java.util.TreeSet<>(emissions(search, 7, sources));
        }
        try (TimeRespectingSearch search =
            search(
                env,
                tables,
                20,
                condition,
                4,
                new TimeRespectingSearch.Mode(
                    2, TimeRespectingSearch.ResultForm.DISTINCT_ENDPOINTS, true, 7),
                TimeRespectingSearch.ENTRY_CAP)) {
          assertEquals(
              expected,
              new java.util.TreeSet<>(emissions(search, 7, sources)),
              condition.toString());
          dominatedTotal += search.dominatedEntries();
        }
      }
    }
    assertTrue(dominatedTotal > 0, "dominated entries");
  }

  // Ordered steps.

  /**
   * Increasing values near {@code Long.MAX_VALUE} and decreasing ones near {@code Long.MIN_VALUE}:
   * the per-node ranges saturate instead of wrapping, and a step reads only the hub edges that can
   * pass. Hubs of 100 edges are long and sparse enough for the window to narrow them.
   */
  @Test
  void orderedStepRangesSaturateAtTheLongExtremes() throws Exception {
    var builder = graph(8);
    builder.edge("E", 0, 1, Long.MAX_VALUE - 3);
    builder.edge("E", 4, 5, Long.MIN_VALUE + 3);
    for (int i = 0; i < 100; i++) {
      builder.edge("E", 1, 2, Long.MAX_VALUE - i);
      builder.edge("E", 5, 6, Long.MIN_VALUE + i);
    }
    Condition up =
        new Condition(
            Values.TIMESTAMP, false, Comparison.GREATER, hours(Comparison.LESS_EQUALS, 1), null);
    Condition down = new Condition(Values.INTEGER, false, Comparison.LESS, null, null);
    try (InMemoryTables tables = builder.build();
        RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory);
        TemporalAdjacencyStore store = new TemporalAdjacencyStore(env.governor, env.scope, true)) {
      for (Object[] run : new Object[][] {{up, 0}, {down, 4}}) {
        long[] scanned = new long[2];
        List<List<String>> rows = new ArrayList<>();
        for (int ordered = 0; ordered < 2; ordered++) {
          try (TimeRespectingSearch search =
              new TimeRespectingSearch(
                  topology(tables, 8, RelDirection.FWD),
                  (Condition) run[0],
                  new int[] {1},
                  2,
                  batches(1),
                  ordered == 1 ? new TimeRespectingSearch.OrderedSteps(store, () -> {}) : null,
                  env.snapshot,
                  env.governor,
                  env.scope,
                  TestVectorCapacity.rows(),
                  null)) {
            rows.add(emissions(search, 1, (Integer) run[1]));
            scanned[ordered] = search.edgesScanned();
            if (ordered == 1) assertEquals("REBUILT", search.adjacencyAccessPath());
          }
        }
        assertEquals(rows.get(0), rows.get(1));
        // Level 2 passes the three hub edges beyond the first value: x - 2, x - 1 and x.
        assertEquals(4, rows.get(1).size(), rows.get(1).toString());
        assertEquals(101, scanned[0]);
        assertEquals(4, scanned[1]);
      }
    }
  }

  /**
   * One source run over hops of {@code width} parallel edges with increasing values: about {@code
   * width^2} entries at level 2. The per-run heap is the same for 8 and 32 edges per hop, so the
   * search allocates nothing per entry or edge.
   */
  @Tag("allocation")
  @Test
  void aWarmRunAllocatesNothingPerEntry() throws Exception {
    long[] bytes = new long[2];
    int[] widths = {8, 32};
    for (int w = 0; w < widths.length; w++) {
      int width = widths[w];
      var builder = graph(4);
      for (int hop = 0; hop < 3; hop++)
        for (int edge = 0; edge < width; edge++)
          builder.edge("E", hop, hop + 1, (long) (hop * 1000 + edge));
      try (InMemoryTables tables = builder.build();
          RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory);
          // A window reads the first value, so states differ in (first, last): width^2 entries.
          TimeRespectingSearch search =
              search(
                  env,
                  tables,
                  4,
                  new Condition(
                      Values.TIMESTAMP,
                      false,
                      Comparison.GREATER,
                      null,
                      hours(Comparison.LESS, 1_000)),
                  3,
                  RelDirection.FWD)) {
        Runnable run =
            () -> {
              search.start(0, 0);
              while (search.advance(() -> false)) {}
              search.finishBatch();
            };
        run.run();
        assertTrue(search.frontierEntries() >= (long) width * width, "entries");
        bytes[w] = AllocationBudget.bytesPerIteration(200, 100, run);
      }
    }
    AllocationBudget.assertRowCountIndependent(
        "time-respecting run", bytes[0], bytes[1], AllocationBudget.OBJECT_BYTES);
  }
}
