package io.github.semyonsinchenko.ladybug4j.graph;

import static io.github.semyonsinchenko.ladybug4j.graph.RecursiveTestSupport.graph;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import io.github.semyonsinchenko.ladybug4j.storage.RelDirection;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Change 152: the weighted shortest search over a projected {@code ts} weight. */
class WeightedShortestSearchTest {

  @TempDir Path directory;

  private static RecursiveGraph topology(InMemoryTables tables, int nodes) {
    return new RecursiveGraph(
        List.of(new RecursiveGraph.NodeExtent(0, nodes - 1)),
        List.of(
            new RecursiveGraph.RelStep(
                tables.relTable("E"), List.of(RelDirection.FWD), 0, 0, List.of(0, 1, 2))));
  }

  private static final WeightedShortestSearch.StepWeight[] WEIGHT = {
    new WeightedShortestSearch.StepWeight(2, WeightedShortestSearch.WeightType.INT64)
  };

  /** Rows "destination:hops:cost" of a run from node 0. */
  private static List<String> run(
      RecursiveTestSupport.Env env, InMemoryTables tables, int maxLevel, boolean allPaths) {
    List<String> rows = new ArrayList<>();
    try (WeightedShortestSearch search =
            new WeightedShortestSearch(
                topology(tables, 4),
                WEIGHT,
                maxLevel,
                allPaths,
                "WEIGHTED_SP_DESTINATIONS",
                env.snapshot,
                env.governor,
                env.scope,
                64,
                null);
        DataChunk out =
            env.chunk(
                64,
                VectorLayout.internalId(false),
                VectorLayout.fixedWidth(8, false),
                VectorLayout.fixedWidth(8, false))) {
      search.run(0, 0, () -> false);
      int count;
      while ((count = search.fill(out.vector(0), out.vector(1), out.vector(2), null, null, false))
          > 0) {
        for (int i = 0; i < count; i++) {
          rows.add(
              out.vector(0).offsetAt(i)
                  + ":"
                  + out.vector(1).getLong(i)
                  + ":"
                  + out.vector(2).view().getDouble(i));
        }
      }
    }
    rows.sort(null);
    return rows;
  }

  /**
   * "Exact under the hop bound": node 3's cheapest path has three hops of weight 1; within two hops
   * only the direct edge of weight 10 fits.
   */
  @Test
  void theLowestCostWithinTheHopBound() throws Exception {
    try (InMemoryTables tables =
            graph(4)
                .edge("E", 0, 3, 10L)
                .edge("E", 0, 1, 1L)
                .edge("E", 1, 2, 1L)
                .edge("E", 2, 3, 1L)
                .build();
        RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory)) {
      assertEquals(List.of("1:1:1.0", "2:2:2.0", "3:1:10.0"), run(env, tables, 2, false));
      assertEquals(List.of("1:1:1.0", "2:2:2.0", "3:3:3.0"), run(env, tables, 3, false));
      assertEquals(List.of("1:1:1.0", "2:2:2.0", "3:3:3.0"), run(env, tables, 3, true));
    }
  }

  /** Two equal-cost routes and a parallel edge: every tied path under all paths. */
  @Test
  void allPathsKeepsEveryTie() throws Exception {
    try (InMemoryTables tables =
            graph(4)
                .edge("E", 0, 1, 1L)
                .edge("E", 0, 1, 1L)
                .edge("E", 0, 2, 2L)
                .edge("E", 1, 3, 2L)
                .edge("E", 2, 3, 1L)
                .build();
        RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory)) {
      assertEquals(
          List.of("1:1:1.0", "1:1:1.0", "2:1:2.0", "3:2:3.0", "3:2:3.0", "3:2:3.0"),
          run(env, tables, 3, true));
      assertEquals(List.of("1:1:1.0", "2:1:2.0", "3:2:3.0"), run(env, tables, 3, false));
    }
  }

  @Test
  void aNegativeWeightFails() throws Exception {
    try (InMemoryTables tables = graph(4).edge("E", 0, 1, 2L).edge("E", 1, 2, -3L).build();
        RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory)) {
      WeightedShortestSearch.InvalidWeightException failure =
          assertThrows(
              WeightedShortestSearch.InvalidWeightException.class,
              () -> run(env, tables, 3, false));
      assertEquals(
          "Found negative weight -3. This is not a supported weight for WEIGHTED_SP_DESTINATIONS",
          failure.getMessage());
    }
  }
}
