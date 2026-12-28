package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.optimizer.NativeCostModel;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizedPlan;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerRules;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerTrace;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.CardinalityEstimator;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.planner.CostBasedRetention;
import io.github.semyonsinchenko.ladybug4j.planner.EnumeratedPlans;
import io.github.semyonsinchenko.ladybug4j.planner.JoinOrderEnumerator;
import io.github.semyonsinchenko.ladybug4j.planner.StatementPlanning;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The greedy join-order bound of the opt-in rule {@code GreedyJoinOrderBound} (optimizer rules):
 * the bounded enumeration keeps the unbounded cheapest plan and cost, does less work on wide
 * graphs, and stays off for small graphs and for cost profiles that credit masked shares.
 */
class GreedyJoinOrderBoundTest {

  /** Acyclic shapes of at least seven variables, beside the benchmark queries. */
  static final List<String> WIDE =
      List.of(
          "MATCH (a:Person)-[:knows]->(b:Person)-[:knows]->(c:Person)-[:knows]->(d:Person)"
              + " WHERE a.firstName = 'A' RETURN count(*)",
          "MATCH (p:Person)<-[:postHasCreator]-(m:Post), (p)-[:knows]->(f:Person),"
              + " (f)<-[:postHasCreator]-(n:Post) WHERE p.firstName = 'A' RETURN count(*)",
          "MATCH (a:Person)-[:knows]->(b:Person)-[:knows]->(c:Person)-[:knows]->(d:Person)"
              + "-[:knows]->(e:Person) RETURN a.firstName, e.firstName");

  private static NativeCostModel model(BoundStatement statement) {
    PlannerStatistics statistics =
        TestStatistics.of(BenchmarkOptimizationTest.graph(statement, 0, 1));
    return new NativeCostModel(
        CardinalityEstimator.of(statement, statistics, CardinalityEstimator.Mode.PLANNING));
  }

  static List<EnumeratedPlans> enumerate(BoundStatement statement, boolean bounded) {
    NativeCostModel model = model(statement);
    return JoinOrderEnumerator.enumerate(
        StatementPlanning.of(statement), new CostBasedRetention(model), model, Set.of(), bounded);
  }

  /** The cheapest complete plan of {@code plans}, the first on ties, as the join-order step. */
  private static LogicalOperator cheapest(EnumeratedPlans plans, NativeCostModel model) {
    LogicalOperator best = null;
    long bestCost = Long.MAX_VALUE;
    for (LogicalOperator plan : plans.plans()) {
      long cost = model.cost(plan);
      if (cost < bestCost) {
        best = plan;
        bestCost = cost;
      }
    }
    return best;
  }

  private static void assertSameChoice(BoundStatement statement, String label) {
    NativeCostModel model = model(statement);
    List<EnumeratedPlans> unbounded =
        JoinOrderEnumerator.enumerate(
            StatementPlanning.of(statement), new CostBasedRetention(model), model, Set.of(), false);
    List<EnumeratedPlans> bounded =
        JoinOrderEnumerator.enumerate(
            StatementPlanning.of(statement), new CostBasedRetention(model), model, Set.of(), true);
    assertEquals(unbounded.size(), bounded.size(), label);
    for (int i = 0; i < unbounded.size(); i++) {
      LogicalOperator expected = cheapest(unbounded.get(i), model);
      LogicalOperator actual = cheapest(bounded.get(i), model);
      assertEquals(model.cost(expected), model.cost(actual), label + " graph " + i);
      assertEquals(
          new LogicalPlan(expected, statement.statementResult()).encodeJoin(),
          new LogicalPlan(actual, statement.statementResult()).encodeJoin(),
          label + " graph " + i);
    }
  }

  @Test
  void theBoundKeepsTheCheapestPlanOfEveryBenchmarkQuery() {
    for (int query = 1; query <= 30; query++) {
      assertSameChoice(PlannerFixtures.bind(PlannerFixtures.benchmarkQuery(query)), "q" + query);
    }
    for (String query : WIDE) {
      assertSameChoice(PlannerFixtures.bind(query), query);
    }
  }

  @Test
  void theBoundPrunesWideGraphsAndLeavesSmallOnesAlone() {
    int pruned = 0;
    for (String query : WIDE) {
      BoundStatement statement = PlannerFixtures.bind(query);
      pruned += enumerate(statement, true).getFirst().pruned();
      assertEquals(0, enumerate(statement, false).getFirst().pruned(), query);
    }
    assertTrue(pruned > 0, "some wide-graph candidate costs more than the greedy plan");
    BoundStatement small =
        PlannerFixtures.bind(
            "MATCH (a:Person)-[:knows]->(b:Person)-[:knows]->(c:Person) RETURN count(*)");
    EnumeratedPlans bounded = enumerate(small, true).getFirst();
    EnumeratedPlans unbounded = enumerate(small, false).getFirst();
    assertEquals(0, bounded.pruned());
    assertEquals(unbounded.candidates(), bounded.candidates(), "no greedy pass below 7 variables");
  }

  @Test
  void theRuleConfiguresTheJoinOrderStepAndKeepsThePlan() {
    BoundStatement statement = PlannerFixtures.bind(WIDE.get(2));
    PlannerStatistics statistics =
        TestStatistics.of(BenchmarkOptimizationTest.graph(statement, 0, 1));
    OptimizedPlan plain =
        Optimizer.optimize(
            statement,
            Optional.of(statistics),
            TestStatistics.SNAPSHOT,
            OptimizerRules.none().sequence());
    OptimizedPlan bounded =
        Optimizer.optimize(
            statement,
            Optional.of(statistics),
            TestStatistics.SNAPSHOT,
            OptimizerRules.none().withOptIn("GreedyJoinOrderBound").sequence());
    assertEquals(plain.plan().explain(), bounded.plan().explain());
    assertTrue(
        reasons(bounded.trace()).contains("join-order enumeration bounded by a greedy plan's cost"),
        reasons(bounded.trace()).toString());
    OptimizedPlan semiMasked =
        Optimizer.optimize(
            statement,
            Optional.of(statistics),
            TestStatistics.SNAPSHOT,
            OptimizerRules.none()
                .withOptIn("GreedyJoinOrderBound")
                .withOptIn("SemiMaskedJoinCost")
                .sequence());
    assertTrue(
        reasons(semiMasked.trace())
            .contains("greedy join-order bound skipped: the cost profile credits masked shares"));
  }

  private static List<String> reasons(OptimizerTrace trace) {
    return trace.entries().stream().flatMap(entry -> entry.reasons().stream()).toList();
  }
}
