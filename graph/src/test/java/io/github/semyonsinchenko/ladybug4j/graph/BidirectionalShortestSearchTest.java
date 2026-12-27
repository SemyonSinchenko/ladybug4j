package io.github.semyonsinchenko.ladybug4j.graph;

import static io.github.semyonsinchenko.ladybug4j.graph.RecursiveTestSupport.graph;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The bidirectional search against a brute-force reference: for every ordered pair of a seeded
 * multigraph with parallel edges, self-loops and unreachable nodes, {@code allPaths} returns
 * exactly the fewest-hop simple paths within the bound (node and relationship sequences), and one
 * path otherwise.
 */
class BidirectionalShortestSearchTest {

  @TempDir Path directory;

  private static final VectorLayout ID_LIST =
      VectorLayout.list(VectorLayout.internalId(false), true);

  private static int[][] edges(long seed, int nodes, int count) {
    Random random = new Random(seed);
    int[][] edges = new int[count][];
    for (int e = 0; e < count; e++) {
      // Nodes nodes-2 and nodes-1 keep no edges: unreachable in both directions.
      edges[e] = new int[] {random.nextInt(nodes - 2), random.nextInt(nodes - 2)};
    }
    // A parallel edge and a self-loop for sure.
    edges[1] = edges[0].clone();
    edges[2] = new int[] {edges[0][0], edges[0][0]};
    return edges;
  }

  private static InMemoryTables tables(int nodes, int[][] edges) {
    InMemoryTables.Builder builder = graph(nodes);
    for (int[] edge : edges) builder.edge("E", edge[0], edge[1], 1L);
    return builder.build();
  }

  private static RecursiveGraph topology(InMemoryTables tables, int nodes, boolean undirected) {
    return new RecursiveGraph(
        List.of(new RecursiveGraph.NodeExtent(0, nodes - 1)),
        List.of(
            new RecursiveGraph.RelStep(
                tables.relTable("E"),
                undirected
                    ? List.of(RelDirection.FWD, RelDirection.BWD)
                    : List.of(RelDirection.FWD),
                0,
                0,
                List.of(0, 1))));
  }

  /** Every fewest-hop simple path from source to target within maxLevel: "nodes|rels". */
  private static List<String> reference(
      int[][] edges, int source, int target, int maxLevel, boolean undirected) {
    for (int length = 1; length <= maxLevel; length++) {
      List<String> paths = new ArrayList<>();
      List<Integer> nodes = new ArrayList<>(List.of(source));
      walk(edges, nodes, new ArrayList<>(), target, length, undirected, paths);
      if (!paths.isEmpty()) {
        paths.sort(null);
        return paths;
      }
    }
    return List.of();
  }

  private static void walk(
      int[][] edges,
      List<Integer> nodes,
      List<Integer> rels,
      int target,
      int length,
      boolean undirected,
      List<String> paths) {
    int current = nodes.getLast();
    if (rels.size() == length) {
      if (current == target) {
        paths.add(nodes.subList(1, nodes.size() - 1) + "|" + rels);
      }
      return;
    }
    for (int e = 0; e < edges.length; e++) {
      for (int side = 0; side < (undirected ? 2 : 1); side++) {
        int from = side == 0 ? edges[e][0] : edges[e][1];
        int to = side == 0 ? edges[e][1] : edges[e][0];
        if (from != current || nodes.contains(to)) continue;
        // An undirected self-loop is one edge read twice; neither reading is on a simple path.
        nodes.add(to);
        rels.add(e);
        walk(edges, nodes, rels, target, length, undirected, paths);
        nodes.removeLast();
        rels.removeLast();
      }
    }
  }

  private static List<Long> offsets(VectorView lists, int row) {
    List<Long> out = new ArrayList<>();
    VectorView ids = lists.child(0);
    for (int i = lists.listStart(row); i < lists.listEnd(row); i++) out.add(ids.offsetAt(i));
    return out;
  }

  /** The search's paths of one run, as "nodes|rels" from the source; a small capacity resumes. */
  private static List<String> paths(
      BidirectionalShortestSearch search, DataChunk out, int target, boolean reverse) {
    List<String> paths = new ArrayList<>();
    int count;
    while ((count =
            search.fill(out.vector(0), out.vector(1), out.vector(2), out.vector(3), reverse))
        > 0) {
      VectorView nodes = out.vector(2).view();
      VectorView rels = out.vector(3).view();
      for (int i = 0; i < count; i++) {
        assertEquals(target, out.vector(0).offsetAt(i));
        List<Long> nodeList = new ArrayList<>(offsets(nodes, i));
        List<Long> relList = new ArrayList<>(offsets(rels, i));
        assertEquals(relList.size(), out.vector(1).getLong(i));
        if (reverse) {
          java.util.Collections.reverse(nodeList);
          java.util.Collections.reverse(relList);
        }
        paths.add(nodeList + "|" + relList);
      }
    }
    paths.sort(null);
    return paths;
  }

  private void checkGraph(long seed, int nodes, int edgeCount, boolean undirected)
      throws Exception {
    int[][] edges = edges(seed, nodes, edgeCount);
    try (InMemoryTables tables = tables(nodes, edges);
        RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory)) {
      for (int maxLevel : new int[] {2, 10}) {
        for (boolean allPaths : new boolean[] {true, false}) {
          try (BidirectionalShortestSearch search =
                  new BidirectionalShortestSearch(
                      topology(tables, nodes, undirected),
                      maxLevel,
                      allPaths,
                      env.snapshot,
                      env.governor,
                      env.scope,
                      64,
                      null);
              DataChunk out =
                  env.chunk(
                      3,
                      VectorLayout.internalId(false),
                      VectorLayout.fixedWidth(8, false),
                      ID_LIST,
                      ID_LIST)) {
            for (int source = 0; source < nodes; source++) {
              for (int target = 0; target < nodes; target++) {
                List<String> expected =
                    source == target
                        ? List.of()
                        : reference(edges, source, target, maxLevel, undirected);
                String what =
                    "seed "
                        + seed
                        + (undirected ? " undirected" : " directed")
                        + " max "
                        + maxLevel
                        + (allPaths ? " all " : " one ")
                        + source
                        + "->"
                        + target;
                boolean reverse = ((source + target) & 1) == 1;
                search.run(0, source, 0, target, () -> false);
                List<String> actual = paths(search, out, target, reverse);
                if (allPaths) {
                  assertEquals(expected, actual, what);
                  assertEquals(expected.size(), search.emittedPaths(), what);
                } else {
                  assertEquals(expected.isEmpty() ? 0 : 1, actual.size(), what);
                  if (!actual.isEmpty()) {
                    assertTrue(expected.contains(actual.getFirst()), what + ": " + actual);
                  }
                }
              }
            }
          }
        }
      }
    }
  }

  @Test
  void directedSearchesReturnTheFewestHopPaths() throws Exception {
    for (long seed : new long[] {117, 118, 119}) checkGraph(seed, 18, 40, false);
  }

  @Test
  void undirectedSearchesReturnTheFewestHopPaths() throws Exception {
    for (long seed : new long[] {117, 120}) checkGraph(seed, 16, 24, true);
  }

  /**
   * On a chain the search reaches the middle from both ends: it scans about as many neighbours as
   * the distance, never the whole chain beyond either end.
   */
  @Test
  void aChainIsSearchedFromBothEnds() throws Exception {
    int n = 200;
    InMemoryTables.Builder builder = graph(n);
    for (int i = 0; i + 1 < n; i++) builder.edge("E", i, i + 1, 1L);
    try (InMemoryTables tables = builder.build();
        RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory);
        BidirectionalShortestSearch search =
            new BidirectionalShortestSearch(
                topology(tables, n, true),
                1000,
                true,
                env.snapshot,
                env.governor,
                env.scope,
                64,
                null);
        DataChunk out =
            env.chunk(
                4,
                VectorLayout.internalId(false),
                VectorLayout.fixedWidth(8, false),
                ID_LIST,
                ID_LIST)) {
      search.run(0, 100, 0, 110, () -> false);
      List<String> paths = paths(search, out, 110, false);
      assertEquals(1, paths.size());
      assertEquals(10 + 1, search.levels());
      // Each expanded level scans both neighbours of at most two chain nodes: at most 4 * 10 rows.
      assertTrue(search.edgesScanned() <= 4 * 10, "scanned " + search.edgesScanned());
      search.run(0, 0, 0, 199, () -> false);
      assertEquals(1, paths(search, out, 199, false).size());
      search.run(0, 5, 0, 5, () -> false);
      assertEquals(List.of(), paths(search, out, 5, false));
    }
  }

  /** The upper bound holds: a pair one hop beyond it has no path. */
  @Test
  void theUpperBoundHolds() throws Exception {
    InMemoryTables.Builder builder = graph(6);
    for (int i = 0; i + 1 < 6; i++) builder.edge("E", i, i + 1, 1L);
    try (InMemoryTables tables = builder.build();
        RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory);
        DataChunk out =
            env.chunk(
                4,
                VectorLayout.internalId(false),
                VectorLayout.fixedWidth(8, false),
                ID_LIST,
                ID_LIST)) {
      for (int maxLevel = 1; maxLevel <= 6; maxLevel++) {
        try (BidirectionalShortestSearch search =
            new BidirectionalShortestSearch(
                topology(tables, 6, false),
                maxLevel,
                false,
                env.snapshot,
                env.governor,
                env.scope,
                64,
                null)) {
          search.run(0, 0, 0, 5, () -> false);
          assertEquals(maxLevel >= 5 ? 1 : 0, paths(search, out, 5, false).size(), "" + maxLevel);
        }
      }
    }
  }

  @Test
  @Tag(AllocationBudget.TAG)
  void runsAllocateNoHeapPerEdge() throws Exception {
    long[] perRun = new long[2];
    int[] sizes = {400, 4000};
    for (int s = 0; s < sizes.length; s++) {
      int n = sizes[s];
      InMemoryTables.Builder builder = graph(n);
      // A ladder: two parallel chains with rungs, so every distance has many tied paths' edges.
      int half = n / 2;
      for (int i = 0; i + 1 < half; i++) {
        builder.edge("E", i, i + 1, 1L);
        builder.edge("E", half + i, half + i + 1, 1L);
        builder.edge("E", i, half + i, 1L);
      }
      try (InMemoryTables tables = builder.build();
          RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory);
          BidirectionalShortestSearch search =
              new BidirectionalShortestSearch(
                  topology(tables, n, true),
                  n,
                  false,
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
                  ID_LIST,
                  ID_LIST)) {
        int target = n - 1;
        Runnable run =
            () -> {
              search.run(0, 0, 0, target, () -> false);
              while (search.fill(out.vector(0), out.vector(1), out.vector(2), out.vector(3), false)
                  > 0) {}
            };
        run.run();
        assertTrue(search.edgesScanned() > n / 2, "scanned " + search.edgesScanned());
        perRun[s] = AllocationBudget.bytesPerIteration(200, 50, run);
      }
    }
    AllocationBudget.assertRowCountIndependent(
        "bidirectional run", perRun[0], perRun[1], 4L * AllocationBudget.OBJECT_BYTES);
  }
}
