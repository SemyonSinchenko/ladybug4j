package io.github.semyonsinchenko.ladybug4j.graph;

import static io.github.semyonsinchenko.ladybug4j.graph.RecursiveTestSupport.enumerate;
import static io.github.semyonsinchenko.ladybug4j.graph.RecursiveTestSupport.graph;
import static io.github.semyonsinchenko.ladybug4j.graph.RecursiveTestSupport.policy;
import static io.github.semyonsinchenko.ladybug4j.graph.RecursiveTestSupport.topology;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import io.github.semyonsinchenko.ladybug4j.storage.SemiMask;
import io.github.semyonsinchenko.ladybug4j.storage.TestSemiMasks;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Change 114: path enumeration with path elements reports, for the same paths in the same order as
 * enumeration without them, the intermediate node IDs and relationship IDs in source-to-destination
 * order, across resumed batches, under every semantic and mask, without per-path allocation.
 */
class PathElementsTest {
  @TempDir java.nio.file.Path directory;

  private static final VectorLayout ID_LIST =
      VectorLayout.list(VectorLayout.internalId(false), true);

  /** One enumerated path: destination offset, length, node offsets, relationship offsets. */
  private record Path(long destination, long length, List<Long> nodes, List<Long> rels) {
    @Override
    public String toString() {
      return "(" + destination + ", " + length + ", " + nodes + ", " + rels + ")";
    }
  }

  private static List<Long> offsets(VectorView lists, int row) {
    List<Long> out = new ArrayList<>();
    VectorView ids = lists.child(0);
    for (int i = lists.listStart(row); i < lists.listEnd(row); i++) out.add(ids.offsetAt(i));
    return out;
  }

  private static List<Path> elements(
      RecursiveTestSupport.Env env,
      FrontierRuntime runtime,
      int lowerBound,
      PathSemantic semantic,
      SemiMask[] pathNodeMask,
      SemiMask[] outputNodeMask,
      int capacity) {
    List<Path> paths = new ArrayList<>();
    try (DataChunk output =
        env.chunk(
            capacity,
            VectorLayout.internalId(false),
            VectorLayout.fixedWidth(8, false),
            ID_LIST,
            ID_LIST)) {
      PathEnumerator enumerator = runtime.pathEnumerator();
      enumerator.reset(lowerBound, semantic, pathNodeMask, outputNodeMask, 1L << 40);
      int count;
      while ((count =
              enumerator.fill(
                  output.vector(0),
                  output.vector(1),
                  output.vector(2),
                  output.vector(3),
                  () -> false))
          > 0) {
        VectorView nodes = output.vector(2).view();
        VectorView rels = output.vector(3).view();
        for (int i = 0; i < count; i++) {
          paths.add(
              new Path(
                  output.vector(0).offsetAt(i),
                  output.vector(1).getLong(i),
                  offsets(nodes, i),
                  offsets(rels, i)));
        }
      }
    }
    return paths;
  }

  @Test
  void pathElementsFollowSourceToDestinationOrder() throws Exception {
    // Edges a = 0 -> 1, b = 1 -> 2, c = 2 -> 1, with relationship offsets 0, 1, 2.
    try (InMemoryTables tables =
            graph(3).edge("E", 0, 1, 1L).edge("E", 1, 2, 1L).edge("E", 2, 1, 1L).build();
        RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory);
        DataChunk source = env.sources(false, 0, 0);
        RecursiveTestSupport.Executor executor = new RecursiveTestSupport.Executor(1);
        FrontierRuntime runtime =
            env.runtime(
                topology(tables, 3), policy(Activation.WALK, false, true, 3, 1000), 1, null)) {
      runtime.run(source, executor, () -> false, (level, view) -> true);
      List<String> paths =
          elements(env, runtime, 1, PathSemantic.WALK, null, null, 16).stream()
              .map(Path::toString)
              .sorted()
              .toList();
      assertEquals(
          List.of("(1, 1, [], [0])", "(1, 3, [1, 2], [0, 1, 2])", "(2, 2, [1], [0, 1])"), paths);
      try (DataChunk output =
          env.chunk(
              16,
              VectorLayout.internalId(false),
              VectorLayout.fixedWidth(8, false),
              ID_LIST,
              ID_LIST)) {
        PathEnumerator enumerator = runtime.pathEnumerator();
        enumerator.reset(3, PathSemantic.WALK, null, null, 1L << 40);
        assertEquals(
            1,
            enumerator.fill(
                output.vector(0),
                output.vector(1),
                output.vector(2),
                output.vector(3),
                true,
                () -> false));
        // The length-3 walk 0 -> 1 -> 2 -> 1 reported destination to source.
        assertEquals(List.of(2L, 1L), offsets(output.vector(2).view(), 0));
        assertEquals(List.of(2L, 1L, 0L), offsets(output.vector(3).view(), 0));
      }
      List<String> withZero =
          elements(env, runtime, 0, PathSemantic.WALK, null, null, 16).stream()
              .map(Path::toString)
              .toList();
      assertEquals("(0, 0, [], [])", withZero.getFirst());
      assertEquals(4, withZero.size());
    }
  }

  /**
   * The acyclic rule never compares the last two nodes: on the two-cycle 0 -> 1 -> 0, ACYCLIC keeps
   * 0 -> 1 -> 0 and 0 -> 1 -> 0 -> 1, as native's {@code path-likes-acyclic} capture does, while
   * TRAIL drops the length-3 walk that repeats relationship 0.
   */
  @Test
  void acyclicPathsMayRepeatTheirLastNode() throws Exception {
    try (InMemoryTables tables = graph(2).edge("E", 0, 1, 1L).edge("E", 1, 0, 1L).build();
        RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory);
        DataChunk source = env.sources(false, 0, 0);
        RecursiveTestSupport.Executor executor = new RecursiveTestSupport.Executor(1);
        FrontierRuntime runtime =
            env.runtime(
                topology(tables, 2), policy(Activation.WALK, false, true, 3, 1000), 1, null)) {
      runtime.run(source, executor, () -> false, (level, view) -> true);
      assertEquals(
          List.of("(0, 2, [1], [0, 1])", "(1, 1, [], [0])", "(1, 3, [1, 0], [0, 1, 0])"),
          elements(env, runtime, 1, PathSemantic.ACYCLIC, null, null, 16).stream()
              .map(Path::toString)
              .sorted()
              .toList());
      assertEquals(
          List.of("(0, 2, [1], [0, 1])", "(1, 1, [], [0])"),
          elements(env, runtime, 1, PathSemantic.TRAIL, null, null, 16).stream()
              .map(Path::toString)
              .sorted()
              .toList());
    }
  }

  /** The plain-Java reference: every walk of length {@code hops} with its elements. */
  private static void reference(
      List<int[]> edges, int depth, int hops, int[] nodes, int[] rels, List<String> out) {
    if (depth == hops) {
      List<Long> intermediates = new ArrayList<>();
      for (int i = 1; i < hops; i++) intermediates.add((long) nodes[i]);
      List<Long> relationships = new ArrayList<>();
      for (int i = 0; i < hops; i++) relationships.add((long) rels[i]);
      out.add(new Path(nodes[hops], hops, intermediates, relationships).toString());
      return;
    }
    for (int e = 0; e < edges.size(); e++) {
      if (edges.get(e)[0] != nodes[depth]) continue;
      nodes[depth + 1] = edges.get(e)[1];
      rels[depth] = e;
      reference(edges, depth + 1, hops, nodes, rels, out);
    }
  }

  @Tag("allocation")
  @Test
  void resumedEnumerationWithPathElements() throws Exception {
    int hops = 4;
    var builder = graph(hops + 1);
    List<int[]> edges = new ArrayList<>();
    for (int hop = 0; hop < hops; hop++)
      for (int edge = 0; edge < 10; edge++) {
        builder.edge("E", hop, hop + 1, 1L);
        edges.add(new int[] {hop, hop + 1});
      }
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
      List<String> batched =
          elements(env, runtime, hops, PathSemantic.WALK, null, null, 2048).stream()
              .map(Path::toString)
              .toList();
      List<String> single =
          elements(env, runtime, hops, PathSemantic.WALK, null, null, 16384).stream()
              .map(Path::toString)
              .toList();
      assertEquals(10000, batched.size());
      assertEquals(single, batched);
      List<String> expected = new ArrayList<>();
      reference(edges, 0, hops, new int[hops + 1], new int[hops], expected);
      assertEquals(expected.stream().sorted().toList(), batched.stream().sorted().toList());
      try (DataChunk output =
          env.chunk(
              2048,
              VectorLayout.internalId(false),
              VectorLayout.fixedWidth(8, false),
              ID_LIST,
              ID_LIST)) {
        PathEnumerator enumerator = runtime.pathEnumerator();
        ValueVector nodes = output.vector(2);
        ValueVector rels = output.vector(3);
        enumerator.reset(hops, PathSemantic.WALK, null, null, 1L << 40);
        enumerator.fill(output.vector(0), output.vector(1), nodes, rels, () -> false);
        int nodeCapacity = nodes.child(0).capacity();
        int relCapacity = rels.child(0).capacity();
        long allocated =
            AllocationBudget.bytesPerIteration(
                50,
                20,
                () -> {
                  enumerator.reset(hops, PathSemantic.WALK, null, null, 1L << 40);
                  enumerator.fill(output.vector(0), output.vector(1), nodes, rels, () -> false);
                });
        assertTrue(allocated <= 1024, "enumeration allocated " + allocated + " bytes per batch");
        assertEquals(nodeCapacity, nodes.child(0).capacity(), "element vectors are reused");
        assertEquals(relCapacity, rels.child(0).capacity(), "element vectors are reused");
      }
    }
  }

  @Test
  void elementsFollowTheSemanticAndTheMasks() throws Exception {
    Random random = new Random(114);
    int nodes = 7;
    var builder = graph(nodes);
    for (int e = 0; e < 18; e++)
      builder.edge("E", random.nextInt(nodes), random.nextInt(nodes), 1L);
    try (InMemoryTables tables = builder.build();
        RecursiveTestSupport.Env env = new RecursiveTestSupport.Env(directory);
        DataChunk source = env.sources(false, 0, 0);
        RecursiveTestSupport.Executor executor = new RecursiveTestSupport.Executor(1);
        FrontierRuntime runtime =
            env.runtime(
                topology(tables, nodes), policy(Activation.WALK, false, true, 4, 1000), 1, null)) {
      runtime.run(source, executor, () -> false, (level, view) -> true);
      SemiMask pathMask = TestSemiMasks.create(nodes);
      SemiMask outputMask = TestSemiMasks.create(nodes);
      for (int n = 0; n < nodes; n++) {
        if (n != 3) pathMask.mask(n);
        if (n % 2 == 0) outputMask.mask(n);
      }
      for (PathSemantic semantic : List.of(PathSemantic.TRAIL, PathSemantic.ACYCLIC)) {
        for (SemiMask[][] masks :
            List.of(new SemiMask[][] {null, null}, new SemiMask[][] {{pathMask}, {outputMask}})) {
          List<long[]> plain =
              enumerate(env, runtime, 1, semantic, masks[0], masks[1], 1L << 40, 64);
          List<Path> withElements = elements(env, runtime, 1, semantic, masks[0], masks[1], 64);
          assertEquals(plain.size(), withElements.size(), semantic.toString());
          assertTrue(!plain.isEmpty(), "the seeded graph has paths");
          for (int i = 0; i < plain.size(); i++) {
            Path path = withElements.get(i);
            assertEquals(plain.get(i)[1], path.destination(), semantic + " row " + i);
            assertEquals(plain.get(i)[2], path.length(), semantic + " row " + i);
            assertEquals(path.length(), path.rels().size());
            assertEquals(Math.max(0, path.length() - 1), path.nodes().size());
            if (semantic == PathSemantic.TRAIL) {
              assertEquals(path.rels().size(), new HashSet<>(path.rels()).size(), path.toString());
            } else {
              // The acyclic rule: no two of v0 ... v(L-2) are equal; v(L-1) is never compared.
              Set<Long> seen = new HashSet<>();
              seen.add(0L);
              for (int k = 0; k < path.nodes().size() - 1; k++) {
                assertTrue(seen.add(path.nodes().get(k)), path.toString());
              }
            }
            if (masks[0] != null) {
              assertTrue(!path.nodes().contains(3L), path.toString());
              assertEquals(0, path.destination() % 2, path.toString());
            }
          }
        }
      }
    }
  }
}
