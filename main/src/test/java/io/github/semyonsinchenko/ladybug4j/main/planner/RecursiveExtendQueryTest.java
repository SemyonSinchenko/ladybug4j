package io.github.semyonsinchenko.ladybug4j.main.planner;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.planner.SemiMaskTargetType;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.Pipeline;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;

/**
 * The recursive extend end to end through {@link InMemoryQueries}, against an independent plain
 * Java DFS reference over the in-memory edge list: bounds 0, 1, k and 30, cycles, self-loops,
 * parallel edges, every direction, empty results, multiplicity, three node tables across two
 * relationship tables, a predicate over a property missing from one table, deleted sources, and
 * worker counts 1, 2 and 8. The reference shares nothing with the runtime: it walks the test's own
 * edge list, applies the semantic and predicates itself, and counts rows.
 */
class RecursiveExtendQueryTest {

  // -------------------------------------------------------------------------------------------
  // The independent reference.

  private record Node(long table, long offset) {}

  private enum Direction {
    FWD,
    BWD,
    BOTH
  }

  private enum Semantic {
    WALK,
    TRAIL,
    ACYCLIC
  }

  private record Edge(int index, Node from, Node to, Long weight) {}

  private static List<long[]> reference(
      List<Node> sources,
      List<Edge> edges,
      Direction direction,
      Semantic semantic,
      int lowerBound,
      int upperBound,
      Predicate<Edge> relPredicate,
      Predicate<Node> nodePredicate) {
    List<long[]> rows = new ArrayList<>();
    for (Node source : sources) {
      if (lowerBound == 0) rows.add(new long[] {source.offset(), source.offset(), 0});
      List<Node> path = new ArrayList<>();
      List<Integer> usedEdges = new ArrayList<>();
      path.add(source);
      walk(
          path,
          usedEdges,
          0,
          edges,
          direction,
          semantic,
          lowerBound,
          upperBound,
          relPredicate,
          nodePredicate,
          rows);
    }
    return rows;
  }

  private static void walk(
      List<Node> path,
      List<Integer> usedEdges,
      int depth,
      List<Edge> edges,
      Direction direction,
      Semantic semantic,
      int lowerBound,
      int upperBound,
      Predicate<Edge> relPredicate,
      Predicate<Node> nodePredicate,
      List<long[]> rows) {
    if (depth > 0 && depth >= lowerBound && nodePredicatePasses(path, nodePredicate)) {
      rows.add(new long[] {path.get(0).offset(), path.get(depth).offset(), depth});
    }
    if (depth == upperBound) return;
    Node current = path.get(depth);
    for (Edge edge : edges) {
      if (!relPredicate.test(edge)) continue;
      if (direction != Direction.BWD && edge.from().equals(current)) {
        expand(
            edge,
            edge.to(),
            path,
            usedEdges,
            depth,
            edges,
            direction,
            semantic,
            lowerBound,
            upperBound,
            relPredicate,
            nodePredicate,
            rows);
      }
      if (direction != Direction.FWD && edge.to().equals(current)) {
        expand(
            edge,
            edge.from(),
            path,
            usedEdges,
            depth,
            edges,
            direction,
            semantic,
            lowerBound,
            upperBound,
            relPredicate,
            nodePredicate,
            rows);
      }
    }
  }

  private static void expand(
      Edge edge,
      Node next,
      List<Node> path,
      List<Integer> usedEdges,
      int depth,
      List<Edge> edges,
      Direction direction,
      Semantic semantic,
      int lowerBound,
      int upperBound,
      Predicate<Edge> relPredicate,
      Predicate<Node> nodePredicate,
      List<long[]> rows) {
    if (semantic == Semantic.TRAIL && usedEdges.contains(edge.index())) return;
    path.add(next);
    usedEdges.add(edge.index());
    if (semanticPasses(path, semantic)) {
      walk(
          path,
          usedEdges,
          depth + 1,
          edges,
          direction,
          semantic,
          lowerBound,
          upperBound,
          relPredicate,
          nodePredicate,
          rows);
    }
    usedEdges.remove(usedEdges.size() - 1);
    path.remove(path.size() - 1);
  }

  private static boolean nodePredicatePasses(List<Node> path, Predicate<Node> nodePredicate) {
    for (int i = 1; i < path.size() - 1; i++) {
      if (!nodePredicate.test(path.get(i))) return false;
    }
    return true;
  }

  private static boolean semanticPasses(List<Node> path, Semantic semantic) {
    if (semantic == Semantic.WALK) return true;
    if (semantic == Semantic.ACYCLIC) {
      // GQL ACYCLIC (change 135.17, D12): every node distinct, the end nodes included.
      int last = path.size() - 1;
      for (int i = 0; i <= last; i++) {
        for (int j = i + 1; j <= last; j++) {
          if (path.get(i).equals(path.get(j))) return false;
        }
      }
    }
    return true;
  }

  private static List<List<Object>> expected(List<long[]> rows) {
    List<List<Object>> expected = new ArrayList<>(rows.size());
    for (long[] row : rows) expected.add(List.of(row[0], row[1], row[2]));
    return expected;
  }

  private static List<List<Object>> canonical(List<List<Object>> rows) {
    List<List<Object>> copy = new ArrayList<>(rows.size());
    for (List<Object> row : rows) {
      List<Object> normalized = new ArrayList<>(row.size());
      for (Object value : row) {
        normalized.add(value instanceof Number number ? (Object) number.longValue() : value);
      }
      copy.add(normalized);
    }
    copy.sort(Comparator.comparing(Object::toString));
    return copy;
  }

  // -------------------------------------------------------------------------------------------
  // Storage and execution.

  private static final List<Long> NODE_IDS = List.of(0L, 1L, 2L, 3L, 4L, 5L);
  private static final List<Long> NODE_X = java.util.Arrays.asList(1L, 1L, null, 0L, 1L, 1L);

  /** One node table {@code N}, one relationship table {@code E} stored in both directions. */
  private static TestCatalog schema() {
    return new TestCatalog()
        .node("N", "id", property("id", LogicalTypeId.INT64), property("x", LogicalTypeId.INT64))
        .rel(
            "E",
            "N",
            "N",
            TestCatalog.StoredDirections.BOTH,
            TestCatalog.Multiplicity.MANY,
            TestCatalog.Multiplicity.MANY,
            property("w", LogicalTypeId.INT64));
  }

  private static InMemoryTables.Builder graph() {
    List<Object> ids = new ArrayList<>(NODE_IDS);
    List<Object> xs = new ArrayList<>(NODE_X);
    return InMemoryTables.builder(schema())
        .column("N", "id", ids.toArray())
        .column("N", "x", xs.toArray());
  }

  private static List<Edge> edges(InMemoryTables tables) {
    // Mirrors the edge list the builder was given; the numbers are the graph below.
    return List.of(
        new Edge(0, new Node(0, 0), new Node(0, 1), 1L),
        new Edge(1, new Node(0, 0), new Node(0, 1), 2L),
        new Edge(2, new Node(0, 0), new Node(0, 2), 3L),
        new Edge(3, new Node(0, 1), new Node(0, 2), 4L),
        new Edge(4, new Node(0, 2), new Node(0, 0), 5L),
        new Edge(5, new Node(0, 2), new Node(0, 2), 6L),
        new Edge(6, new Node(0, 1), new Node(0, 3), 7L),
        new Edge(7, new Node(0, 3), new Node(0, 4), 8L),
        new Edge(8, new Node(0, 4), new Node(0, 5), 9L),
        new Edge(9, new Node(0, 5), new Node(0, 5), 10L));
  }

  private static InMemoryTables.Builder cyclic() {
    return graph()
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

  private static List<List<Object>> execute(InMemoryStorage storage, String query, int threads) {
    PhysicalPlan plan = InMemoryQueries.map(storage, InMemoryStatistics.of(storage), query);
    return InMemoryQueries.execute(storage, plan, ExecutionOptions.withThreads(threads));
  }

  private static List<Node> allSources() {
    List<Node> sources = new ArrayList<>();
    for (long id : NODE_IDS) sources.add(new Node(0, id));
    return sources;
  }

  // -------------------------------------------------------------------------------------------

  @Test
  void walkWithCyclesParallelEdgesAndSelfLoops() {
    try (InMemoryTables tables = cyclic().build()) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      for (int[] bounds : new int[][] {{0, 0}, {0, 2}, {1, 1}, {1, 2}, {2, 2}}) {
        String query =
            "MATCH p = (a:N)-[:E*"
                + bounds[0]
                + ".."
                + bounds[1]
                + "]->(b:N) RETURN a.id, b.id, length(p);";
        List<List<Object>> expected =
            expected(
                reference(
                    allSources(),
                    edges(tables),
                    Direction.FWD,
                    Semantic.WALK,
                    bounds[0],
                    bounds[1],
                    edge -> true,
                    node -> true));
        assertEquals(canonical(expected), canonical(execute(storage, query, 1)), query);
      }
    }
  }

  @Test
  void aLongBoundOverAChain() {
    try (InMemoryTables tables =
        InMemoryTables.builder(
                new TestCatalog()
                    .node("N", "id", property("id", LogicalTypeId.INT64))
                    .rel(
                        "E",
                        "N",
                        "N",
                        TestCatalog.StoredDirections.FWD,
                        TestCatalog.Multiplicity.MANY,
                        TestCatalog.Multiplicity.MANY))
            .column("N", "id", new Object[] {0L, 1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L, 10L})
            .edge("E", 0, 1)
            .edge("E", 1, 2)
            .edge("E", 2, 3)
            .edge("E", 3, 4)
            .edge("E", 4, 5)
            .edge("E", 5, 6)
            .edge("E", 6, 7)
            .edge("E", 7, 8)
            .edge("E", 8, 9)
            .edge("E", 9, 10)
            .build()) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      List<List<Object>> rows =
          execute(
              storage,
              "MATCH p = (a:N)-[:E*1..30]->(b:N) WHERE a.id = 0 RETURN b.id, length(p);",
              1);
      List<List<Object>> expected = new ArrayList<>();
      for (int i = 1; i <= 10; i++) expected.add(List.of((long) i, (long) i));
      assertEquals(canonical(expected), canonical(rows));
    }
  }

  @Test
  void trailAndAcyclicMatchTheReference() {
    try (InMemoryTables tables = cyclic().build()) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      for (String semantic : new String[] {"TRAIL", "ACYCLIC"}) {
        Semantic referenceSemantic = semantic.equals("TRAIL") ? Semantic.TRAIL : Semantic.ACYCLIC;
        String query =
            "MATCH p = (a:N)-[:E* " + semantic + " 1..3]->(b:N) RETURN a.id, b.id, length(p);";
        List<List<Object>> expected =
            expected(
                reference(
                    allSources(),
                    edges(tables),
                    Direction.FWD,
                    referenceSemantic,
                    1,
                    3,
                    edge -> true,
                    node -> true));
        assertEquals(canonical(expected), canonical(execute(storage, query, 1)), query);
      }
    }
  }

  @Test
  void everyDirectionMatchesTheReference() {
    try (InMemoryTables tables = cyclic().build()) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      String[] patterns = {"-[:E*1..2]->", "<-[:E*1..2]-", "-[:E*1..2]-"};
      Direction[] directions = {Direction.FWD, Direction.BWD, Direction.BOTH};
      for (int i = 0; i < patterns.length; i++) {
        String query = "MATCH p = (a:N)" + patterns[i] + "(b:N) RETURN a.id, b.id, length(p);";
        List<List<Object>> expected =
            expected(
                reference(
                    allSources(),
                    edges(tables),
                    directions[i],
                    Semantic.WALK,
                    1,
                    2,
                    edge -> true,
                    node -> true));
        assertEquals(
            canonical(expected), canonical(execute(storage, query, 1)), directions[i].name());
      }
    }
  }

  @Test
  void emptyResultsProduceNoRow() {
    try (InMemoryTables tables = cyclic().build()) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      assertEquals(
          List.of(),
          execute(
              storage,
              "MATCH p = (a:N)-[:E*1..3]->(b:N) WHERE a.id = 999 RETURN b.id, length(p);",
              1));
      assertEquals(
          List.of(),
          execute(
              storage,
              "MATCH p = (a:N)-[:E*1..3]->(b:N) WHERE a.id = 3 AND b.id = 0 "
                  + "RETURN b.id, length(p);",
              1));
    }
  }

  @Test
  void relationshipPredicateOverAPropertyMissingFromOneTable() {
    TestCatalog schema =
        new TestCatalog()
            .node("N", "id", property("id", LogicalTypeId.INT64))
            .rel(
                "E1",
                "N",
                "N",
                TestCatalog.StoredDirections.FWD,
                TestCatalog.Multiplicity.MANY,
                TestCatalog.Multiplicity.MANY,
                property("w", LogicalTypeId.INT64))
            .rel(
                "E2",
                "N",
                "N",
                TestCatalog.StoredDirections.FWD,
                TestCatalog.Multiplicity.MANY,
                TestCatalog.Multiplicity.MANY);
    try (InMemoryTables tables =
        InMemoryTables.builder(schema)
            .column("N", "id", new Object[] {0L, 1L, 2L, 3L})
            .edge("E1", 0, 1, 3L)
            .edge("E1", 0, 2, 6L)
            .edge("E1", 1, 3, 9L)
            .edge("E2", 0, 3)
            .edge("E2", 1, 2)
            .build()) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      List<List<Object>> rows =
          execute(
              storage,
              "MATCH p = (a:N)-[:E1|E2*1..2 (r, n | WHERE r.w > 5)]->(b:N) "
                  + "RETURN a.id, b.id, length(p);",
              1);
      assertEquals(canonical(List.of(List.of(0L, 2L, 1L), List.of(1L, 3L, 1L))), canonical(rows));
    }
  }

  @Test
  void nodePredicateKeepsOnlyPathsThroughMatchingIntermediateNodes() {
    try (InMemoryTables tables = cyclic().build()) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      String query =
          "MATCH p = (a:N)-[:E*1..3 (r, n | WHERE n.x = 1)]->(b:N) WHERE a.id = 0 "
              + "RETURN a.id, b.id, length(p);";
      List<Edge> edges = edges(tables);
      List<long[]> reference =
          reference(
              List.of(new Node(0, 0)),
              edges,
              Direction.FWD,
              Semantic.WALK,
              1,
              3,
              edge -> true,
              node ->
                  node.offset() == 0
                      || node.offset() == 1
                      || node.offset() == 4
                      || node.offset() == 5);
      assertEquals(canonical(expected(reference)), canonical(execute(storage, query, 1)));
    }
  }

  @Test
  void deletedSourcesProduceNoRow() {
    TestCatalog schema =
        new TestCatalog()
            .node("N", "id", property("id", LogicalTypeId.INT64))
            .rel(
                "E",
                "N",
                "N",
                TestCatalog.StoredDirections.FWD,
                TestCatalog.Multiplicity.MANY,
                TestCatalog.Multiplicity.MANY);
    try (InMemoryTables tables =
        InMemoryTables.builder(schema)
            .column("N", "id", new Object[] {0L, 1L, 2L})
            .edge("E", 1, 2)
            .deleted("N", 0)
            .build()) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      List<List<Object>> rows =
          execute(storage, "MATCH (a:N)-[:E*0..1]->(b:N) RETURN a.id, b.id;", 1);
      for (List<Object> row : rows) {
        assertFalse(row.getFirst().equals(0L), "the deleted source produced a row");
      }
      assertTrue(rows.stream().anyMatch(row -> row.getFirst().equals(1L)));
    }
  }

  @Test
  void emptyRecursivePatternEmitsNoRow() {
    try (InMemoryTables tables = cyclic().build()) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      assertEquals(
          List.of(),
          execute(
              storage,
              "MATCH p = (a:N)-[:E*0..1 (r, n | WHERE false)]->(b:N) WHERE a.id = 0 "
                  + "RETURN b.id, length(p);",
              1));
    }
  }

  @Test
  void threeNodeTablesAcrossTwoRelationshipTables() {
    TestCatalog schema =
        new TestCatalog()
            .node("City", "id", property("id", LogicalTypeId.INT64))
            .node("State", "id", property("id", LogicalTypeId.INT64))
            .node("Country", "id", property("id", LogicalTypeId.INT64))
            .rel(
                "CityIn",
                "City",
                "State",
                TestCatalog.StoredDirections.FWD,
                TestCatalog.Multiplicity.MANY,
                TestCatalog.Multiplicity.ONE)
            .rel(
                "StateIn",
                "State",
                "Country",
                TestCatalog.StoredDirections.FWD,
                TestCatalog.Multiplicity.MANY,
                TestCatalog.Multiplicity.ONE);
    try (InMemoryTables tables =
        InMemoryTables.builder(schema)
            .column("City", "id", new Object[] {10L, 11L})
            .column("State", "id", new Object[] {20L, 21L})
            .column("Country", "id", new Object[] {30L})
            .edge("CityIn", 0, 0)
            .edge("CityIn", 1, 1)
            .edge("StateIn", 0, 0)
            .edge("StateIn", 1, 0)
            .build()) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      List<List<Object>> rows =
          execute(
              storage,
              "MATCH p = (c:City)-[:CityIn|StateIn*1..3]->(x) WHERE c.id = 10 "
                  + "RETURN c.id, x.id, length(p);",
              1);
      assertEquals(
          canonical(List.of(List.of(10L, 20L, 1L), List.of(10L, 30L, 2L))), canonical(rows));
    }
  }

  @Test
  void workerCountsAgree() {
    try (InMemoryTables tables = cyclic().build()) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      String query = "MATCH p = (a:N)-[:E*1..2]->(b:N) RETURN a.id, b.id, length(p);";
      List<List<Object>> one = canonical(execute(storage, query, 1));
      assertEquals(one, canonical(execute(storage, query, 2)));
      assertEquals(one, canonical(execute(storage, query, 8)));
    }
  }

  @Test
  void limitKeepsTheFirstFiveRows() {
    try (InMemoryTables tables = cyclic().build()) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      List<List<Object>> rows =
          execute(storage, "MATCH (a:N)-[:E*1..2]->(b:N) RETURN b.id LIMIT 5;", 1);
      assertEquals(5, rows.size());
    }
  }

  @Test
  void recursiveExtendRunsInItsOwnPipelineBehindAFactorizedScan() {
    try (InMemoryTables tables = cyclic().build()) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      PhysicalPlan plan =
          InMemoryQueries.map(
              storage,
              InMemoryStatistics.of(storage),
              "MATCH p = (a:N)-[:E*1..2 (r, n | WHERE n.x = 1)]->(b:N) "
                  + "WHERE a.id = 0 RETURN b.id, length(p);");
      int foundRecursiveId = -1;
      for (int id = 0; id < plan.operatorCount(); id++) {
        if (plan.operator(id).type() == PhysicalOperatorType.RECURSIVE_EXTEND) {
          foundRecursiveId = id;
        }
      }
      final int recursiveId = foundRecursiveId;
      assertTrue(recursiveId >= 0, plan.explain());
      boolean iterativeAlone = false;
      boolean probeBehindScan = false;
      boolean pathMaskPipeline = false;
      for (Pipeline pipeline : plan.pipelines()) {
        if (pipeline.operators().size() == 1 && pipeline.sink().id() == recursiveId) {
          iterativeAlone = true;
        }
        for (PhysicalOperator operator : pipeline.operators()) {
          if (operator.type() == PhysicalOperatorType.TABLE_FUNCTION_CALL
              && operator.describe().contains("accumulated table of #" + recursiveId)) {
            probeBehindScan = true;
          }
          if (operator.type() == PhysicalOperatorType.SEMI_MASKER
              && operator
                  .describe()
                  .contains("targetType=" + SemiMaskTargetType.RECURSIVE_EXTEND_PATH_NODE)) {
            pathMaskPipeline = true;
          }
        }
      }
      assertTrue(iterativeAlone, plan.explain());
      assertTrue(probeBehindScan, plan.explain());
      assertTrue(pathMaskPipeline, plan.explain());
      for (Pipeline pipeline : plan.pipelines()) {
        if (pipeline.sink().id() == recursiveId) {
          assertTrue(
              pipeline.dependencies().stream()
                  .map(Pipeline::sink)
                  .map(PhysicalOperator::id)
                  .anyMatch(id -> id != recursiveId),
              "the iterative pipeline depends on its mask pipelines\n" + plan.explain());
        }
      }
    }
  }

  // -------------------------------------------------------------------------------------------
  // Lead review round 1: F15, F16 and F17.

  /** Two chained recursive extends: every first walk times every walk from its destination. */
  @Test
  void chainedRecursiveExtendsMatchTheReference() {
    try (InMemoryTables tables = cyclic().build()) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      List<Edge> edges = edges(tables);
      List<long[]> first =
          reference(
              List.of(new Node(0, 0)),
              edges,
              Direction.FWD,
              Semantic.WALK,
              1,
              2,
              e -> true,
              n -> true);
      long expected = 0;
      for (long[] walk : first) {
        expected +=
            reference(
                    List.of(new Node(0, walk[1])),
                    edges,
                    Direction.FWD,
                    Semantic.WALK,
                    1,
                    2,
                    e -> true,
                    n -> true)
                .size();
      }
      String query = "MATCH (a:N)-[:E*1..2]->(b:N)-[:E*1..2]->(c:N) WHERE a.id = 0 RETURN count(*)";
      for (int threads : new int[] {1, 2, 8}) {
        List<List<Object>> rows = execute(storage, query, threads);
        assertEquals(1, rows.size(), query);
        assertEquals(expected, ((Number) rows.getFirst().getFirst()).longValue(), query);
      }
    }
  }

  /**
   * F15 end to end: the filtered join directly under the limit can drop probe rows, so the limit
   * must not reach the extend. Pushing it would end after the first enumerated destination, which
   * the b filter drops, returning no row instead of the one matching b.
   */
  @Test
  void aFilteredOuterJoinDoesNotStarveTheLimit() {
    try (InMemoryTables tables = cyclic().build()) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      List<List<Object>> rows =
          execute(
              storage,
              "MATCH (a:N)-[:E*1..2]->(b:N) WHERE a.id = 0 AND b.id = 2 RETURN b.id LIMIT 1",
              1);
      assertEquals(List.of(List.of(2L)), rows);
    }
  }

  /**
   * F17: a TRAIL pattern over two relationship tables whose early enumerated paths end in a
   * non-output table must not spend the limit on them.
   */
  @Test
  void limitCountsOnlyOutputTableDestinations() {
    TestCatalog schema =
        new TestCatalog()
            .node("City", "id", property("id", LogicalTypeId.INT64))
            .node("State", "id", property("id", LogicalTypeId.INT64))
            .node("Country", "id", property("id", LogicalTypeId.INT64))
            .rel(
                "CityIn",
                "City",
                "State",
                TestCatalog.StoredDirections.FWD,
                TestCatalog.Multiplicity.MANY,
                TestCatalog.Multiplicity.ONE)
            .rel(
                "StateIn",
                "State",
                "Country",
                TestCatalog.StoredDirections.FWD,
                TestCatalog.Multiplicity.MANY,
                TestCatalog.Multiplicity.ONE);
    try (InMemoryTables tables =
        InMemoryTables.builder(schema)
            .column("City", "id", new Object[] {10L})
            .column("State", "id", new Object[] {20L})
            .column("Country", "id", new Object[] {30L})
            .edge("CityIn", 0, 0)
            .edge("StateIn", 0, 0)
            .build()) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      List<List<Object>> rows =
          execute(
              storage,
              "MATCH (c:City)-[:CityIn|StateIn* TRAIL 1..3]->(x:Country) WHERE c.id = 10 "
                  + "RETURN x.id LIMIT 1",
              1);
      assertEquals(List.of(List.of(30L)), rows);
    }
  }

  /**
   * F17 with more matching paths than one enumerator batch: the non-output A destinations are
   * skipped by the enumerator, so the limit yields exactly the requested number of B rows after
   * several resumed fills.
   */
  @Test
  void limitOverASubsetOfOutputTablesCountsOnlyEmittedRows() {
    TestCatalog schema =
        new TestCatalog()
            .node("A", "id", property("id", LogicalTypeId.INT64))
            .node("B", "id", property("id", LogicalTypeId.INT64))
            .rel(
                "AA",
                "A",
                "A",
                TestCatalog.StoredDirections.FWD,
                TestCatalog.Multiplicity.MANY,
                TestCatalog.Multiplicity.ONE)
            .rel(
                "AB",
                "A",
                "B",
                TestCatalog.StoredDirections.FWD,
                TestCatalog.Multiplicity.MANY,
                TestCatalog.Multiplicity.ONE);
    Object[] bs = new Object[2000];
    for (int i = 0; i < bs.length; i++) bs[i] = (long) i;
    InMemoryTables.Builder builder =
        InMemoryTables.builder(schema)
            .column("A", "id", new Object[] {0L})
            .column("B", "id", bs)
            .edge("AA", 0, 0);
    for (int target = 0; target < bs.length; target++) {
      builder.edge("AB", 0, target);
    }
    try (InMemoryTables tables = builder.build()) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      // Level 1: one A path and 2000 B paths; level 2 adds one A path and 2000 B paths.
      List<List<Object>> rows =
          execute(storage, "MATCH (a:A)-[:AA|AB*1..2]->(b:B) RETURN b.id LIMIT 3000", 1);
      assertEquals(3000, rows.size());
    }
  }
}
