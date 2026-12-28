package io.github.semyonsinchenko.ladybug4j.processor;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static io.github.semyonsinchenko.ladybug4j.processor.TestPlans.call;
import static io.github.semyonsinchenko.ladybug4j.processor.TestPlans.literal;
import static io.github.semyonsinchenko.ladybug4j.processor.TestPlans.ref;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription;
import io.github.semyonsinchenko.ladybug4j.graph.PathSemantic;
import io.github.semyonsinchenko.ladybug4j.graph.RecursiveGraph;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SemiMaskTargetType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.WalkRows;
import io.github.semyonsinchenko.ladybug4j.processor.accumulate.FactorizedTableScan;
import io.github.semyonsinchenko.ladybug4j.processor.join.SemiMasker;
import io.github.semyonsinchenko.ladybug4j.processor.recursive.RecursiveExtend;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultCollector;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeTableSource;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/**
 * The production recursive extend over in-memory tables, against a plain-Java DFS reference: the
 * two emission modes, bounds including 0 and 30, cycles and self-loops, parallel edges, deleted
 * sources, the three masks, predicates, the limit, the empty pattern and the profile.
 */
class RecursiveExtendTest {

  private static final List<VectorLayout> LAYOUTS =
      List.of(
          VectorLayout.internalId(false),
          VectorLayout.internalId(false),
          VectorLayout.fixedWidth(8, false));
  private static final List<String> NAMES = List.of("a._ID", "b._ID", "r._LENGTH");

  /** The stored columns of a weighted walk extend: the output columns and the walk count. */
  private static final List<VectorLayout> WEIGHTED_LAYOUTS = weightedLayouts();

  private static final List<String> WEIGHTED_NAMES =
      List.of("a._ID", "b._ID", "r._LENGTH", "_WALKS");

  private static List<VectorLayout> weightedLayouts() {
    List<VectorLayout> layouts = new ArrayList<>(LAYOUTS);
    layouts.add(VectorLayout.fixedWidth(8, false));
    return List.copyOf(layouts);
  }

  // -------------------------------------------------------------------------------------------
  // The independent reference: a DFS over the in-memory edge list.

  private record Edge(int index, long from, long to, Long weight) {}

  private static List<long[]> reference(
      int nodes,
      List<Edge> edges,
      long source,
      int lowerBound,
      int maxLevel,
      PathSemantic semantic) {
    List<long[]> paths = new ArrayList<>();
    if (lowerBound == 0) paths.add(new long[] {source, source, 0});
    walk(
        edges,
        new long[maxLevel + 1],
        new int[maxLevel + 1],
        0,
        source,
        lowerBound,
        maxLevel,
        semantic,
        paths);
    return paths;
  }

  private static void walk(
      List<Edge> edges,
      long[] stackNodes,
      int[] stackEdges,
      int depth,
      long source,
      int lowerBound,
      int maxLevel,
      PathSemantic semantic,
      List<long[]> out) {
    if (depth == 0) {
      stackNodes[0] = source;
    }
    if (depth > 0 && depth >= lowerBound) {
      out.add(new long[] {source, stackNodes[depth], depth});
    }
    if (depth == maxLevel) return;
    for (Edge edge : edges) {
      if (edge.from() != stackNodes[depth]) continue;
      stackNodes[depth + 1] = edge.to();
      stackEdges[depth] = edge.index();
      if (semanticPasses(depth + 1, semantic, stackNodes, stackEdges)) {
        walk(edges, stackNodes, stackEdges, depth + 1, source, lowerBound, maxLevel, semantic, out);
      }
    }
  }

  private static boolean semanticPasses(
      int length, PathSemantic semantic, long[] nodes, int[] edges) {
    if (semantic == PathSemantic.WALK) return true;
    if (semantic == PathSemantic.TRAIL) {
      for (int i = 0; i < length; i++) {
        for (int j = i + 1; j < length; j++) {
          if (edges[i] == edges[j]) return false;
        }
      }
      return true;
    }
    // GQL ACYCLIC: v0 ... vL pairwise distinct, the end nodes included.
    for (int i = 0; i <= length; i++) {
      for (int j = i + 1; j <= length; j++) {
        if (nodes[i] == nodes[j]) return false;
      }
    }
    return true;
  }

  private static Map<String, Long> counts(List<long[]> rows) {
    Map<String, Long> counts = new TreeMap<>();
    for (long[] row : rows) {
      counts.merge(row[0] + ":" + row[1] + ":" + row[2], 1L, Long::sum);
    }
    return counts;
  }

  // -------------------------------------------------------------------------------------------
  // Graph construction and execution.

  private static InMemoryTables.Builder graph(int nodes) {
    return graph(nodes, TestCatalog.StoredDirections.FWD);
  }

  private static InMemoryTables.Builder graph(int nodes, TestCatalog.StoredDirections stored) {
    Object[] ids = new Object[nodes];
    for (int i = 0; i < nodes; i++) ids[i] = (long) i;
    return InMemoryTables.builder(
            new TestCatalog()
                .node("N", "id", property("id", LogicalTypeId.INT64))
                .rel(
                    "E",
                    "N",
                    "N",
                    stored,
                    TestCatalog.Multiplicity.MANY,
                    TestCatalog.Multiplicity.MANY,
                    property("w", LogicalTypeId.INT64)))
        .column("N", "id", ids);
  }

  private static InMemoryTables.Builder cyclicGraph() {
    return cyclicGraph(TestCatalog.StoredDirections.FWD);
  }

  private static InMemoryTables.Builder cyclicGraph(TestCatalog.StoredDirections stored) {
    return graph(6, stored)
        .edge("E", 0, 1, 1L)
        .edge("E", 0, 1, 2L)
        .edge("E", 0, 2, 3L)
        .edge("E", 1, 2, 4L)
        .edge("E", 2, 0, 5L)
        .edge("E", 2, 2, 6L)
        .edge("E", 1, 3, 7L)
        .edge("E", 3, 4, 8L)
        .edge("E", 4, 5, 9L)
        .edge("E", 5, 5, 10L);
  }

  // -------------------------------------------------------------------------------------------

  @Test
  void walkMatchesReferenceWithCyclesParallelEdgesAndSelfLoops() throws Exception {
    try (InMemoryTables tables = cyclicGraph().build()) {
      List<Edge> edges =
          List.of(
              new Edge(0, 0, 1, 1L),
              new Edge(1, 0, 1, 2L),
              new Edge(2, 0, 2, 3L),
              new Edge(3, 1, 2, 4L),
              new Edge(4, 2, 0, 5L),
              new Edge(5, 2, 2, 6L),
              new Edge(6, 1, 3, 7L),
              new Edge(7, 3, 4, 8L),
              new Edge(8, 4, 5, 9L),
              new Edge(9, 5, 5, 10L));
      for (int[] bounds : new int[][] {{0, 0}, {0, 2}, {1, 1}, {1, 3}, {2, 2}}) {
        List<long[]> expected = new ArrayList<>();
        for (int source = 0; source < 6; source++) {
          expected.addAll(reference(6, edges, source, bounds[0], bounds[1], PathSemantic.WALK));
        }
        assertEquals(
            counts(expected),
            counts(rows(tables, bounds[0], bounds[1], false, false, PathSemantic.WALK)),
            "walk bounds " + Arrays.toString(bounds));
      }
    }
  }

  @Test
  void aLongBoundOverAChainMatchesReference() throws Exception {
    try (InMemoryTables tables =
        graph(31)
            .edge("E", 0, 1, 1L)
            .edge("E", 1, 2, 1L)
            .edge("E", 2, 3, 1L)
            .edge("E", 3, 4, 1L)
            .edge("E", 4, 5, 1L)
            .edge("E", 5, 6, 1L)
            .edge("E", 6, 7, 1L)
            .edge("E", 7, 8, 1L)
            .edge("E", 8, 9, 1L)
            .edge("E", 9, 10, 1L)
            .build()) {
      List<Edge> edges = new ArrayList<>();
      for (int i = 0; i < 10; i++) edges.add(new Edge(i, i, i + 1, 1L));
      List<long[]> expected = new ArrayList<>();
      for (int source = 0; source < 31; source++) {
        expected.addAll(reference(31, edges, source, 1, 30, PathSemantic.WALK));
      }
      assertEquals(
          counts(expected),
          counts(rows(tables, 1, 30, false, false, PathSemantic.WALK)),
          "walk bounds 1..30");
    }
  }

  @Test
  void enumerationEqualsWalkMultiplicity() throws Exception {
    try (InMemoryTables tables = cyclicGraph().build()) {
      List<Edge> edges =
          List.of(
              new Edge(0, 0, 1, 1L),
              new Edge(1, 0, 1, 2L),
              new Edge(2, 0, 2, 3L),
              new Edge(3, 1, 2, 4L),
              new Edge(4, 2, 0, 5L),
              new Edge(5, 2, 2, 6L),
              new Edge(6, 1, 3, 7L),
              new Edge(7, 3, 4, 8L),
              new Edge(8, 4, 5, 9L),
              new Edge(9, 5, 5, 10L));
      List<long[]> expected = new ArrayList<>();
      for (int source = 0; source < 6; source++) {
        expected.addAll(reference(6, edges, source, 0, 3, PathSemantic.WALK));
      }
      assertEquals(
          counts(expected),
          counts(rows(tables, 0, 3, true, true, PathSemantic.WALK)),
          "forced enumeration");
      assertEquals(
          counts(expected),
          counts(rows(tables, 0, 3, false, false, PathSemantic.WALK)),
          "multiplicity walk");
    }
  }

  /**
   * A distinct-walks extend emits every (source, destination, length) of the walk multiset once,
   * and reaches every level entry the multiplicity walk reaches.
   */
  @Test
  void distinctWalksEmitEachLevelEntryOnce() throws Exception {
    try (InMemoryTables tables = cyclicGraph().build()) {
      for (int[] bounds : new int[][] {{0, 2}, {1, 1}, {1, 3}, {2, 3}}) {
        Map<String, Long> walks =
            counts(rows(tables, bounds[0], bounds[1], false, false, PathSemantic.WALK));
        Map<String, Long> once = new TreeMap<>();
        for (String entry : walks.keySet()) {
          once.put(entry, 1L);
        }
        try (Run run =
            run(
                tables,
                bounds[0],
                bounds[1],
                false,
                false,
                PathSemantic.WALK,
                Long.MAX_VALUE,
                false,
                null,
                null,
                null,
                null,
                WalkRows.DISTINCT)) {
          assertEquals(once, counts(run.rows), "distinct walks " + Arrays.toString(bounds));
        }
      }
    }
  }

  /**
   * A weighted-walks extend stores each (source, destination, length) of the walk multiset once
   * with its walk count, and its scan's batch multiplicities give the collector the multiset back.
   */
  @Test
  void weightedWalksStoreEachLevelEntryOnceWithItsWalkCount() throws Exception {
    try (InMemoryTables tables = cyclicGraph().build()) {
      for (int[] bounds : new int[][] {{0, 2}, {1, 1}, {1, 3}, {2, 3}}) {
        Map<String, Long> walks =
            counts(rows(tables, bounds[0], bounds[1], false, false, PathSemantic.WALK));
        try (Run run =
            run(
                tables,
                bounds[0],
                bounds[1],
                false,
                false,
                PathSemantic.WALK,
                Long.MAX_VALUE,
                false,
                null,
                null,
                null,
                null,
                WalkRows.WEIGHTED)) {
          String label = "weighted walks " + Arrays.toString(bounds);
          assertEquals(walks, counts(run.rows), label);
          assertEquals(walks.size(), run.profile.get(QueryProfile.Metric.OUTPUT_ROWS, 0), label);
        }
      }
    }
  }

  /**
   * A walk whose output end holds at least four times fewer masked nodes than its input end (an end
   * without a mask counting its whole table) runs from the output end over the reversed graph and
   * returns the forward walk's rows, multiplicities and walk counts included; with the ends' sizes
   * the other way round it runs forward.
   */
  @Test
  void aWalkStartsAtTheSmallerMaskedEnd() throws Exception {
    long[] all = {0, 1, 2, 3, 4, 5};
    long[] one = {2};
    try (InMemoryTables tables = cyclicGraph(TestCatalog.StoredDirections.BOTH).build()) {
      for (WalkRows walkRows : WalkRows.values()) {
        for (int[] bounds : new int[][] {{0, 2}, {1, 1}, {1, 3}, {2, 3}}) {
          for (long[][] masks : new long[][][] {{all, one}, {one, all}, {null, one}, {one, null}}) {
            // Six input nodes against one output node pass the ratio of four; one against six not.
            // An end without a mask counts its table's six nodes.
            boolean smallOutput = masks[1] == one;
            String label =
                walkRows + " " + Arrays.toString(bounds) + " small output " + smallOutput;
            try (Run forward = maskedRun(tables, bounds, masks, walkRows, false);
                Run reversible = maskedRun(tables, bounds, masks, walkRows, true)) {
              assertEquals(counts(forward.rows), counts(reversible.rows), label);
              assertEquals(0, forward.profile.get(QueryProfile.Metric.REVERSED_WALKS, 0), label);
              assertEquals(
                  smallOutput ? 1 : 0,
                  reversible.profile.get(QueryProfile.Metric.REVERSED_WALKS, 0),
                  label);
            }
          }
        }
      }
    }
  }

  private static Run maskedRun(
      InMemoryTables tables, int[] bounds, long[][] masks, WalkRows walkRows, boolean reversible)
      throws Exception {
    return run(
        tables,
        bounds[0],
        bounds[1],
        false,
        false,
        PathSemantic.WALK,
        Long.MAX_VALUE,
        false,
        masks[0],
        masks[1],
        null,
        null,
        walkRows,
        reversible);
  }

  @Test
  void trailAndAcyclicMatchReference() throws Exception {
    try (InMemoryTables tables = cyclicGraph().build()) {
      List<Edge> edges =
          List.of(
              new Edge(0, 0, 1, 1L),
              new Edge(1, 0, 1, 2L),
              new Edge(2, 0, 2, 3L),
              new Edge(3, 1, 2, 4L),
              new Edge(4, 2, 0, 5L),
              new Edge(5, 2, 2, 6L),
              new Edge(6, 1, 3, 7L),
              new Edge(7, 3, 4, 8L),
              new Edge(8, 4, 5, 9L),
              new Edge(9, 5, 5, 10L));
      for (PathSemantic semantic : new PathSemantic[] {PathSemantic.TRAIL, PathSemantic.ACYCLIC}) {
        List<long[]> expected = new ArrayList<>();
        for (int source = 0; source < 6; source++) {
          expected.addAll(reference(6, edges, source, 1, 3, semantic));
        }
        assertEquals(
            counts(expected), counts(rows(tables, 1, 3, true, false, semantic)), semantic.name());
      }
    }
  }

  @Test
  void deletedSourcesAreSkippedEvenAtLengthZero() throws Exception {
    try (InMemoryTables tables = graph(3).edge("E", 1, 2, 1L).deleted("N", 0).build()) {
      List<long[]> rows = rows(tables, 0, 1, false, false, PathSemantic.WALK);
      assertEquals(
          List.of("1:1:0", "1:2:1", "2:2:0"),
          rows.stream().map(row -> row[0] + ":" + row[1] + ":" + row[2]).sorted().toList());
    }
  }

  @Test
  void emptyPatternEmitsNoRowEvenWithAZeroLowerBound() throws Exception {
    try (InMemoryTables tables = graph(3).build()) {
      assertEquals(
          List.of(), rows(tables, 0, 1, false, false, PathSemantic.WALK, true, null, null, null));
    }
  }

  @Test
  void inputMaskRestrictsSources() throws Exception {
    try (InMemoryTables tables = graph(3).edge("E", 0, 1, 1L).edge("E", 1, 2, 1L).build()) {
      List<long[]> rows =
          rows(tables, 1, 2, false, false, PathSemantic.WALK, false, new long[] {1}, null, null);
      assertFalse(rows.isEmpty());
      for (long[] row : rows) assertEquals(1, row[0], "only the masked source runs");
    }
  }

  @Test
  void outputMaskFiltersDestinations() throws Exception {
    try (InMemoryTables tables =
        graph(4).edge("E", 0, 1, 1L).edge("E", 0, 2, 1L).edge("E", 1, 3, 1L).build()) {
      List<long[]> rows =
          rows(tables, 1, 2, false, false, PathSemantic.WALK, false, null, new long[] {2}, null);
      assertFalse(rows.isEmpty());
      for (long[] row : rows) assertEquals(2, row[1], "only masked destinations emit");
    }
  }

  @Test
  void pathMaskRejectsPathsThroughUnmaskedIntermediateNodes() throws Exception {
    try (InMemoryTables tables =
        graph(5)
            .edge("E", 0, 1, 1L)
            .edge("E", 0, 2, 1L)
            .edge("E", 1, 3, 1L)
            .edge("E", 2, 4, 1L)
            .build()) {
      // Allow only intermediate node 1: of the length-2 paths, only 0->1->3 survives; length-1
      // paths are never tested against the path-node mask.
      List<long[]> rows =
          rows(tables, 1, 2, true, false, PathSemantic.WALK, false, null, null, new long[] {1});
      assertEquals(
          List.of("0:1:1", "0:2:1", "0:3:2", "1:3:1", "2:4:1"),
          rows.stream().map(row -> row[0] + ":" + row[1] + ":" + row[2]).sorted().toList());
    }
  }

  @Test
  void relationshipPredicateFiltersEdgesBeforeRecording() throws Exception {
    try (InMemoryTables tables =
        graph(3)
            .edge("E", 0, 1, 3L)
            .edge("E", 0, 2, 6L)
            .edge("E", 0, 1, (Object) null)
            .edge("E", 0, 2, 9L)
            .build()) {
      ExpressionDescription predicate =
          call("GREATER_THAN", ref(LogicalTypeId.INT64, 0, 1), literal(LogicalTypeId.INT64, 5L));
      List<long[]> rows =
          rows(tables, 1, 1, false, false, PathSemantic.WALK, false, null, null, null, predicate);
      assertEquals(
          List.of("0:2:1", "0:2:1"),
          rows.stream().map(row -> row[0] + ":" + row[1] + ":" + row[2]).sorted().toList());
    }
  }

  @Test
  void limitStopsTheSearchAfterTheRows() throws Exception {
    try (InMemoryTables tables =
        graph(8)
            .edge("E", 0, 1, 1L)
            .edge("E", 1, 2, 1L)
            .edge("E", 2, 3, 1L)
            .edge("E", 3, 4, 1L)
            .edge("E", 4, 5, 1L)
            .build()) {
      try (Run run =
          run(tables, 1, 20, false, false, PathSemantic.WALK, 3, false, null, null, null, null)) {
        assertEquals(3, run.rows.size());
        assertEquals(1, run.profile().get(QueryProfile.Metric.EARLY_COMPLETIONS, 0));
        assertTrue(
            run.profile().get(QueryProfile.Metric.RECURSIVE_SOURCE_RUNS, 0) < 8,
            "a source run stopped the search");
      }
    }
  }

  @Test
  void profileReportsParentsAndEnumeratedPaths() throws Exception {
    try (InMemoryTables tables =
        graph(4)
            .edge("E", 0, 1, 1L)
            .edge("E", 1, 0, 1L)
            .edge("E", 1, 2, 1L)
            .edge("E", 2, 3, 1L)
            .build()) {
      try (Run run =
          run(
              tables,
              1,
              3,
              true,
              false,
              PathSemantic.TRAIL,
              Long.MAX_VALUE,
              false,
              new long[] {0},
              null,
              null,
              null)) {
        assertTrue(run.profile().get(QueryProfile.Metric.RECURSIVE_PARENT_RECORDS, 0) > 0);
        assertTrue(
            run.profile().get(QueryProfile.Metric.RECURSIVE_PATHS_ENUMERATED, 0)
                > run.profile().get(QueryProfile.Metric.RECURSIVE_PATHS_EMITTED, 0),
            "the trail semantic rejected some candidates");
        assertEquals(1, run.profile().get(QueryProfile.Metric.RECURSIVE_SOURCE_RUNS, 0));
        assertTrue(run.profile().get(QueryProfile.Metric.RECURSIVE_LEVELS, 0) >= 3);
      }
    }
  }

  // -------------------------------------------------------------------------------------------

  private static List<long[]> rows(
      InMemoryTables tables,
      int lowerBound,
      int upperBound,
      boolean recording,
      boolean forceEnumeration,
      PathSemantic semantic) {
    return rows(
        tables,
        lowerBound,
        upperBound,
        recording,
        forceEnumeration,
        semantic,
        false,
        null,
        null,
        null,
        null);
  }

  private static List<long[]> rows(
      InMemoryTables tables,
      int lowerBound,
      int upperBound,
      boolean recording,
      boolean forceEnumeration,
      PathSemantic semantic,
      boolean emptyPattern,
      long[] inputMask,
      long[] outputMask,
      long[] pathMask) {
    return rows(
        tables,
        lowerBound,
        upperBound,
        recording,
        forceEnumeration,
        semantic,
        emptyPattern,
        inputMask,
        outputMask,
        pathMask,
        null);
  }

  private static List<long[]> rows(
      InMemoryTables tables,
      int lowerBound,
      int upperBound,
      boolean recording,
      boolean forceEnumeration,
      PathSemantic semantic,
      boolean emptyPattern,
      long[] inputMask,
      long[] outputMask,
      long[] pathMask,
      ExpressionDescription predicate) {
    try (Run run =
        run(
            tables,
            lowerBound,
            upperBound,
            recording,
            forceEnumeration,
            semantic,
            Long.MAX_VALUE,
            emptyPattern,
            inputMask,
            outputMask,
            pathMask,
            predicate)) {
      return run.rows;
    }
  }

  private record Run(List<long[]> rows, QueryProfile profile, MemoryScope scope)
      implements AutoCloseable {
    @Override
    public void close() {
      scope.close();
    }
  }

  private static Run run(
      InMemoryTables tables,
      int lowerBound,
      int upperBound,
      boolean recording,
      boolean forceEnumeration,
      PathSemantic semantic,
      long limit,
      boolean emptyPattern,
      long[] inputMask,
      long[] outputMask,
      long[] pathMask,
      ExpressionDescription predicate) {
    return run(
        tables,
        lowerBound,
        upperBound,
        recording,
        forceEnumeration,
        semantic,
        limit,
        emptyPattern,
        inputMask,
        outputMask,
        pathMask,
        predicate,
        WalkRows.EVERY_WALK);
  }

  private static Run run(
      InMemoryTables tables,
      int lowerBound,
      int upperBound,
      boolean recording,
      boolean forceEnumeration,
      PathSemantic semantic,
      long limit,
      boolean emptyPattern,
      long[] inputMask,
      long[] outputMask,
      long[] pathMask,
      ExpressionDescription predicate,
      WalkRows walkRows) {
    return run(
        tables,
        lowerBound,
        upperBound,
        recording,
        forceEnumeration,
        semantic,
        limit,
        emptyPattern,
        inputMask,
        outputMask,
        pathMask,
        predicate,
        walkRows,
        false);
  }

  /** The test graph with its one step's direction reversed. */
  private static RecursiveGraph reversed(RecursiveGraph graph) {
    RecursiveGraph.RelStep step = graph.steps().getFirst();
    return new RecursiveGraph(
        graph.nodes(),
        List.of(
            new RecursiveGraph.RelStep(
                step.table(),
                List.of(RelDirection.BWD),
                step.sourceTable(),
                step.targetTable(),
                step.columns())));
  }

  private static Run run(
      InMemoryTables tables,
      int lowerBound,
      int upperBound,
      boolean recording,
      boolean forceEnumeration,
      PathSemantic semantic,
      long limit,
      boolean emptyPattern,
      long[] inputMask,
      long[] outputMask,
      long[] pathMask,
      ExpressionDescription predicate,
      WalkRows walkRows,
      boolean reversible) {
    boolean weighted = walkRows == WalkRows.WEIGHTED;
    NodeTableSource node = tables.nodeTable("N");
    int nodeCount = Math.toIntExact(node.cardinality());
    List<Integer> columns = new ArrayList<>();
    columns.add(0);
    if (recording) columns.add(1);
    if (predicate != null) {
      columns.add(2); // the relationship table's first property
    }
    RecursiveGraph graph =
        new RecursiveGraph(
            List.of(new RecursiveGraph.NodeExtent(node.tableId(), node.cardinality() - 1)),
            List.of(
                new RecursiveGraph.RelStep(
                    tables.relTable("E"), List.of(RelDirection.FWD), 0, 0, columns)));
    ExpressionDescription[] predicates = new ExpressionDescription[] {predicate};
    RecursiveExtend recursive =
        new RecursiveExtend(
            0,
            graph,
            new NodeTableSource[] {node},
            new long[] {node.tableId()},
            new long[] {node.tableId()},
            lowerBound,
            upperBound,
            limit,
            recording,
            forceEnumeration,
            inputMask != null,
            outputMask != null,
            emptyPattern,
            false,
            false,
            semantic,
            predicates,
            weighted ? WEIGHTED_NAMES : NAMES,
            weighted ? WEIGHTED_LAYOUTS : LAYOUTS,
            "test recursive extend",
            null,
            null,
            walkRows,
            reversible ? reversed(graph) : null);
    List<Pipeline> pipelines = new ArrayList<>();
    List<PhysicalOperator> operators = new ArrayList<>();
    operators.add(recursive);
    List<Pipeline> maskPipelines = new ArrayList<>();
    int nextId = 1;
    int pipelineId = 0;
    if (inputMask != null) {
      nextId =
          addMaskPipeline(
              pipelines,
              maskPipelines,
              operators,
              nextId,
              pipelineId++,
              recursive,
              inputMask,
              node.tableId(),
              SemiMaskTargetType.RECURSIVE_EXTEND_INPUT_NODE,
              nodeCount);
    }
    if (outputMask != null) {
      nextId =
          addMaskPipeline(
              pipelines,
              maskPipelines,
              operators,
              nextId,
              pipelineId++,
              recursive,
              outputMask,
              node.tableId(),
              SemiMaskTargetType.RECURSIVE_EXTEND_OUTPUT_NODE,
              nodeCount);
    }
    if (pathMask != null) {
      nextId =
          addMaskPipeline(
              pipelines,
              maskPipelines,
              operators,
              nextId,
              pipelineId++,
              recursive,
              pathMask,
              node.tableId(),
              SemiMaskTargetType.RECURSIVE_EXTEND_PATH_NODE,
              nodeCount);
    }
    Pipeline iterative =
        new Pipeline(
            pipelineId++,
            List.of(recursive),
            maskPipelines,
            new ResultSetDescriptor(List.of()),
            List.of());
    pipelines.add(iterative);
    FactorizedTableScan scan =
        weighted
            ? FactorizedTableScan.weighted(nextId++, recursive, 0, new int[] {0})
            : new FactorizedTableScan(nextId++, recursive, 0, new int[] {0});
    ResultCollector collector =
        new ResultCollector(
            nextId++,
            scan,
            true,
            NAMES,
            List.of(LogicalTypeId.INTERNAL_ID, LogicalTypeId.INTERNAL_ID, LogicalTypeId.INT64),
            List.of(new DataPos(0, 0), new DataPos(0, 1), new DataPos(0, 2)),
            new int[] {0},
            TestPlans.descriptor(3));
    pipelines.add(
        new Pipeline(
            pipelineId,
            List.of(scan, collector),
            List.of(iterative),
            TestPlans.descriptor(3),
            List.of()));
    operators.add(scan);
    operators.add(collector);
    PhysicalPlan plan = new PhysicalPlan(collector, pipelines, TestPlans.byId(operators), NAMES);
    MemoryScope scope = MemoryScope.create("recursive-extend", ScopeRole.QUERY);
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    ExecutionContext context = TestPlans.context(governor, scope, ExecutionOptions.withThreads(1));
    List<long[]> rows = new ArrayList<>();
    try (TaskScheduler scheduler = TaskScheduler.create(1);
        ResultBatches.Drained result = ResultBatches.execute(scheduler, plan, context)) {
      for (long row = 0; row < result.rowCount(); row++) {
        InternalId source = result.getInternalId(row, 0);
        InternalId target = result.getInternalId(row, 1);
        rows.add(new long[] {source.offset(), target.offset(), result.getLong(row, 2)});
      }
      return new Run(rows, context.profile(), scope);
    } catch (RuntimeException | Error failure) {
      scope.close();
      throw failure;
    }
  }

  private static int addMaskPipeline(
      List<Pipeline> pipelines,
      List<Pipeline> maskPipelines,
      List<PhysicalOperator> operators,
      int nextId,
      int pipelineId,
      RecursiveExtend recursive,
      long[] maskedOffsets,
      long tableId,
      SemiMaskTargetType targetType,
      int nodeCount) {
    NodeSource source = new NodeSource(nextId, tableId, maskedOffsets);
    SemiMasker masker =
        new SemiMasker(
            nextId + 1,
            source,
            "n._ID",
            new DataPos(0, 0),
            new long[] {tableId},
            new long[] {nodeCount},
            List.of(recursive.id()),
            "BUILD_TO_PROBE",
            targetType,
            new int[] {0});
    Pipeline pipeline =
        new Pipeline(
            pipelineId, List.of(source, masker), List.of(), TestPlans.descriptor(1), List.of());
    pipelines.add(pipeline);
    maskPipelines.add(pipeline);
    operators.add(source);
    operators.add(masker);
    return nextId + 2;
  }

  /** One batch of internal IDs, for a semi masker. */
  private static final class NodeSource implements PhysicalOperator {
    private final int id;
    private final long tableId;
    private final long[] offsets;

    NodeSource(int id, long tableId, long[] offsets) {
      this.id = id;
      this.tableId = tableId;
      this.offsets = offsets;
    }

    @Override
    public int id() {
      return id;
    }

    @Override
    public PhysicalOperatorType type() {
      return PhysicalOperatorType.TABLE_FUNCTION_CALL;
    }

    @Override
    public List<PhysicalOperator> children() {
      return List.of();
    }

    @Override
    public boolean isSource() {
      return true;
    }

    @Override
    public OperatorSharedState createSharedState(ExecutionContext context) {
      return new OperatorSharedState() {};
    }

    @Override
    public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState child) {
      DataChunk chunk = worker.chunk(0);
      ValueVector values =
          ValueVector.allocate(
              VectorLayout.internalId(false),
              chunk.capacity(),
              chunk.state(),
              worker.governor(),
              worker.scope());
      chunk.setVector(0, values);
      return new OperatorLocalState() {
        boolean emitted;

        @Override
        public boolean getNextTuple() {
          if (emitted) return false;
          emitted = true;
          chunk.reset(offsets.length);
          var view = values.openWriteView(0, offsets.length);
          for (int i = 0; i < offsets.length; i++) {
            view.setId(i, tableId, offsets[i]);
          }
          return true;
        }

        @Override
        public void close() {}
      };
    }

    @Override
    public String describe() {
      return "masked node ids";
    }
  }
}
