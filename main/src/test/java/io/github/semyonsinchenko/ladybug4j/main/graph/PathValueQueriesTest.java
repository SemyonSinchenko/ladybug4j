package io.github.semyonsinchenko.ladybug4j.main.graph;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Change 114: path values over in-memory tables end to end through binding, planning, the tracking
 * recursive extend, the path-property probe and the result collector, with hand-derived expected
 * values. Table IDs follow declaration order: {@code P} 0, then the {@code KNOWS} table 1 in its
 * group 2.
 */
@Timeout(120)
class PathValueQueriesTest {

  private static InMemoryTables tables;
  private static InMemoryStorage storage;

  /** KNOWS edges in insertion ({@code _ID} offset) order: source, destination, w. */
  private static final Object[][] KNOWS = {
    {0, 1, 5L}, {1, 2, null}, {2, 1, 7L}, {0, 3, 2L},
  };

  @BeforeAll
  static void createTables() {
    CatalogSnapshot catalog =
        new TestCatalog()
            .node(
                "P",
                "id",
                property("id", LogicalTypeId.INT64),
                property("name", LogicalTypeId.STRING))
            .rel("KNOWS", "P", "P", property("w", LogicalTypeId.INT64))
            .build();
    InMemoryTables.Builder builder = InMemoryTables.builder(catalog);
    builder.column("P", "id", 0L, 1L, 2L, 3L, 4L).column("P", "name", "p0", "p1", "p2", null, "p4");
    for (Object[] edge : KNOWS) {
      builder.edge("KNOWS", (Integer) edge[0], (Integer) edge[1], edge[2]);
    }
    tables = builder.build();
    storage = InMemoryStorage.of(tables);
  }

  @AfterAll
  static void closeTables() {
    tables.close();
  }

  private static List<List<Object>> query(String cypher) {
    List<List<Object>> rows =
        new ArrayList<>(InMemoryQueries.execute(storage, InMemoryStatistics.of(storage), cypher));
    rows.sort(Comparator.comparing(Object::toString));
    return rows;
  }

  private static NestedTestValues.Struct node(int offset) {
    return NestedTestValues.struct(
        new InternalId(0, offset), "P", (long) offset, offset == 3 ? null : "p" + offset);
  }

  private static NestedTestValues.Struct rel(int k) {
    Object[] edge = KNOWS[k];
    return NestedTestValues.struct(
        new InternalId(0, (Integer) edge[0]),
        new InternalId(0, (Integer) edge[1]),
        "KNOWS",
        new InternalId(1, k),
        edge[2]);
  }

  private static NestedTestValues.Struct path(List<Object> nodes, List<Object> rels) {
    return NestedTestValues.struct(nodes, rels);
  }

  @Test
  void recursiveRelationshipValuesHoldIntermediateNodesOnly() {
    List<List<Object>> rows =
        query("MATCH (a:P)-[e:KNOWS*1..2]->(b:P) WHERE a.id = 0 RETURN b.id, e");
    assertEquals(
        List.of(
            List.of(1L, path(List.of(), List.of(rel(0)))),
            List.of(2L, path(List.of(node(1)), List.of(rel(0), rel(1)))),
            List.of(3L, path(List.of(), List.of(rel(3))))),
        rows);
  }

  @Test
  void aBackwardPatternReportsElementsLeftToRightInStoredDirection() {
    List<List<Object>> rows =
        query("MATCH (b:P)<-[e:KNOWS*2..2]-(a:P) WHERE a.id = 0 RETURN b.id, e");
    assertEquals(List.of(List.of(2L, path(List.of(node(1)), List.of(rel(1), rel(0))))), rows);
  }

  @Test
  void pathFunctionsOverTheRecursiveValue() {
    List<List<Object>> rows =
        query(
            "MATCH (a:P)-[e:KNOWS*1..3]->(b:P) WHERE a.id = 0 RETURN b.id, length(e),"
                + " size(rels(e)), properties(rels(e), 'w'), is_trail(e), is_acyclic(e)");
    assertEquals(
        List.of(
            Arrays.asList(1L, 1L, 1L, List.of(5L), true, true),
            Arrays.asList(1L, 3L, 3L, Arrays.asList(5L, null, 7L), true, true),
            Arrays.asList(2L, 2L, 2L, Arrays.asList(5L, null), true, true),
            Arrays.asList(3L, 1L, 1L, List.of(2L), true, true)),
        rows);
  }

  @Test
  void namedPathsHoldEveryEndpointAndInterleaveTheRecursiveElements() {
    List<List<Object>> rows =
        query("MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) WHERE a.id = 0 RETURN b.id, p");
    assertEquals(
        List.of(
            List.of(1L, path(List.of(node(0), node(1)), List.of(rel(0)))),
            List.of(2L, path(List.of(node(0), node(1), node(2)), List.of(rel(0), rel(1)))),
            List.of(3L, path(List.of(node(0), node(3)), List.of(rel(3))))),
        rows);
  }

  @Test
  void aZeroLengthPathHoldsOnlyItsFirstNode() {
    List<List<Object>> rows =
        query("MATCH p = (a:P)-[:KNOWS*0..1]->(b:P) WHERE a.id = 4 RETURN b.id, p");
    assertEquals(List.of(List.of(4L, path(List.of(node(4)), List.of()))), rows);
  }

  @Test
  void aFixedPathAndItsFunctions() {
    List<List<Object>> rows =
        query(
            "MATCH p = (a:P)-[r:KNOWS]->(b:P) WHERE a.id = 2 RETURN p, nodes(p), rels(p),"
                + " is_acyclic(p)");
    assertEquals(
        List.of(
            List.of(
                path(List.of(node(2), node(1)), List.of(rel(2))),
                List.of(node(2), node(1)),
                List.of(rel(2)),
                true)),
        rows);
  }

  @Test
  void quantifierFiltersRunOverTheEnumeratedPaths() {
    long[] enumerated = new long[1];
    List<List<Object>> rows =
        InMemoryQueries.execute(
            storage,
            InMemoryQueries.map(
                storage,
                InMemoryStatistics.of(storage),
                "MATCH p = (a:P)-[:KNOWS*1..3]->(b:P) WHERE a.id = 0 AND all(r IN rels(p) WHERE"
                    + " r.w > 2) RETURN b.id, length(p)"),
            io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions.withThreads(1),
            profile ->
                enumerated[0] =
                    profile.total(
                        io.github.semyonsinchenko.ladybug4j.processor.QueryProfile.Metric
                            .RECURSIVE_PATHS_ENUMERATED));
    // Walks from 0: [e0] w5, [e3] w2, [e0,e1] w5,null, [e0,e1,e2] w5,null,7: only [e0] passes.
    assertEquals(List.of(List.of(1L, 1L)), rows);
    assertEquals(4, enumerated[0], "every walk is enumerated before the filter");
  }

  @Test
  void orderedPathsArePayloads() {
    List<List<Object>> rows =
        new ArrayList<>(
            InMemoryQueries.execute(
                storage,
                InMemoryStatistics.of(storage),
                "MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) WHERE a.id = 0 RETURN p, b.id ORDER BY"
                    + " b.id DESC LIMIT 2"));
    assertEquals(
        List.of(
            List.of(path(List.of(node(0), node(3)), List.of(rel(3))), 3L),
            List.of(path(List.of(node(0), node(1), node(2)), List.of(rel(0), rel(1))), 2L)),
        rows);
  }

  /**
   * Change 114 scenario "Ordered paths": {@code LIMIT 5} over the three paths from 0 returns all of
   * them by ascending {@code b.id}, each equal to its unsorted value.
   */
  @Test
  void orderedPathsUnderALargerLimitEqualTheirUnsortedValues() {
    String match = "MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) WHERE a.id = 0 RETURN p, b.id";
    List<List<Object>> unsorted =
        new ArrayList<>(InMemoryQueries.execute(storage, InMemoryStatistics.of(storage), match));
    unsorted.sort(Comparator.comparing(row -> (Long) row.get(1)));
    List<List<Object>> ordered =
        InMemoryQueries.execute(
            storage, InMemoryStatistics.of(storage), match + " ORDER BY b.id LIMIT 5");
    assertEquals(3, ordered.size());
    assertEquals(unsorted, ordered);
    assertEquals(List.of(1L, 2L, 3L), ordered.stream().map(row -> row.get(1)).toList());
  }

  /**
   * Change 114 scenario "Tracked walk equals counted walk": over a graph with parallel edges and
   * cycles, the tracked path query returns as many rows per destination and length as the counted
   * one, and each path's relationships form a walk from {@code a} to {@code b} in stored direction.
   */
  @Test
  void trackedWalksEqualCountedWalks() {
    int[][] edges = CYCLIC_EDGES;
    try (InMemoryTables graph = cyclicGraph()) {
      InMemoryStorage on = InMemoryStorage.of(graph);
      String match = "MATCH p = (a:P)-[:R*1..3]->(b:P) WHERE a.id = 0 ";
      java.util.Map<List<Long>, Integer> counted = new java.util.HashMap<>();
      for (List<Object> row :
          InMemoryQueries.execute(
              on, InMemoryStatistics.of(on), match + "RETURN b.id, length(p)")) {
        counted.merge(List.of((Long) row.get(0), (Long) row.get(1)), 1, Integer::sum);
      }
      java.util.Map<List<Long>, Integer> tracked = new java.util.HashMap<>();
      for (List<Object> row :
          InMemoryQueries.execute(on, InMemoryStatistics.of(on), match + "RETURN b.id, p")) {
        long destination = (Long) row.get(0);
        @SuppressWarnings("unchecked")
        List<Object> rels = (List<Object>) ((NestedTestValues.Struct) row.get(1)).fields().get(1);
        long at = 0;
        for (Object element : rels) {
          List<Object> rel = ((NestedTestValues.Struct) element).fields();
          InternalId source = (InternalId) rel.get(0);
          InternalId target = (InternalId) rel.get(1);
          assertEquals(at, source.offset(), "a walk from a: " + row);
          int k = (int) ((InternalId) rel.get(3)).offset();
          assertEquals(edges[k][0], source.offset(), "_SRC of edge " + k);
          assertEquals(edges[k][1], target.offset(), "_DST of edge " + k);
          at = target.offset();
        }
        assertEquals(destination, at, "the walk ends at b: " + row);
        tracked.merge(List.of(destination, (long) rels.size()), 1, Integer::sum);
      }
      // Hand count from 0: length 1 two walks to 1; length 2 two to 2; length 3 two each to 1, 2
      // and 3.
      assertEquals(
          java.util.Map.of(
              List.of(1L, 1L),
              2,
              List.of(2L, 2L),
              2,
              List.of(1L, 3L),
              2,
              List.of(2L, 3L),
              2,
              List.of(3L, 3L),
              2),
          counted);
      assertEquals(counted, tracked);
    }
  }

  /** Parallel 0->1 edges, the cycle 1->2->1, a self loop on 2, 2->3 and 3->0, in _ID order. */
  private static final int[][] CYCLIC_EDGES = {
    {0, 1}, {0, 1}, {1, 2}, {2, 1}, {2, 2}, {2, 3}, {3, 0}
  };

  /** Nodes {@code P} 0 to 3 and the {@link #CYCLIC_EDGES} as {@code R} with {@code w} = _ID. */
  private static InMemoryTables cyclicGraph() {
    CatalogSnapshot catalog =
        new TestCatalog()
            .node("P", "id", property("id", LogicalTypeId.INT64))
            .rel("R", "P", "P", property("w", LogicalTypeId.INT64))
            .build();
    InMemoryTables.Builder builder = InMemoryTables.builder(catalog);
    builder.column("P", "id", 0L, 1L, 2L, 3L);
    for (int k = 0; k < CYCLIC_EDGES.length; k++) {
      builder.edge("R", CYCLIC_EDGES[k][0], CYCLIC_EDGES[k][1], (long) k);
    }
    return builder.build();
  }

  /**
   * Change 114 scenario "Values with trail and acyclic": over the cyclic graph with 1 and 3
   * workers, the TRAIL and ACYCLIC path values of length 1 to 3 equal the walks that pass the
   * semantic's enumeration rule. {@code is_trail} is true on every TRAIL row. The ACYCLIC rule
   * never compares the last two nodes, so {@code is_acyclic}, which compares every node, is false
   * on the ACYCLIC rows whose last node repeats an earlier one, as in native's {@code
   * path-likes-acyclic} capture.
   */
  @Test
  void trailAndAcyclicPathValuesAreTheWalksOfTheirSemantic() {
    try (InMemoryTables graph = cyclicGraph()) {
      InMemoryStorage on = InMemoryStorage.of(graph);
      for (int threads : new int[] {1, 3}) {
        List<List<Object>> walks = sorted(on, threads, "MATCH p = (a:P)-[:R*1..3]->(b:P)");
        List<List<Object>> trails = new ArrayList<>();
        List<List<Object>> acyclic = new ArrayList<>();
        for (List<Object> walk : walks) {
          if (walk.get(1).equals(Boolean.TRUE)) trails.add(walk);
          if (passesAcyclicRule(walk.get(0))) acyclic.add(walk);
        }
        List<List<Object>> trailRows =
            sorted(on, threads, "MATCH p = (a:P)-[:R* TRAIL 1..3]->(b:P)");
        assertEquals(trails, trailRows, "TRAIL with " + threads + " threads");
        assertTrue(trailRows.size() < walks.size(), "TRAIL drops some walks");
        List<List<Object>> acyclicRows =
            sorted(on, threads, "MATCH p = (a:P)-[:R* ACYCLIC 1..3]->(b:P)");
        assertEquals(acyclic, acyclicRows, "ACYCLIC with " + threads + " threads");
        assertTrue(acyclicRows.size() < walks.size(), "ACYCLIC drops some walks");
        assertTrue(
            acyclicRows.stream().anyMatch(row -> row.get(2).equals(Boolean.FALSE)),
            "some ACYCLIC row repeats its last node, so is_acyclic is false");
      }
    }
  }

  /**
   * The acyclic enumeration rule of the recursive-runtime spec: no two of {@code v0 … v(L-2)} are
   * equal. Nodes come from the path's relationships, which follow the forward pattern.
   */
  private static boolean passesAcyclicRule(Object path) {
    @SuppressWarnings("unchecked")
    List<Object> rels = (List<Object>) ((NestedTestValues.Struct) path).fields().get(1);
    List<Long> nodes = new ArrayList<>();
    for (Object element : rels) {
      nodes.add(((InternalId) ((NestedTestValues.Struct) element).fields().get(0)).offset());
    }
    nodes.removeLast();
    return new java.util.HashSet<>(nodes).size() == nodes.size();
  }

  /** {@code match} returning the path and its two checks, sorted. */
  private static List<List<Object>> sorted(InMemoryStorage on, int threads, String match) {
    String query = match + " RETURN p, is_trail(p), is_acyclic(p)";
    List<List<Object>> rows =
        new ArrayList<>(
            InMemoryQueries.execute(
                on,
                InMemoryQueries.map(on, InMemoryStatistics.of(on), query),
                io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions.withThreads(
                    threads)));
    rows.sort(Comparator.comparing(Object::toString));
    return rows;
  }
}
