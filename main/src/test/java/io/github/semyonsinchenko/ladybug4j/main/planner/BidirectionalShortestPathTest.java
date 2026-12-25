package io.github.semyonsinchenko.ladybug4j.main.planner;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * A shortest-path search bound to one source and one destination node searches from both ends: the
 * rows equal a brute-force reference of the fewest-hop simple paths with their node and
 * relationship lists, in both pattern directions, under a relationship predicate, and where the
 * search falls back to one side (a node predicate, a relationship table stored forward only).
 */
class BidirectionalShortestPathTest {

  private static final int NODES = 24;
  private static final int UPPER = 8;
  private static final int[][] EDGES = edges();

  private static int[][] edges() {
    List<int[]> edges = new ArrayList<>();
    // A chain 0 - ... - 19 with seeded shortcuts, parallel edges and a self-loop; 22 and 23 have
    // no edges.
    for (int i = 0; i + 1 < 20; i++) edges.add(new int[] {i, i + 1});
    Random random = new Random(117);
    for (int i = 0; i < 16; i++) edges.add(new int[] {random.nextInt(22), random.nextInt(22)});
    edges.add(edges.get(3).clone());
    edges.add(new int[] {7, 7});
    return edges.toArray(int[][]::new);
  }

  private static InMemoryTables tables(TestCatalog.StoredDirections stored) {
    TestCatalog catalog =
        new TestCatalog()
            .node(
                "N", "id", property("id", LogicalTypeId.INT64), property("x", LogicalTypeId.INT64))
            .rel(
                "E",
                "N",
                "N",
                stored,
                TestCatalog.Multiplicity.MANY,
                TestCatalog.Multiplicity.MANY,
                property("eid", LogicalTypeId.INT64));
    Object[] ids = new Object[NODES];
    Object[] xs = new Object[NODES];
    for (int i = 0; i < NODES; i++) {
      ids[i] = (long) i;
      xs[i] = i == 5 ? 0L : 1L;
    }
    InMemoryTables.Builder builder =
        InMemoryTables.builder(catalog).column("N", "id", ids).column("N", "x", xs);
    for (int e = 0; e < EDGES.length; e++) builder.edge("E", EDGES[e][0], EDGES[e][1], (long) e);
    return builder.build();
  }

  /** Rows "[length, [eids], [intermediate ids]]" of every fewest-hop simple path from s to d. */
  private static List<String> reference(
      int source, int target, boolean undirected, int droppedEdge, boolean nodePredicate) {
    if (source == target) return List.of();
    for (int length = 1; length <= UPPER; length++) {
      List<String> rows = new ArrayList<>();
      List<Integer> nodes = new ArrayList<>(List.of(source));
      walk(nodes, new ArrayList<>(), target, length, undirected, droppedEdge, nodePredicate, rows);
      if (!rows.isEmpty()) {
        rows.sort(null);
        return rows;
      }
    }
    return List.of();
  }

  private static void walk(
      List<Integer> nodes,
      List<Long> eids,
      int target,
      int length,
      boolean undirected,
      int droppedEdge,
      boolean nodePredicate,
      List<String> rows) {
    int current = nodes.getLast();
    if (eids.size() == length) {
      if (current == target) {
        List<Long> inner = new ArrayList<>();
        for (int i = 1; i + 1 < nodes.size(); i++) inner.add((long) nodes.get(i));
        rows.add(List.of((long) length, List.copyOf(eids), inner).toString());
      }
      return;
    }
    // Node 5 fails the node predicate: it may end a path but not continue one.
    if (nodePredicate && !eids.isEmpty() && current == 5) return;
    for (int e = 0; e < EDGES.length; e++) {
      if (e == droppedEdge) continue;
      for (int side = 0; side < (undirected ? 2 : 1); side++) {
        int from = side == 0 ? EDGES[e][0] : EDGES[e][1];
        int to = side == 0 ? EDGES[e][1] : EDGES[e][0];
        if (from != current || nodes.contains(to)) continue;
        nodes.add(to);
        eids.add((long) e);
        walk(nodes, eids, target, length, undirected, droppedEdge, nodePredicate, rows);
        nodes.removeLast();
        eids.removeLast();
      }
    }
  }

  private static InMemoryQueries.Outcome run(InMemoryStorage storage, String query, int threads) {
    return InMemoryQueries.execute(
        storage,
        InMemoryStatistics.of(storage),
        query,
        ExecutionOptions.withThreads(threads),
        CodegenOptions.defaults().withMode(CodegenOptions.Mode.INTERPRETED));
  }

  private static List<String> rows(InMemoryQueries.Outcome outcome, boolean reversed) {
    List<String> rows = new ArrayList<>();
    for (List<Object> row : outcome.rows()) {
      List<Object> normalized = new ArrayList<>();
      for (Object value : row) {
        if (value instanceof List<?> list) {
          List<Object> copy = new ArrayList<>(list);
          if (reversed) Collections.reverse(copy);
          normalized.add(copy);
        } else {
          normalized.add(((Number) value).longValue());
        }
      }
      rows.add(normalized.toString());
    }
    rows.sort(null);
    return rows;
  }

  private static String query(
      int source, int target, String kind, boolean backwardPattern, String predicate) {
    String pattern =
        backwardPattern
            ? "(b)<-[e:E* " + kind + " 1.." + UPPER + predicate + "]-(a)"
            : "(a)-[e:E* " + kind + " 1.." + UPPER + predicate + "]->(b)";
    return "MATCH (a:N {id: "
        + source
        + "}), (b:N {id: "
        + target
        + "}) MATCH "
        + pattern
        + " RETURN length(e), properties(rels(e), 'eid'), properties(nodes(e), 'id');";
  }

  private static void checkPairs(
      InMemoryStorage storage, String predicate, int droppedEdge, boolean nodePredicate) {
    int[][] pairs = {{0, 9}, {0, 19}, {3, 17}, {12, 2}, {4, 4}, {0, 22}, {6, 5}, {5, 11}, {1, 2}};
    for (int[] pair : pairs) {
      List<String> all = reference(pair[0], pair[1], false, droppedEdge, nodePredicate);
      for (boolean backwardPattern : new boolean[] {false, true}) {
        for (int threads : new int[] {1, 3}) {
          String allQuery = query(pair[0], pair[1], "ALL SHORTEST", backwardPattern, predicate);
          assertEquals(all, rows(run(storage, allQuery, threads), backwardPattern), allQuery);
          String one = query(pair[0], pair[1], "SHORTEST", backwardPattern, predicate);
          List<String> single = rows(run(storage, one, threads), backwardPattern);
          assertEquals(all.isEmpty() ? 0 : 1, single.size(), one);
          if (!single.isEmpty()) {
            assertTrue(all.contains(single.getFirst()), one + ": " + single);
          }
        }
      }
    }
  }

  @Test
  void boundPairsReturnTheReferencePaths() {
    try (InMemoryTables tables = tables(TestCatalog.StoredDirections.BOTH)) {
      checkPairs(InMemoryStorage.of(tables), "", -1, false);
    }
  }

  @Test
  void aRelationshipPredicateHoldsOnBothSides() {
    try (InMemoryTables tables = tables(TestCatalog.StoredDirections.BOTH)) {
      checkPairs(InMemoryStorage.of(tables), " (r, n | WHERE r.eid <> 4)", 4, false);
    }
  }

  /** A node predicate keeps the search one-sided; the rows still match the reference. */
  @Test
  void aNodePredicateKeepsTheOneSidedSearch() {
    try (InMemoryTables tables = tables(TestCatalog.StoredDirections.BOTH)) {
      checkPairs(InMemoryStorage.of(tables), " (r, n | WHERE n.x = 1)", -1, true);
    }
  }

  /** Without the backward direction stored the search stays one-sided. */
  @Test
  void aForwardOnlyTableKeepsTheOneSidedSearch() {
    try (InMemoryTables tables = tables(TestCatalog.StoredDirections.FWD)) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      for (int[] pair : new int[][] {{0, 9}, {3, 17}, {12, 2}, {0, 22}}) {
        List<String> all = reference(pair[0], pair[1], false, -1, false);
        String query = query(pair[0], pair[1], "ALL SHORTEST", false, "");
        assertEquals(all, rows(run(storage, query, 1), false), query);
      }
    }
  }

  /** Undirected bound pairs: lengths and the number of tied paths. */
  @Test
  void undirectedBoundPairs() {
    try (InMemoryTables tables = tables(TestCatalog.StoredDirections.BOTH)) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      for (int[] pair : new int[][] {{0, 19}, {3, 17}, {12, 2}, {9, 0}, {0, 23}}) {
        List<String> all = reference(pair[0], pair[1], true, -1, false);
        List<String> expected = new ArrayList<>();
        if (!all.isEmpty()) {
          long length = Long.parseLong(all.getFirst().substring(1, all.getFirst().indexOf(',')));
          expected.add(List.of(length, (long) all.size()).toString());
        }
        String query =
            "MATCH (a:N {id: "
                + pair[0]
                + "}), (b:N {id: "
                + pair[1]
                + "}) MATCH (a)-[e:E* ALL SHORTEST 1.."
                + UPPER
                + "]-(b) RETURN length(e), count(*);";
        for (int threads : new int[] {1, 3}) {
          assertEquals(expected, rows(run(storage, query, threads), false), query);
        }
      }
    }
  }

  /**
   * A source hub with 40 leaves and a destination two hops away through a middle node: the
   * destination's side meets the hub's first level, so the search scans the hub's list once and no
   * leaf's list, where a one-sided search reads every leaf's list too.
   */
  @Test
  void theSearchReadsTheListsNearBothEnds() {
    TestCatalog catalog =
        new TestCatalog()
            .node("N", "id", property("id", LogicalTypeId.INT64))
            .rel(
                "E",
                "N",
                "N",
                TestCatalog.StoredDirections.BOTH,
                TestCatalog.Multiplicity.MANY,
                TestCatalog.Multiplicity.MANY,
                property("eid", LogicalTypeId.INT64));
    int leaves = 40;
    Object[] ids = new Object[leaves + 3];
    for (int i = 0; i < ids.length; i++) ids[i] = (long) i;
    InMemoryTables.Builder builder = InMemoryTables.builder(catalog).column("N", "id", ids);
    long eid = 0;
    // 0 = hub, 1 = middle, 2 = destination, 3.. = leaves.
    builder.edge("E", 0, 1, eid++);
    builder.edge("E", 1, 2, eid++);
    for (int leaf = 3; leaf < ids.length; leaf++) builder.edge("E", 0, leaf, eid++);
    try (InMemoryTables tables = builder.build()) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      InMemoryQueries.Outcome outcome =
          run(
              storage,
              "MATCH (a:N {id: 0}), (b:N {id: 2}) MATCH (a)-[e:E* SHORTEST 1..5]-(b) RETURN"
                  + " length(e);",
              1);
      assertEquals(List.of("[2]"), rows(outcome, false));
      int extend = -1;
      for (var pipeline : outcome.plan().pipelines()) {
        if (pipeline.sink().type().name().equals("RECURSIVE_EXTEND")) extend = pipeline.sink().id();
      }
      long scanned = outcome.profile().get(QueryProfile.Metric.RECURSIVE_EDGES_SCANNED, extend);
      // The hub's 41 neighbours, the destination's middle node and at most the middle's two.
      assertTrue(scanned <= leaves + 4, "scanned " + scanned);
    }
  }
}
