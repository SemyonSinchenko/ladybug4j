package io.github.semyonsinchenko.ladybug4j.graph;

import static io.github.semyonsinchenko.ladybug4j.graph.RecursiveTestSupport.graph;
import static io.github.semyonsinchenko.ladybug4j.graph.RecursiveTestSupport.policy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import io.github.semyonsinchenko.ladybug4j.storage.SemiMask;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.TreeSet;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A first-visit run that expands some or every level bottom-up reports the same levels as top-down,
 * and one shortest path per destination of the same length, whose parent records are real edges
 * from the previous level; a run that cannot go bottom-up stays top-down.
 */
class BottomUpLevelsTest {
  @TempDir java.nio.file.Path directory;

  /** One undirected relationship table: both directions, projected with {@code _ID}. */
  private static RecursiveGraph undirected(InMemoryTables tables, int nodes) {
    return new RecursiveGraph(
        List.of(new RecursiveGraph.NodeExtent(0, nodes - 1)),
        List.of(
            new RecursiveGraph.RelStep(
                tables.relTable("E"),
                List.of(RelDirection.FWD, RelDirection.BWD),
                0,
                0,
                List.of(0, 1))));
  }

  private record Graph(String name, int nodes, List<long[]> edges) {}

  private static List<Graph> graphs() {
    List<Graph> graphs = new ArrayList<>();
    Random random = new Random(85);
    List<long[]> edges = new ArrayList<>();
    int n = 400;
    for (int e = 0; e < 1500; e++) {
      long from = random.nextInt(n), to = random.nextInt(n);
      edges.add(new long[] {from, to});
      if (e % 7 == 0) edges.add(new long[] {from, to});
      if (e % 50 == 0) edges.add(new long[] {from, from});
    }
    graphs.add(new Graph("random", n, edges));
    edges = new ArrayList<>();
    n = 3000;
    for (int i = 1; i < n; i++) edges.add(new long[] {0, i});
    for (int i = 1; i + 1 < n; i += 3) edges.add(new long[] {i, i + 1});
    graphs.add(new Graph("hub", n, edges));
    edges = new ArrayList<>();
    n = 120;
    for (int i = 0; i + 1 < 60; i++) edges.add(new long[] {i, i + 1});
    for (int i = 60; i + 1 < n; i++) edges.add(new long[] {i + 1, i});
    edges.add(new long[] {5, 5});
    graphs.add(new Graph("disconnected", n, edges));
    return graphs;
  }

  private record Outcome(
      Map<Integer, List<Long>> levels, TreeSet<String> shortest, long bottomUpLevels) {}

  private Outcome run(
      RecursiveTestSupport.Env env,
      Graph g,
      InMemoryTables tables,
      FrontierRuntime.Direction direction,
      int workers,
      int threshold,
      boolean recordParents,
      SemiMask[] expansion) {
    Map<Integer, List<Long>> levels = new TreeMap<>();
    TreeSet<String> shortest = new TreeSet<>();
    try (DataChunk source = env.sources(false, 0, 0);
        DataChunk ids = env.chunk(64, VectorLayout.internalId(false));
        RecursiveTestSupport.Executor executor = new RecursiveTestSupport.Executor(workers);
        FrontierRuntime runtime =
            env.runtime(
                undirected(tables, g.nodes()),
                policy(Activation.FIRST_VISIT, false, recordParents, 12, threshold),
                workers,
                null)) {
      runtime.chooseDirections(direction);
      runtime.expandOnly(expansion);
      runtime.run(
          source,
          executor,
          () -> false,
          (level, view) -> {
            List<Long> nodes = new ArrayList<>();
            for (int from = 0; from < view.size(); ) {
              int count = view.fill(from, ids.vector(0), null);
              for (int i = 0; i < count; i++) nodes.add(ids.vector(0).offsetAt(i));
              from += count;
            }
            levels.put(level, nodes);
            return true;
          });
      if (recordParents) {
        Map<Long, Integer> levelOf = new TreeMap<>();
        levels.forEach((level, nodes) -> nodes.forEach(node -> levelOf.put(node, level)));
        for (long node = 0; node < g.nodes(); node++) {
          long record = runtime.nodeHead(0, node);
          int records = 0;
          while (record != -1) {
            records++;
            int level = runtime.recordLevel(record);
            long parent = runtime.recordParentOffset(record);
            long[] edge = g.edges().get((int) runtime.recordEdgeOffset(record));
            assertEquals(levelOf.get(node), level, g.name() + ": record level of " + node);
            assertEquals(level - 1, levelOf.get(parent), g.name() + ": parent level of " + node);
            assertTrue(
                (edge[0] == parent && edge[1] == node) || (edge[1] == parent && edge[0] == node),
                g.name() + ": record edge of " + node);
            record = runtime.recordNext(record);
          }
          // Every level of a forced bottom-up run takes one parent per node.
          if (direction == FrontierRuntime.Direction.BOTTOM_UP)
            assertTrue(records <= 1, g.name() + ": records of " + node);
        }
        for (long[] path :
            RecursiveTestSupport.enumerate(
                env, runtime, 1, PathSemantic.WALK, expansion, null, Long.MAX_VALUE, 64)) {
          shortest.add(path[1] + "@" + path[2]);
        }
      }
      return new Outcome(levels, shortest, runtime.bottomUpLevels());
    }
  }

  private static InMemoryTables build(Graph g) {
    var builder = graph(g.nodes());
    for (long[] edge : g.edges()) builder.edge("E", edge[0], edge[1], 1L);
    return builder.build();
  }

  @Test
  void bottomUpLevelsEqualTopDown() throws Exception {
    for (Graph g : graphs()) {
      try (InMemoryTables tables = build(g);
          RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory)) {
        for (boolean recordParents : new boolean[] {false, true})
          for (int threshold : new int[] {0, 1000})
            for (int workers : new int[] {1, 4}) {
              String what = g.name() + " parents=" + recordParents + " threshold=" + threshold;
              Outcome expected =
                  run(
                      env,
                      g,
                      tables,
                      FrontierRuntime.Direction.TOP_DOWN,
                      workers,
                      threshold,
                      recordParents,
                      null);
              assertEquals(0, expected.bottomUpLevels());
              for (FrontierRuntime.Direction direction :
                  new FrontierRuntime.Direction[] {
                    FrontierRuntime.Direction.PER_LEVEL, FrontierRuntime.Direction.BOTTOM_UP
                  }) {
                Outcome actual =
                    run(env, g, tables, direction, workers, threshold, recordParents, null);
                assertEquals(expected.levels(), actual.levels(), what + " " + direction);
                assertEquals(expected.shortest(), actual.shortest(), what + " " + direction);
                if (direction == FrontierRuntime.Direction.BOTTOM_UP)
                  assertTrue(actual.bottomUpLevels() > 0, what);
              }
            }
      }
    }
  }

  @Test
  void perLevelChoiceGoesBottomUpWhenTheLevelHoldsMostEdges() throws Exception {
    Graph hub = graphs().get(1);
    try (InMemoryTables tables = build(hub);
        RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory)) {
      // Level 1 is the hub alone with every node's edge; level 2 holds almost every node, so
      // expanding level 2 top-down reads far more list entries than the few unvisited nodes hold.
      Outcome outcome =
          run(env, hub, tables, FrontierRuntime.Direction.PER_LEVEL, 2, 1000, true, null);
      assertTrue(outcome.bottomUpLevels() > 0);
    }
  }

  @Test
  void expansionMaskHoldsInBothDirections() throws Exception {
    Graph g = graphs().getFirst();
    try (InMemoryTables tables = build(g);
        RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory);
        SemiMask mask = SemiMask.create(g.nodes() - 1, env.governor, env.scope)) {
      for (long node = 0; node < g.nodes(); node += 1) if (node % 3 != 1) mask.mask(node);
      SemiMask[] expansion = {mask};
      Outcome expected =
          run(env, g, tables, FrontierRuntime.Direction.TOP_DOWN, 2, 0, true, expansion);
      Outcome actual =
          run(env, g, tables, FrontierRuntime.Direction.BOTTOM_UP, 2, 0, true, expansion);
      assertEquals(expected.levels(), actual.levels());
      assertEquals(expected.shortest(), actual.shortest());
    }
  }

  @Test
  void oneDirectionRunsStayTopDown() throws Exception {
    Graph g = graphs().getFirst();
    try (InMemoryTables tables = build(g);
        RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory);
        DataChunk source = env.sources(false, 0, 0);
        RecursiveTestSupport.Executor executor = new RecursiveTestSupport.Executor(1);
        FrontierRuntime runtime =
            env.runtime(
                RecursiveTestSupport.topology(tables, g.nodes()),
                policy(Activation.FIRST_VISIT, false, true, 12, 1000),
                1,
                null)) {
      runtime.chooseDirections(FrontierRuntime.Direction.BOTTOM_UP);
      runtime.run(source, executor, () -> false, (level, view) -> true);
      assertEquals(0, runtime.bottomUpLevels());
    }
  }

  @Test
  @Tag(AllocationBudget.TAG)
  void bottomUpRunsAllocateWithinTheRunBudget() throws Exception {
    long[] perRun = new long[2];
    int[] sizes = {600, 6000};
    for (int s = 0; s < sizes.length; s++) {
      int n = sizes[s];
      var builder = graph(n);
      for (int i = 1; i < n; i++) builder.edge("E", 0, i, 1L);
      for (int i = 1; i + 1 < n; i++) builder.edge("E", i, i + 1, 1L);
      try (InMemoryTables tables = builder.build();
          RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory);
          DataChunk source = env.sources(false, 0, 0);
          RecursiveTestSupport.Executor executor = new RecursiveTestSupport.Executor(2);
          FrontierRuntime runtime =
              env.runtime(
                  undirected(tables, n),
                  policy(Activation.FIRST_VISIT, false, true, 6, 0),
                  2,
                  null)) {
        runtime.chooseDirections(FrontierRuntime.Direction.BOTTOM_UP);
        Runnable run = () -> runtime.run(source, executor, () -> false, (level, view) -> true);
        run.run();
        assertTrue(runtime.bottomUpLevels() > 0);
        perRun[s] = AllocationBudget.bytesPerIteration(200, 50, run);
        long jobs = runtime.inlineLevels() + 2L * 2 * runtime.dispatchedLevels();
        long budget = 1024 * (jobs + runtime.levels()) + 4096;
        assertTrue(perRun[s] <= budget, "bottom-up run allocated " + perRun[s] + "; " + budget);
      }
    }
    AllocationBudget.assertRowCountIndependent(
        "bottom-up run", perRun[0], perRun[1], 4L * AllocationBudget.OBJECT_BYTES);
  }
}
