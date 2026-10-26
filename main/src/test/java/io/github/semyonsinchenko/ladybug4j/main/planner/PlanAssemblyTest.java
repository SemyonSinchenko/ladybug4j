package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.planner.CanonicalRetention;
import io.github.semyonsinchenko.ladybug4j.planner.CostBasedRetention;
import io.github.semyonsinchenko.ladybug4j.planner.EnumeratedPlans;
import io.github.semyonsinchenko.ladybug4j.planner.JoinOrderEnumerator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.PlanCostModel;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import io.github.semyonsinchenko.ladybug4j.planner.PlannerInvariantException;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/** Public plan assembly and cost-based retention of complete plans (design D4, D5). */
class PlanAssemblyTest {

  /** The leaf reached through first children: the scan a left-deep plan starts from. */
  private static String startNode(LogicalOperator plan) {
    LogicalOperator current = plan;
    while (!current.children().isEmpty()) {
      current = current.children().getFirst();
    }
    return ((ScanNodeTable) current).node().internalId().rawVariableName();
  }

  /** Plans starting from a scan of {@code post} are cheap. */
  private static final PlanCostModel POST_FIRST = plan -> startNode(plan).equals("post") ? 1 : 100;

  @TestFactory
  Stream<DynamicTest> referenceGraphPlansReassembleToThePlannerOutput() {
    return IntStream.rangeClosed(1, 30)
        .mapToObj(
            query ->
                DynamicTest.dynamicTest(
                    "q%02d".formatted(query),
                    () -> {
                      BoundStatement statement = PlanEquivalenceTest.bound(query);
                      LogicalPlan assembled =
                          Planner.assemble(statement, Planner.referenceGraphPlans(statement));
                      assertEquals(Planner.plan(statement), assembled);
                      assertEquals(Planner.plan(statement).explain(), assembled.explain());
                    }));
  }

  @Test
  void postStartAlternativeAssemblesWithTheSameResults() {
    BoundStatement statement = PlanEquivalenceTest.bound(2);
    LogicalPlan reference = Planner.plan(statement);
    LogicalOperator postStart = null;
    for (LogicalOperator plan : PlanEquivalenceTest.alternatives(statement).plans()) {
      if (startNode(plan).equals("post")) {
        postStart = plan;
      }
    }
    assertTrue(postStart != null, "query 2 enumerates a plan starting from post");
    LogicalPlan assembled = Planner.assemble(statement, List.of(postStart));
    assertNotEquals(reference, assembled);
    assertEquals(reference.operator(0).type(), assembled.operator(0).type());
    assertEquals(reference.result(), assembled.result());
    var planted = PlanEquivalenceTest.planted(statement);
    for (long seed = 1; seed <= PlanEquivalenceTest.SEEDS; seed++) {
      InMemoryGraph graph =
          InMemoryGraph.random(PlanEquivalenceTest.catalog(), seed * 7919 + 2, planted);
      assertEquals(
          PlanEquivalenceTest.sorted(LogicalPlanInterpreter.execute(reference, graph)),
          PlanEquivalenceTest.sorted(LogicalPlanInterpreter.execute(assembled, graph)),
          "seed " + seed);
    }
  }

  @Test
  void wrongGraphPlansAreRejected() {
    BoundStatement statement = PlanEquivalenceTest.bound(2);
    List<LogicalOperator> otherQuery = Planner.referenceGraphPlans(PlanEquivalenceTest.bound(3));
    assertThrows(PlannerInvariantException.class, () -> Planner.assemble(statement, otherQuery));
    assertThrows(PlannerInvariantException.class, () -> Planner.assemble(statement, List.of()));
    List<LogicalOperator> twice = new ArrayList<>(Planner.referenceGraphPlans(statement));
    twice.addAll(Planner.referenceGraphPlans(statement));
    assertThrows(PlannerInvariantException.class, () -> Planner.assemble(statement, twice));
  }

  @Test
  void cheapestCompletePlanStartsFromThePreferredScan() {
    BoundStatement statement = PlanEquivalenceTest.bound(2);
    EnumeratedPlans costed =
        JoinOrderEnumerator.enumerate(statement, new CostBasedRetention(POST_FIRST)).getFirst();
    LogicalOperator cheapest = costed.plans().getFirst();
    for (LogicalOperator plan : costed.plans()) {
      if (POST_FIRST.cost(plan) < POST_FIRST.cost(cheapest)) {
        cheapest = plan;
      }
    }
    assertEquals("post", startNode(cheapest), costed.plans().toString());
    EnumeratedPlans canonical =
        JoinOrderEnumerator.enumerate(statement, new CanonicalRetention()).getFirst();
    assertTrue(canonical.plans().contains(cheapest));
    LogicalPlan assembled = Planner.assemble(statement, List.of(cheapest));
    assertEquals(cheapest, assembled.operator(1));
    var planted = PlanEquivalenceTest.planted(statement);
    for (long seed = 1; seed <= PlanEquivalenceTest.SEEDS; seed++) {
      InMemoryGraph graph =
          InMemoryGraph.random(PlanEquivalenceTest.catalog(), seed * 7919 + 2, planted);
      assertEquals(
          PlanEquivalenceTest.sorted(
              PlanEquivalenceTest.bindings(
                  costed.graph(), PlanEquivalenceTest.naiveBindings(statement, graph))),
          PlanEquivalenceTest.sorted(
              PlanEquivalenceTest.bindings(
                  costed.graph(), LogicalPlanInterpreter.rows(cheapest, graph))),
          "seed " + seed);
    }
  }
}
