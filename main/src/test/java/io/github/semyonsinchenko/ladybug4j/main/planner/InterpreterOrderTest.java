package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.main.binder.BinderFixtures;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The reference interpreter orders with native key ordering (change 45 design D9): nulls after
 * every value ascending and before every value descending, ties in input order.
 */
class InterpreterOrderTest {

  private static InMemoryGraph comments() {
    InMemoryGraph graph = new InMemoryGraph(BinderFixtures.benchmarkSnapshot().catalog());
    graph.node("Comment", "ID", 1L, "length", 30L);
    graph.node("Comment", "ID", 2L);
    graph.node("Comment", "ID", 3L, "length", 10L);
    graph.node("Comment", "ID", 4L);
    graph.node("Comment", "ID", 5L, "length", 20L);
    return graph;
  }

  private static List<Object> column(String query, InMemoryGraph graph, int column) {
    List<Object> values = new ArrayList<>();
    for (List<Object> row :
        LogicalPlanInterpreter.execute(Planner.plan(PlannerFixtures.bind(query)), graph)) {
      values.add(row.get(column));
    }
    return values;
  }

  @Test
  void interpreterNullPlacement() {
    InMemoryGraph graph = comments();
    assertEquals(
        List.of(3L, 5L, 1L, 2L, 4L),
        column("MATCH (c:Comment) RETURN c.ID, c.length ORDER BY c.length", graph, 0));
    assertEquals(
        List.of(2L, 4L, 1L, 5L, 3L),
        column("MATCH (c:Comment) RETURN c.ID, c.length ORDER BY c.length DESC", graph, 0));
  }

  @Test
  void interpreterTiesAreStable() {
    InMemoryGraph graph = new InMemoryGraph(BinderFixtures.benchmarkSnapshot().catalog());
    graph.node("Comment", "ID", 7L, "length", 5L);
    graph.node("Comment", "ID", 3L, "length", 5L);
    graph.node("Comment", "ID", 9L, "length", 1L);
    graph.node("Comment", "ID", 1L, "length", 5L);
    assertEquals(
        List.of(9L, 7L, 3L, 1L),
        column("MATCH (c:Comment) RETURN c.ID ORDER BY c.length", graph, 0));
    assertEquals(
        List.of(7L, 3L, 1L, 9L),
        column("MATCH (c:Comment) RETURN c.ID ORDER BY c.length DESC", graph, 0));
  }
}
