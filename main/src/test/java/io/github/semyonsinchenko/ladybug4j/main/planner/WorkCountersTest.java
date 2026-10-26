package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.binder.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryGraph.InternalId;
import io.github.semyonsinchenko.ladybug4j.main.planner.LogicalPlanInterpreter.Run;
import io.github.semyonsinchenko.ladybug4j.main.planner.LogicalPlanInterpreter.WorkCounters;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Interpreter work counters (design D9). */
class WorkCountersTest {

  @Test
  void countersAreHandCheckedOnASmallGraph() {
    InMemoryGraph graph = new InMemoryGraph(PlanEquivalenceTest.catalog());
    InternalId ann = graph.node("Person", "ID", 1L, "firstName", "Ann");
    InternalId bob = graph.node("Person", "ID", 2L, "firstName", "Bob");
    InternalId otherAnn = graph.node("Person", "ID", 3L, "firstName", "Ann");
    InternalId cid = graph.node("Person", "ID", 4L, "firstName", "Cid");
    graph.edge("knows", ann, bob);
    graph.edge("knows", ann, cid);
    graph.edge("knows", bob, cid);
    graph.edge("knows", otherAnn, bob);
    LogicalPlan plan =
        PlannerFixtures.plan(
            "MATCH (p:Person)-[:knows]->(q:Person) WHERE p.firstName = \"Ann\" RETURN COUNT(*)");
    // #0 PROJECTION, #1 AGGREGATE, #2 PROJECTION[], #3 EXTEND, #4 FLATTEN, #5 FILTER, #6 SCAN.
    assertEquals("E(q)Filter()S(p)", plan.encodeJoin());
    Run run = LogicalPlanInterpreter.run(plan, graph);
    assertEquals(List.of(List.of(3L)), LogicalPlanInterpreter.execute(plan, graph));
    WorkCounters counters = run.counters();
    assertArrayEquals(new long[] {1, 1, 3, 3, 2, 2, 4}, counters.rowsPerOperator());
    assertEquals(4, counters.propertyValuesRead(), "one firstName per scanned person");
    assertEquals(3, counters.edgesExpanded(), "the two Anns' knows edges");
    assertEquals(2, counters.flattenedRows());
  }

  @Test
  void countersAreDeterministic() {
    for (int query : List.of(3, 7, 30)) {
      BoundStatement statement = PlanEquivalenceTest.bound(query);
      LogicalPlan plan = Planner.plan(statement);
      InMemoryGraph graph =
          InMemoryGraph.random(
              PlanEquivalenceTest.catalog(), 7919 + query, PlanEquivalenceTest.planted(statement));
      WorkCounters first = LogicalPlanInterpreter.run(plan, graph).counters();
      assertEquals(first, LogicalPlanInterpreter.run(plan, graph).counters(), "q" + query);
      assertEquals(plan.operators().size(), first.rowsPerOperator().length);
    }
  }
}
