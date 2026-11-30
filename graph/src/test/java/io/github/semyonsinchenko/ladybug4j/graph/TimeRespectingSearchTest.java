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
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import io.github.semyonsinchenko.ladybug4j.storage.RelDirection;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Change 150, {@code graph/time-respecting-expansion}: the state-carrying search over hand-checked
 * graphs. A level lists (node, multiplicity, emits) entries; values are microseconds.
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
    return new TimeRespectingSearch(
        topology(tables, nodes, direction),
        condition,
        new int[] {1},
        maxLevel,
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

  private static Condition increasing() {
    return new Condition(false, false, Comparison.GREATER, null, null);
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
                    true,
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
                    true,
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
          new Condition(true, false, null, null, new IntervalBound(Comparison.LESS, 0, HOUR));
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
                new Condition(false, true, Comparison.GREATER, null, null),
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
                new Condition(false, true, Comparison.GREATER, null, null),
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
          TimeRespectingSearch search = search(env, tables, 4, increasing(), 3, RelDirection.FWD)) {
        Runnable run =
            () -> {
              search.start(0, 0);
              while (search.advance(() -> false)) {}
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
