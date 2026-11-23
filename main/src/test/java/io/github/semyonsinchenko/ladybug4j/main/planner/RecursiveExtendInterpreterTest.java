package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.processor.testing.TestConstants;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The reference interpreter's independent DFS on native's recursive-join test graphs (task 4.6,
 * design D11): the two-cycle trail count, the three-cycle acyclic count, and the complete four-node
 * {@code knows} graph's trail and acyclic counts. The trail counts are native's; the acyclic counts
 * follow GQL ACYCLIC (change 135.17, D12), where no node repeats, the end nodes included, so they
 * are hand-counted rather than native's 1 and 54.
 */
class RecursiveExtendInterpreterTest {

  private static InMemoryGraph graph(int nodes, int[][] edges) {
    InMemoryGraph graph = new InMemoryGraph(PlanEquivalenceTest.catalog());
    List<InternalId> ids = new ArrayList<>();
    for (int i = 0; i < nodes; i++) {
      ids.add(graph.node("Person", "ID", (long) i, "firstName", "p" + i));
    }
    for (int[] edge : edges) {
      graph.edge("knows", ids.get(edge[0]), ids.get(edge[1]));
    }
    return graph;
  }

  /** The three-cycle {@code 0 -> 1 -> 2 -> 0}. */
  private static InMemoryGraph threeCycle() {
    return graph(3, new int[][] {{0, 1}, {1, 2}, {2, 0}});
  }

  /**
   * Native's complete four-node {@code knows} graph: every ordered pair but self-loops, 12 edges.
   */
  private static InMemoryGraph completeFour() {
    List<int[]> edges = new ArrayList<>();
    for (int from = 0; from < 4; from++) {
      for (int to = 0; to < 4; to++) {
        if (from != to) {
          edges.add(new int[] {from, to});
        }
      }
    }
    return graph(4, edges.toArray(int[][]::new));
  }

  private static List<List<Object>> run(InMemoryGraph graph, String query) {
    BoundStatement statement = PlannerFixtures.bind(query);
    LogicalPlan plan = Planner.plan(statement);
    assertNoPathPropertyProbe(plan);
    return LogicalPlanInterpreter.execute(plan, graph);
  }

  private static void assertNoPathPropertyProbe(LogicalPlan plan) {
    assertTrue(
        plan.operators().stream()
            .noneMatch(o -> o.type() == LogicalOperatorType.PATH_PROPERTY_PROBE),
        plan.explain());
    assertTrue(
        plan.operators().stream().anyMatch(o -> o.type() == LogicalOperatorType.RECURSIVE_EXTEND),
        plan.explain());
  }

  @Test
  void twoCycleTrailCounts() {
    InMemoryGraph graph = graph(2, new int[][] {{0, 1}, {1, 0}});
    assertEquals(
        2,
        run(
                graph,
                "MATCH (a:Person)-[:knows* TRAIL 1..3]->(b:Person)" + " WHERE a.ID = 0 RETURN b.ID")
            .size());
    assertEquals(
        1,
        run(
                graph,
                "MATCH (a:Person)-[:knows* TRAIL 2..3]->(b:Person)" + " WHERE a.ID = 0 RETURN b.ID")
            .size());
  }

  @Test
  void threeCycleAcyclicCount() {
    // The only length-3 walk returns to node 0; length 1 and 2 reach nodes 1 and 2.
    assertEquals(
        0,
        run(
                threeCycle(),
                "MATCH (a:Person)-[:knows* ACYCLIC 3..3]->(b:Person)"
                    + " WHERE a.ID = 0 RETURN b.ID")
            .size());
    assertEquals(
        List.of(List.of(1L), List.of(2L)),
        run(
                threeCycle(),
                "MATCH (a:Person)-[:knows* ACYCLIC 1..3]->(b:Person)"
                    + " WHERE a.ID = 0 RETURN b.ID")
            .stream()
            .sorted(java.util.Comparator.comparingLong(row -> (Long) row.getFirst()))
            .toList());
  }

  @Test
  void selfLoopIsNotAcyclic() {
    InMemoryGraph graph = graph(2, new int[][] {{0, 0}, {0, 1}});
    assertEquals(
        List.of(List.of(1L)),
        run(
            graph,
            "MATCH (a:Person)-[:knows* ACYCLIC 1..2]->(b:Person)" + " WHERE a.ID = 0 RETURN b.ID"));
  }

  @Test
  void completeFourNodeTrailCount() {
    assertEquals(
        24,
        run(
                completeFour(),
                "MATCH (a:Person)-[:knows* TRAIL 3..3]->(b:Person)" + " WHERE a.ID = 0 RETURN b.ID")
            .size());
  }

  @Test
  void completeFourNodeAcyclicCount() {
    // A length-4 path needs five distinct nodes; a length-3 one visits the other three in order.
    assertEquals(
        0,
        run(
                completeFour(),
                "MATCH (a:Person)-[:knows* ACYCLIC 4..4]->(b:Person)"
                    + " WHERE a.ID = 0 RETURN b.ID")
            .size());
    assertEquals(
        6,
        run(
                completeFour(),
                "MATCH (a:Person)-[:knows* ACYCLIC 3..3]->(b:Person)"
                    + " WHERE a.ID = 0 RETURN b.ID")
            .size());
  }

  @Test
  void walkCountOnCompleteFourNodes() {
    // Every hop has three choices: 3^3.
    assertEquals(
        27,
        run(
                completeFour(),
                "MATCH (a:Person)-[:knows* 3..3]->(b:Person)" + " WHERE a.ID = 0 RETURN b.ID")
            .size());
  }

  @Test
  void noPathPropertyProbeAndInterpreterAcceptsThePlan() {
    InMemoryGraph graph = completeFour();
    BoundStatement statement =
        PlannerFixtures.bind("MATCH (a:Person)-[:knows*1..2]->(b:Person) RETURN b.ID");
    LogicalPlan plan = Planner.plan(statement);
    assertNoPathPropertyProbe(plan);
    assertFalse(LogicalPlanInterpreter.execute(plan, graph).isEmpty());
  }

  /**
   * Lead review round 1 (F22): a labelled destination restricts emitted rows to the neighbour
   * node's tables, as native and the runtime do. City -> State -> Country; only the Country rows
   * survive for `(x:Country)`, though the walk passes through State.
   */
  @Test
  void labelledDestinationKeepsOnlyTheNeighbourTables() {
    TestCatalog schema =
        new TestCatalog()
            .node("City", "id", TestCatalog.property("id", LogicalTypeId.INT64))
            .node("State", "id", TestCatalog.property("id", LogicalTypeId.INT64))
            .node("Country", "id", TestCatalog.property("id", LogicalTypeId.INT64))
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
      BoundStatement statement =
          Binder.bind(
              io.github.semyonsinchenko.ladybug4j.main.binder.BinderFixtures.parse(
                  "MATCH p = (c:City)-[:CityIn|StateIn*1..3]->(x:Country) WHERE c.id = 10 "
                      + "RETURN c.id, x.id, length(p)"),
              storage.catalog(),
              FunctionRegistry.builtIn(),
              TestConstants.evaluator());
      LogicalPlan plan = Planner.plan(statement);
      InMemoryGraph graph = new InMemoryGraph(storage.catalog().catalog());
      InternalId city = graph.node("City", "id", 10L);
      InternalId state = graph.node("State", "id", 20L);
      InternalId country = graph.node("Country", "id", 30L);
      graph.edge("CityIn", city, state);
      graph.edge("StateIn", state, country);
      assertEquals(List.of(List.of(10L, 30L, 2L)), LogicalPlanInterpreter.execute(plan, graph));
    }
  }

  /** The empty recursive pattern (a false conjunct) emits no row, not even a zero-length one. */
  @Test
  void emptyRecursivePatternEmitsNoRow() {
    TestCatalog schema =
        new TestCatalog()
            .node("N", "id", TestCatalog.property("id", LogicalTypeId.INT64))
            .rel(
                "E",
                "N",
                "N",
                TestCatalog.StoredDirections.FWD,
                TestCatalog.Multiplicity.MANY,
                TestCatalog.Multiplicity.MANY);
    try (InMemoryTables tables =
        InMemoryTables.builder(schema)
            .column("N", "id", new Object[] {0L, 1L})
            .edge("E", 0, 1)
            .build()) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      BoundStatement statement =
          Binder.bind(
              io.github.semyonsinchenko.ladybug4j.main.binder.BinderFixtures.parse(
                  "MATCH p = (a:N)-[:E*0..1 (r, n | WHERE false)]->(b:N) WHERE a.id = 0 "
                      + "RETURN b.id, length(p)"),
              storage.catalog(),
              FunctionRegistry.builtIn(),
              TestConstants.evaluator());
      LogicalPlan plan = Planner.plan(statement);
      InMemoryGraph graph = new InMemoryGraph(storage.catalog().catalog());
      InternalId zero = graph.node("N", "id", 0L);
      graph.node("N", "id", 1L);
      graph.edge("E", zero, new InternalId(zero.tableId(), 1));
      assertEquals(List.of(), LogicalPlanInterpreter.execute(plan, graph));
    }
  }
}
