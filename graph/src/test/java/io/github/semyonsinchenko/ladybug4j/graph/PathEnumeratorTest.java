package io.github.semyonsinchenko.ladybug4j.graph;

import static io.github.semyonsinchenko.ladybug4j.graph.RecursiveTestSupport.enumerate;
import static io.github.semyonsinchenko.ladybug4j.graph.RecursiveTestSupport.graph;
import static io.github.semyonsinchenko.ladybug4j.graph.RecursiveTestSupport.policy;
import static io.github.semyonsinchenko.ladybug4j.graph.RecursiveTestSupport.topology;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import io.github.semyonsinchenko.ladybug4j.storage.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.SemiMask;
import io.github.semyonsinchenko.ladybug4j.storage.TestSemiMasks;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PathEnumeratorTest {
  @TempDir java.nio.file.Path directory;

  private static List<long[]> paths(
      RecursiveTestSupport.Env env,
      InMemoryTables tables,
      int nodes,
      long source,
      int maxLevel,
      int lowerBound,
      PathSemantic semantic,
      int workers,
      SemiMask[] pathNodeMask,
      SemiMask[] outputNodeMask)
      throws Exception {
    return paths(
        env,
        topology(tables, nodes),
        source,
        maxLevel,
        lowerBound,
        semantic,
        workers,
        pathNodeMask,
        outputNodeMask);
  }

  private static List<long[]> paths(
      RecursiveTestSupport.Env env,
      RecursiveGraph topology,
      long source,
      int maxLevel,
      int lowerBound,
      PathSemantic semantic,
      int workers,
      SemiMask[] pathNodeMask,
      SemiMask[] outputNodeMask)
      throws Exception {
    try (DataChunk sourceChunk = env.sources(false, 0, source);
        RecursiveTestSupport.Executor executor = new RecursiveTestSupport.Executor(workers);
        FrontierRuntime runtime =
            env.runtime(
                topology, policy(Activation.WALK, false, true, maxLevel, 1000), workers, null)) {
      runtime.run(sourceChunk, executor, () -> false, (level, view) -> true);
      List<long[]> all = new ArrayList<>();
      for (long[] path :
          enumerate(
              env, runtime, lowerBound, semantic, pathNodeMask, outputNodeMask, 1L << 40, 2048)) {
        all.add(new long[] {path[1], path[2]});
      }
      all.sort(RecursiveTestSupport.RECORD_ORDER);
      return all;
    }
  }

  private static Map<String, Long> counts(List<long[]> paths) {
    Map<String, Long> counts = new HashMap<>();
    for (long[] path : paths) counts.merge(path[0] + ":" + path[1], 1L, Long::sum);
    return counts;
  }

  private static List<long[]> reference(
      int nodes,
      List<int[]> edges,
      long source,
      int lowerBound,
      int maxLevel,
      PathSemantic semantic) {
    List<long[]> paths = new ArrayList<>();
    int[] stackNodes = new int[maxLevel + 1];
    int[] stackEdges = new int[maxLevel + 1];
    stackNodes[0] = (int) source;
    walk(edges, 0, lowerBound, maxLevel, semantic, stackNodes, stackEdges, paths);
    return paths;
  }

  private static void walk(
      List<int[]> edges,
      int depth,
      int lowerBound,
      int maxLevel,
      PathSemantic semantic,
      int[] stackNodes,
      int[] stackEdges,
      List<long[]> out) {
    if (depth > 0 && depth >= lowerBound && semanticPasses(depth, semantic, stackNodes, stackEdges))
      out.add(new long[] {stackNodes[depth], depth});
    if (depth == maxLevel) return;
    for (int e = 0; e < edges.size(); e++) {
      int[] edge = edges.get(e);
      if (edge[0] != stackNodes[depth]) continue;
      stackNodes[depth + 1] = edge[1];
      stackEdges[depth] = e;
      walk(edges, depth + 1, lowerBound, maxLevel, semantic, stackNodes, stackEdges, out);
    }
  }

  private static boolean semanticPasses(
      int length, PathSemantic semantic, int[] nodes, int[] edges) {
    if (semantic == PathSemantic.WALK) return true;
    if (semantic == PathSemantic.TRAIL) {
      for (int i = 0; i < length; i++)
        for (int j = i + 1; j < length; j++) if (edges[i] == edges[j]) return false;
      return true;
    }
    // GQL ACYCLIC: v0 ... vL pairwise distinct, the source and the destination included.
    for (int i = 0; i <= length; i++)
      for (int j = i + 1; j <= length; j++) if (nodes[i] == nodes[j]) return false;
    return true;
  }

  @Test
  void walkCount() throws Exception {
    try (InMemoryTables tables = graph(2).edge("E", 0, 1, 1L).edge("E", 1, 0, 1L).build();
        RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory)) {
      List<long[]> paths = paths(env, tables, 2, 0, 3, 1, PathSemantic.WALK, 1, null, null);
      assertEquals(
          List.of("[0, 2]", "[1, 1]", "[1, 3]"), paths.stream().map(Arrays::toString).toList());
    }
  }

  @Test
  void zeroLowerBoundAddsOneLengthZeroPath() throws Exception {
    try (InMemoryTables tables = graph(2).edge("E", 0, 1, 1L).edge("E", 1, 0, 1L).build();
        RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory)) {
      List<long[]> paths = paths(env, tables, 2, 0, 2, 0, PathSemantic.WALK, 1, null, null);
      assertEquals(
          List.of("[0, 0]", "[0, 2]", "[1, 1]"), paths.stream().map(Arrays::toString).toList());
    }
  }

  @Test
  void enumerationEqualsMultiplicityForOneTwoAndEightWorkers() throws Exception {
    int n = 21;
    var builder = graph(n);
    Random random = new Random(112);
    for (int e = 0; e < 110; e++) {
      int from = random.nextInt(n), to = random.nextInt(n);
      builder.edge("E", from, to, 1L);
      if (e % 4 == 0) builder.edge("E", from, to, 1L);
    }
    try (InMemoryTables tables = builder.build();
        RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory);
        DataChunk source = env.sources(true, 0, 0);
        DataChunk plain = env.sources(false, 0, 0)) {
      Map<String, Long> expected = null;
      for (int workers : new int[] {1, 2, 8}) {
        Map<String, Long> multiplicity = new HashMap<>();
        try (RecursiveTestSupport.Executor executor = new RecursiveTestSupport.Executor(workers);
            FrontierRuntime runtime =
                env.runtime(
                    topology(tables, n),
                    policy(Activation.WALK, true, false, 4, 1000),
                    workers,
                    null);
            DataChunk output = env.chunk(2048, VectorLayout.internalId(false))) {
          long[] values = new long[2048];
          runtime.run(
              source,
              executor,
              () -> false,
              (level, view) -> {
                if (level > 0)
                  for (long from = 0; from < view.size(); ) {
                    int count = view.fill((int) from, output.vector(0), values);
                    for (int i = 0; i < count; i++)
                      multiplicity.merge(
                          output.vector(0).offsetAt(i) + ":" + level, values[i], Long::sum);
                    from += count;
                  }
                return true;
              });
        }
        try (RecursiveTestSupport.Executor executor = new RecursiveTestSupport.Executor(workers);
            FrontierRuntime runtime =
                env.runtime(
                    topology(tables, n),
                    policy(Activation.WALK, false, true, 4, 1000),
                    workers,
                    null)) {
          runtime.run(plain, executor, () -> false, (level, view) -> true);
          Map<String, Long> enumerated =
              counts(
                  enumerate(env, runtime, 1, PathSemantic.WALK, null, null, 1L << 40, 2048).stream()
                      .map(path -> new long[] {path[1], path[2]})
                      .toList());
          if (expected == null) expected = enumerated;
          else assertEquals(expected, enumerated);
          assertEquals(multiplicity, enumerated);
        }
      }
    }
  }

  /**
   * Native's test graphs. Native's own tests expect 2 and 24 for the trail runs, and 1 and 54 for
   * the acyclic runs, which keep paths that return to the source; GQL ACYCLIC (change 135.17, D12)
   * keeps none of them, as the plain-Java reference computes.
   */
  @Test
  void trailCountsAsNativeAndGqlAcyclicCounts() throws Exception {
    try (RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory)) {
      try (InMemoryTables twoCycle = graph(2).edge("E", 0, 1, 1L).edge("E", 1, 0, 1L).build()) {
        assertEquals(2, paths(env, twoCycle, 2, 0, 3, 1, PathSemantic.TRAIL, 1, null, null).size());
      }
      List<int[]> threeEdges = List.of(new int[] {0, 1}, new int[] {1, 2}, new int[] {2, 0});
      var threeBuilder = graph(3);
      for (int[] edge : threeEdges) threeBuilder.edge("E", edge[0], edge[1], 1L);
      try (InMemoryTables threeCycle = threeBuilder.build()) {
        assertEquals(0, reference(3, threeEdges, 0, 3, 3, PathSemantic.ACYCLIC).size());
        assertEquals(
            0, paths(env, threeCycle, 3, 0, 3, 3, PathSemantic.ACYCLIC, 1, null, null).size());
        assertEquals(
            List.of("[1, 1]", "[2, 2]"),
            paths(env, threeCycle, 3, 0, 3, 1, PathSemantic.ACYCLIC, 1, null, null).stream()
                .map(Arrays::toString)
                .toList());
      }
      var complete = graph(4);
      List<int[]> completeEdges = new ArrayList<>();
      for (int from = 0; from < 4; from++)
        for (int to = 0; to < 4; to++)
          if (from != to) {
            complete.edge("E", from, to, 1L);
            completeEdges.add(new int[] {from, to});
          }
      try (InMemoryTables knows = complete.build()) {
        assertEquals(24, paths(env, knows, 4, 0, 3, 3, PathSemantic.TRAIL, 1, null, null).size());
        assertEquals(0, reference(4, completeEdges, 0, 4, 4, PathSemantic.ACYCLIC).size());
        assertEquals(0, paths(env, knows, 4, 0, 4, 4, PathSemantic.ACYCLIC, 1, null, null).size());
        assertEquals(6, reference(4, completeEdges, 0, 3, 3, PathSemantic.ACYCLIC).size());
        assertEquals(6, paths(env, knows, 4, 0, 3, 3, PathSemantic.ACYCLIC, 1, null, null).size());
      }
    }
  }

  /**
   * Seeded small multigraphs with cycles, self-loops and parallel edges, forward, backward and both
   * directions, bounds 1..4 and 0..4, one and four workers: every ACYCLIC path equals the
   * reference, which enumerates every walk and keeps those whose nodes are pairwise distinct.
   */
  @Test
  void acyclicSweepMatchesTheReference() throws Exception {
    List<List<RelDirection>> directionSets =
        List.of(
            List.of(RelDirection.FWD),
            List.of(RelDirection.BWD),
            List.of(RelDirection.FWD, RelDirection.BWD));
    try (RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory)) {
      for (int seed = 0; seed < 6; seed++) {
        Random random = new Random(1351712L + seed);
        int n = 4 + random.nextInt(3);
        var builder = graph(n);
        List<int[]> stored = new ArrayList<>();
        for (int e = 0; e < 3 * n; e++) {
          int from = random.nextInt(n);
          int to = random.nextInt(4) == 0 ? from : random.nextInt(n);
          stored.add(new int[] {from, to});
          if (random.nextInt(4) == 0) stored.add(new int[] {from, to});
        }
        for (int[] edge : stored) builder.edge("E", edge[0], edge[1], 1L);
        try (InMemoryTables tables = builder.build()) {
          for (List<RelDirection> directions : directionSets) {
            List<int[]> traversed = new ArrayList<>();
            for (RelDirection direction : directions)
              for (int[] edge : stored)
                traversed.add(direction == RelDirection.FWD ? edge : new int[] {edge[1], edge[0]});
            RecursiveGraph topology =
                new RecursiveGraph(
                    List.of(new RecursiveGraph.NodeExtent(0, n - 1)),
                    List.of(
                        new RecursiveGraph.RelStep(
                            tables.relTable("E"), directions, 0, 0, List.of(0, 1))));
            for (int lowerBound = 0; lowerBound <= 1; lowerBound++)
              for (int upper = 1; upper <= 4; upper++) {
                long source = random.nextInt(n);
                List<long[]> expected =
                    reference(n, traversed, source, lowerBound, upper, PathSemantic.ACYCLIC);
                if (lowerBound == 0) expected.add(new long[] {source, 0});
                expected.sort(RecursiveTestSupport.RECORD_ORDER);
                List<String> expectedText = expected.stream().map(Arrays::toString).toList();
                for (int workers : new int[] {1, 4}) {
                  List<long[]> actual =
                      paths(
                          env,
                          topology,
                          source,
                          upper,
                          lowerBound,
                          PathSemantic.ACYCLIC,
                          workers,
                          null,
                          null);
                  assertEquals(
                      expectedText,
                      actual.stream().map(Arrays::toString).toList(),
                      "seed "
                          + seed
                          + " "
                          + directions
                          + " "
                          + lowerBound
                          + ".."
                          + upper
                          + " workers "
                          + workers);
                }
              }
          }
        }
      }
    }
  }

  @Test
  void acyclicMatchesPlainJavaReference() throws Exception {
    int n = 18;
    var builder = graph(n);
    List<int[]> edges = new ArrayList<>();
    Random random = new Random(113);
    for (int e = 0; e < 70; e++) {
      int from = random.nextInt(n), to = random.nextInt(n);
      if (from == to) continue;
      builder.edge("E", from, to, 1L);
      edges.add(new int[] {from, to});
    }
    try (InMemoryTables tables = builder.build();
        RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory)) {
      List<long[]> expected = reference(n, edges, 0, 1, 5, PathSemantic.ACYCLIC);
      expected.sort(RecursiveTestSupport.RECORD_ORDER);
      List<long[]> actual = paths(env, tables, n, 0, 5, 1, PathSemantic.ACYCLIC, 1, null, null);
      assertEquals(
          expected.stream().map(Arrays::toString).toList(),
          actual.stream().map(Arrays::toString).toList());
    }
  }

  @Test
  void pathNodeMaskCoversIntermediateNodesOnly() throws Exception {
    try (InMemoryTables tables = graph(3).edge("E", 0, 1, 1L).edge("E", 1, 2, 1L).build();
        RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory)) {
      SemiMask mask = TestSemiMasks.create(2);
      mask.mask(0);
      mask.mask(2);
      SemiMask[] pathMask = new SemiMask[] {mask};
      List<long[]> paths = paths(env, tables, 3, 0, 2, 1, PathSemantic.WALK, 1, pathMask, null);
      assertEquals(List.of("[1, 1]"), paths.stream().map(Arrays::toString).toList());
      SemiMask output = TestSemiMasks.create(2);
      output.mask(2);
      List<long[]> masked =
          paths(env, tables, 3, 0, 2, 1, PathSemantic.WALK, 1, null, new SemiMask[] {output});
      assertEquals(List.of("[2, 2]"), masked.stream().map(Arrays::toString).toList());
    }
  }

  @Tag("allocation")
  @Test
  void resumedEnumerationInBatchesOf2048() throws Exception {
    int hops = 4;
    var builder = graph(hops + 1);
    for (int hop = 0; hop < hops; hop++)
      for (int edge = 0; edge < 10; edge++) builder.edge("E", hop, hop + 1, 1L);
    try (InMemoryTables tables = builder.build();
        RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory);
        DataChunk source = env.sources(false, 0, 0);
        RecursiveTestSupport.Executor executor = new RecursiveTestSupport.Executor(1);
        FrontierRuntime runtime =
            env.runtime(
                topology(tables, hops + 1),
                policy(Activation.WALK, false, true, hops, 1000),
                1,
                null)) {
      runtime.run(source, executor, () -> false, (level, view) -> true);
      List<String> batched = new ArrayList<>();
      int[] batchSizes = new int[8];
      int batches = 0;
      try (DataChunk output =
          env.chunk(2048, VectorLayout.internalId(false), VectorLayout.fixedWidth(8, false))) {
        PathEnumerator enumerator = runtime.pathEnumerator();
        enumerator.reset(hops, PathSemantic.WALK, null, null, 1L << 40);
        int count;
        while ((count = enumerator.fill(output.vector(0), output.vector(1), () -> false)) > 0) {
          batchSizes[batches++] = count;
          for (int i = 0; i < count; i++)
            batched.add(output.vector(0).offsetAt(i) + ":" + output.vector(1).getLong(i));
        }
        assertFalse(enumerator.endedAtLimit());
        long elapsed =
            AllocationBudget.bytesPerIteration(
                50,
                20,
                () -> {
                  enumerator.reset(hops, PathSemantic.WALK, null, null, 1L << 40);
                  enumerator.fill(output.vector(0), output.vector(1), () -> false);
                });
        assertTrue(elapsed <= 512, "enumeration allocated " + elapsed + " bytes per batch");
      }
      List<String> single =
          enumerate(env, runtime, hops, PathSemantic.WALK, null, null, 1L << 40, 2048).stream()
              .map(path -> path[1] + ":" + path[2])
              .toList();
      assertEquals(single, batched);
      assertEquals(10000, batched.size());
      assertEquals(5, batches);
      assertEquals(2048, batchSizes[0]);
      assertEquals(1808, batchSizes[4]);
    }
  }

  @Test
  void pathLimitStopsAtFive() throws Exception {
    try (InMemoryTables tables = graph(2).edge("E", 0, 1, 1L).edge("E", 1, 0, 1L).build();
        RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory);
        DataChunk source = env.sources(false, 0, 0);
        RecursiveTestSupport.Executor executor = new RecursiveTestSupport.Executor(1);
        FrontierRuntime runtime =
            env.runtime(
                topology(tables, 2), policy(Activation.WALK, false, true, 8, 1000), 1, null)) {
      runtime.run(source, executor, () -> false, (level, view) -> true);
      try (DataChunk output =
          env.chunk(16, VectorLayout.internalId(false), VectorLayout.fixedWidth(8, false))) {
        PathEnumerator enumerator = runtime.pathEnumerator();
        enumerator.reset(1, PathSemantic.WALK, null, null, 5);
        assertEquals(5, enumerator.fill(output.vector(0), output.vector(1), () -> false));
        assertTrue(enumerator.endedAtLimit());
        assertEquals(0, enumerator.fill(output.vector(0), output.vector(1), () -> false));
      }
    }
  }

  @Test
  void selfLoopAcyclicIsDeterministic() throws Exception {
    try (InMemoryTables tables =
            graph(3).edge("E", 0, 1, 1L).edge("E", 1, 1, 1L).edge("E", 1, 2, 1L).build();
        RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory)) {
      List<int[]> edges = List.of(new int[] {0, 1}, new int[] {1, 1}, new int[] {1, 2});
      List<long[]> expected = reference(3, edges, 0, 1, 4, PathSemantic.ACYCLIC);
      expected.sort(RecursiveTestSupport.RECORD_ORDER);
      List<String> expectedText = expected.stream().map(Arrays::toString).toList();
      // GQL ACYCLIC: a path through the self-loop repeats node 1, so it is never kept.
      assertEquals(List.of("[1, 1]", "[2, 2]"), expectedText);
      for (int workers : new int[] {1, 2, 8})
        for (int repeat = 0; repeat < 5; repeat++) {
          List<long[]> actual =
              paths(env, tables, 3, 0, 4, 1, PathSemantic.ACYCLIC, workers, null, null);
          assertEquals(expectedText, actual.stream().map(Arrays::toString).toList());
        }
    }
  }

  @Test
  void stopIsCheckedOncePerFill() throws Exception {
    try (InMemoryTables tables = graph(2).edge("E", 0, 1, 1L).edge("E", 1, 0, 1L).build();
        RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory);
        DataChunk source = env.sources(false, 0, 0);
        RecursiveTestSupport.Executor executor = new RecursiveTestSupport.Executor(1);
        FrontierRuntime runtime =
            env.runtime(
                topology(tables, 2), policy(Activation.WALK, false, true, 5, 1000), 1, null)) {
      runtime.run(source, executor, () -> false, (level, view) -> true);
      try (DataChunk output =
          env.chunk(16, VectorLayout.internalId(false), VectorLayout.fixedWidth(8, false))) {
        PathEnumerator enumerator = runtime.pathEnumerator();
        enumerator.reset(1, PathSemantic.WALK, null, null, 1L << 40);
        java.util.concurrent.atomic.AtomicInteger checks =
            new java.util.concurrent.atomic.AtomicInteger();
        assertEquals(
            0,
            enumerator.fill(
                output.vector(0),
                output.vector(1),
                () -> {
                  checks.incrementAndGet();
                  return true;
                }));
        assertEquals(1, checks.get());
        assertTrue(
            enumerator.fill(
                    output.vector(0),
                    output.vector(1),
                    () -> {
                      checks.incrementAndGet();
                      return false;
                    })
                > 0);
        assertEquals(2, checks.get());
      }
    }
  }

  @Test
  void sparseToDenseSwitchEnumeratesAcrossBuffers() throws Exception {
    int nodes = 5001;
    try (InMemoryTables tables = graph(nodes).edge("E", 5000, 5000, 1L).build();
        RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory);
        DataChunk source = env.sources(false, 0, 5000);
        RecursiveTestSupport.Executor executor = new RecursiveTestSupport.Executor(2);
        FrontierRuntime runtime =
            env.runtime(
                topology(tables, nodes), policy(Activation.WALK, false, true, 3, 1), 2, null)) {
      runtime.run(source, executor, () -> false, (level, view) -> true);
      List<long[]> enumerated =
          enumerate(env, runtime, 1, PathSemantic.WALK, null, null, 1L << 40, 2048);
      assertEquals(
          List.of("[5000, 1]", "[5000, 2]", "[5000, 3]"),
          enumerated.stream()
              .map(path -> new long[] {path[1], path[2]})
              .sorted(RecursiveTestSupport.RECORD_ORDER)
              .map(Arrays::toString)
              .toList());
    }
  }
}
