package io.github.semyonsinchenko.ladybug4j.main.planner;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;

/**
 * Native's shortest-path kinds end to end through {@link InMemoryQueries}, against an independent
 * reference that enumerates every simple path within the upper bound over the test's own edge list,
 * applies the relationship predicate to every edge and the node predicate to every intermediate
 * node, and keeps per destination the paths of the fewest hops or of the lowest total weight.
 * {@code ALL} kinds must return exactly those paths; the single kinds exactly one of them per
 * source and destination.
 */
class ShortestPathQueriesTest {

  private record Edge(long eid, int from, int to, double w) {}

  /** Node 2 fails {@code x = 1}; node 5 is unreachable; edge 5 is parallel to edge 0. */
  private static final List<Edge> EDGES =
      List.of(
          new Edge(0, 0, 1, 1),
          new Edge(1, 0, 2, 5),
          new Edge(2, 1, 3, 1),
          new Edge(3, 2, 3, 1),
          new Edge(4, 1, 2, 1),
          new Edge(5, 0, 1, 1),
          new Edge(6, 3, 4, 2),
          new Edge(7, 4, 0, 1),
          new Edge(8, 3, 3, 0),
          new Edge(9, 2, 4, 0));

  private static final long[] NODE_X = {1, 1, 0, 1, 1, 1};

  private static InMemoryTables tables() {
    TestCatalog catalog =
        new TestCatalog()
            .node(
                "N", "id", property("id", LogicalTypeId.INT64), property("x", LogicalTypeId.INT64))
            .rel(
                "E",
                "N",
                "N",
                TestCatalog.StoredDirections.BOTH,
                TestCatalog.Multiplicity.MANY,
                TestCatalog.Multiplicity.MANY,
                property("eid", LogicalTypeId.INT64),
                property("w", LogicalTypeId.DOUBLE),
                property("iw", LogicalTypeId.INT64),
                property("name", LogicalTypeId.STRING));
    Object[] ids = new Object[NODE_X.length];
    Object[] xs = new Object[NODE_X.length];
    for (int i = 0; i < NODE_X.length; i++) {
      ids[i] = (long) i;
      xs[i] = NODE_X[i];
    }
    InMemoryTables.Builder builder =
        InMemoryTables.builder(catalog).column("N", "id", ids).column("N", "x", xs);
    for (Edge edge : EDGES) {
      builder.edge("E", edge.from(), edge.to(), edge.eid(), edge.w(), (long) edge.w(), "e");
    }
    return builder.build();
  }

  // -------------------------------------------------------------------------------------------
  // The independent reference.

  private record Path(int source, int destination, List<Edge> edges) {
    double cost() {
      double cost = 0;
      for (Edge edge : edges) cost += edge.w();
      return cost;
    }
  }

  private static List<Path> simplePaths(
      int upperBound, boolean undirected, Predicate<Edge> rel, Predicate<Integer> node) {
    List<Path> paths = new ArrayList<>();
    for (int source = 0; source < NODE_X.length; source++) {
      List<Integer> nodes = new ArrayList<>(List.of(source));
      extend(source, nodes, new ArrayList<>(), upperBound, undirected, rel, node, paths);
    }
    return paths;
  }

  private static void extend(
      int source,
      List<Integer> nodes,
      List<Edge> edges,
      int upperBound,
      boolean undirected,
      Predicate<Edge> rel,
      Predicate<Integer> node,
      List<Path> paths) {
    int current = nodes.getLast();
    if (!edges.isEmpty()) paths.add(new Path(source, current, List.copyOf(edges)));
    if (edges.size() == upperBound) return;
    // The node predicate holds for intermediate nodes only: a failing node ends a path.
    if (!edges.isEmpty() && !node.test(current)) return;
    for (Edge edge : EDGES) {
      if (!rel.test(edge)) continue;
      for (int side = 0; side < (undirected ? 2 : 1); side++) {
        int from = side == 0 ? edge.from() : edge.to();
        int to = side == 0 ? edge.to() : edge.from();
        if (from != current || nodes.contains(to)) continue;
        nodes.add(to);
        edges.add(edge);
        extend(source, nodes, edges, upperBound, undirected, rel, node, paths);
        nodes.removeLast();
        edges.removeLast();
      }
    }
  }

  /** The shortest paths per source and destination, by hops or by total weight. */
  private static Map<List<Integer>, List<Path>> shortest(List<Path> paths, boolean weighted) {
    Map<List<Integer>, List<Path>> best = new HashMap<>();
    for (Path path : paths) {
      List<Integer> key = List.of(path.source(), path.destination());
      List<Path> current = best.get(key);
      double score = weighted ? path.cost() : path.edges().size();
      double previous =
          current == null
              ? Double.POSITIVE_INFINITY
              : weighted ? current.getFirst().cost() : current.getFirst().edges().size();
      if (score < previous) {
        best.put(key, new ArrayList<>(List.of(path)));
      } else if (score == previous) {
        current.add(path);
      }
    }
    return best;
  }

  private static String row(Path path, boolean weighted) {
    List<Long> eids = new ArrayList<>();
    for (Edge edge : path.edges()) eids.add(edge.eid());
    return "["
        + path.source()
        + ", "
        + path.destination()
        + ", "
        + path.edges().size()
        + (weighted ? ", " + path.cost() : "")
        + ", "
        + eids
        + "]";
  }

  // -------------------------------------------------------------------------------------------
  // Execution.

  private static List<String> execute(InMemoryStorage storage, String query, int threads) {
    PhysicalPlan plan = InMemoryQueries.map(storage, InMemoryStatistics.of(storage), query);
    List<String> rows = new ArrayList<>();
    for (List<Object> row :
        InMemoryQueries.execute(storage, plan, ExecutionOptions.withThreads(threads))) {
      List<Object> normalized = new ArrayList<>();
      for (Object value : row) {
        normalized.add(
            value instanceof Integer || value instanceof Short || value instanceof Byte
                ? ((Number) value).longValue()
                : value);
      }
      rows.add(normalized.toString());
    }
    return rows;
  }

  private static String query(String kind, String bounds, String predicate, boolean weighted) {
    return "MATCH (a:N)-[e:E* "
        + kind
        + " "
        + bounds
        + predicate
        + "]->(b:N) RETURN a.id, b.id, length(e), "
        + (weighted ? "cost(e), " : "")
        + "properties(rels(e), 'eid');";
  }

  /** Checks an ALL kind's rows exactly and a single kind's as one tied path per destination. */
  private static void check(
      InMemoryStorage storage,
      String kind,
      boolean weighted,
      String bounds,
      String predicate,
      int upperBound,
      Predicate<Edge> rel,
      Predicate<Integer> node) {
    Map<List<Integer>, List<Path>> expected =
        shortest(simplePaths(upperBound, false, rel, node), weighted);
    for (int threads : new int[] {1, 3}) {
      String all = query("ALL " + kind, bounds, predicate, weighted);
      List<String> allExpected = new ArrayList<>();
      for (List<Path> paths : expected.values()) {
        for (Path path : paths) allExpected.add(row(path, weighted));
      }
      allExpected.sort(null);
      List<String> allActual = execute(storage, all, threads);
      allActual.sort(null);
      assertEquals(allExpected, allActual, all);

      String single = query(kind, bounds, predicate, weighted);
      List<String> singleActual = execute(storage, single, threads);
      assertEquals(expected.size(), singleActual.size(), single + ": one row per destination");
      Set<String> pairs = new HashSet<>();
      for (String actual : singleActual) {
        assertTrue(allExpected.contains(actual), single + ": " + actual + " is a shortest path");
        String pair = actual.substring(0, actual.indexOf(',', actual.indexOf(',') + 1));
        assertTrue(pairs.add(pair), single + ": one path to " + pair);
      }
    }
  }

  @Test
  void unweightedKindsAgreeWithTheReference() {
    try (InMemoryTables tables = tables()) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      for (int upper : new int[] {1, 2, 3, 5}) {
        check(storage, "SHORTEST", false, "1.." + upper, "", upper, e -> true, n -> true);
      }
    }
  }

  @Test
  void weightedKindsAgreeWithTheReference() {
    try (InMemoryTables tables = tables()) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      for (int upper : new int[] {1, 2, 3, 5}) {
        check(storage, "WSHORTEST(w)", true, "1.." + upper, "", upper, e -> true, n -> true);
        check(storage, "WSHORTEST(iw)", true, "1.." + upper, "", upper, e -> true, n -> true);
      }
    }
  }

  /**
   * A node predicate holds for intermediate nodes: node 2 ({@code x = 0}) is a destination but no
   * path continues through it. A relationship predicate drops edge 1.
   */
  @Test
  void predicatesRestrictTheSearch() {
    try (InMemoryTables tables = tables()) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      String nodePredicate = " (r, n | WHERE n.x = 1)";
      String relPredicate = " (r, n | WHERE r.eid <> 1)";
      for (String kind : new String[] {"SHORTEST", "WSHORTEST(w)"}) {
        boolean weighted = kind.startsWith("W");
        check(storage, kind, weighted, "1..4", nodePredicate, 4, e -> true, n -> NODE_X[n] == 1);
        check(storage, kind, weighted, "1..4", relPredicate, 4, e -> e.eid() != 1, n -> true);
      }
    }
  }

  @Test
  void undirectedShortestPaths() {
    try (InMemoryTables tables = tables()) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      Map<List<Integer>, List<Path>> expected =
          shortest(simplePaths(3, true, e -> true, n -> true), false);
      List<String> rows = new ArrayList<>();
      for (List<Path> paths : expected.values()) {
        for (Path path : paths) {
          rows.add(
              "[" + path.source() + ", " + path.destination() + ", " + path.edges().size() + "]");
        }
      }
      rows.sort(null);
      List<String> actual =
          execute(
              storage,
              "MATCH (a:N)-[e:E* ALL SHORTEST 1..3]-(b:N) RETURN a.id, b.id, length(e);",
              1);
      actual.sort(null);
      assertEquals(rows, actual);
    }
  }

  /**
   * One undirected shortest path per destination has the shortest length, with and without a node
   * predicate: the search may expand levels bottom-up, which records one parent per node.
   * Undirected path elements are not supported, so the rows carry lengths only; the graph module's
   * runtime tests check the parent edges.
   */
  @Test
  void undirectedSingleShortestPathsHaveTheShortestLength() {
    try (InMemoryTables tables = tables()) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      String[] predicates = {"", " (r, n | WHERE n.x = 1)"};
      for (int p = 0; p < predicates.length; p++) {
        Predicate<Integer> node = p == 0 ? n -> true : n -> NODE_X[n] == 1;
        Map<List<Integer>, List<Path>> expected =
            shortest(simplePaths(4, true, e -> true, node), false);
        List<String> rows = new ArrayList<>();
        for (List<Path> paths : expected.values()) {
          Path path = paths.getFirst();
          rows.add(
              "[" + path.source() + ", " + path.destination() + ", " + path.edges().size() + "]");
        }
        rows.sort(null);
        String single =
            "MATCH (a:N)-[e:E* SHORTEST 1..4"
                + predicates[p]
                + "]-(b:N) RETURN a.id, b.id, length(e);";
        for (int threads : new int[] {1, 3}) {
          List<String> actual = execute(storage, single, threads);
          actual.sort(null);
          assertEquals(rows, actual, single);
        }
      }
    }
  }

  /** Native {@code bindVariableLengthRelBound} and the weight checks, with native's texts. */
  @Test
  void bindingErrorsUseNativeTexts() {
    try (InMemoryTables tables = tables()) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      String[][] cases = {
        {
          "MATCH (a:N)-[e:E* SHORTEST 2..3]->(b:N) RETURN b.id;",
          "Binder exception: Lower bound of shortest/all_shortest path must be 1."
        },
        {
          "MATCH (a:N)-[e:E* ALL SHORTEST 0..3]->(b:N) RETURN b.id;",
          "Binder exception: Lower bound of shortest/all_shortest path must be 1."
        },
        {
          "MATCH (a:N)-[e:E* WSHORTEST(w) 2..3]->(b:N) RETURN b.id;",
          "Binder exception: Lower bound of weighted shortest path must be 1."
        },
        {
          "MATCH (a:N)-[e:E* WSHORTEST(name) 1..3]->(b:N) RETURN b.id;",
          "Binder exception: STRING weight type is not supported for weighted shortest path."
        },
        {
          "MATCH (a:N)-[e:E* SHORTEST 1..3]->(b:N) RETURN cost(e);",
          "Binder exception: Cost function is not defined for e"
        },
      };
      for (String[] c : cases) {
        RuntimeException failure =
            assertThrows(RuntimeException.class, () -> execute(storage, c[0], 1), c[0]);
        assertEquals(c[1], failure.getMessage(), c[0]);
      }
    }
  }

  /**
   * Native {@code checkWeight}: a negative weight fails at run time, naming the destinations
   * variant when the path is not used and the paths variant when it is.
   */
  @Test
  void negativeWeightsFailWithNativesRuntimeText() {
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
                property("w", LogicalTypeId.INT64));
    try (InMemoryTables tables =
        InMemoryTables.builder(catalog)
            .column("N", "id", 0L, 1L, 2L)
            .edge("E", 0, 1, 2L)
            .edge("E", 1, 2, -1L)
            .build()) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      String[][] cases = {
        {
          "MATCH (a:N)-[e:E* WSHORTEST(w)]->(b:N) RETURN b.id, cost(e);", "WEIGHTED_SP_DESTINATIONS"
        },
        {"MATCH p = (a:N)-[e:E* WSHORTEST(w)]->(b:N) RETURN p;", "WEIGHTED_SP_PATHS"},
        {"MATCH (a:N)-[e:E* ALL WSHORTEST(w)]->(b:N) RETURN b.id;", "ALL_WEIGHTED_SP_PATHS"},
      };
      for (String[] c : cases) {
        RuntimeException failure =
            assertThrows(RuntimeException.class, () -> execute(storage, c[0], 1), c[0]);
        assertTrue(
            failure
                .getMessage()
                .contains("Found negative weight -1. This is not a supported weight for " + c[1]),
            c[0] + ": " + failure.getMessage());
      }
    }
  }

  /** Planner scenario "Explain shows the kind". */
  @Test
  void explainShowsTheKindAndWeight() {
    try (InMemoryTables tables = tables()) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      String query = "MATCH (a:N)-[e:E* ALL WSHORTEST(w) 1..3]->(b:N) RETURN b.id, cost(e);";
      String logical = InMemoryQueries.plan(storage, query).explain();
      assertTrue(logical.contains("*1..3 ALL_WEIGHTED_SHORTEST(w)]"), logical);
      String physical =
          InMemoryQueries.map(storage, InMemoryStatistics.of(storage), query).explain();
      assertTrue(physical.contains("search=ALL_WEIGHTED_SHORTEST weight=w"), physical);
    }
  }

  @Test
  void unreachableAndOutOfBoundDestinationsHaveNoRow() {
    try (InMemoryTables tables = tables()) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      // Node 5 has no edge; node 3 is 2 hops from node 0, out of the bound 1.
      assertEquals(
          List.of(),
          execute(
              storage,
              "MATCH (a:N {id: 0})-[e:E* SHORTEST 1..1]->(b:N) WHERE b.id = 3 OR b.id = 5 RETURN"
                  + " b.id;",
              1));
      assertEquals(
          List.of("[3, 2]"),
          execute(
              storage,
              "MATCH (a:N {id: 0})-[e:E* SHORTEST 1..2]->(b:N) WHERE b.id = 3 RETURN b.id,"
                  + " length(e);",
              1));
    }
  }
}
