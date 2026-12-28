package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.planner.EnumeratedPlans;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Enumeration-work budgets (planner logical query): the candidate plans cost-based join order
 * builds for the regression shapes, under the in-memory statistics of the benchmark fixtures. Work,
 * not time, is pinned, so the budget holds on any host. A change that raises a count past its
 * budget either finds why or states the new count with its reason.
 */
class EnumerationWorkBudgetTest {

  /** Candidates per benchmark query, over all its query graphs, without the greedy bound. */
  private static final Map<Integer, Integer> BENCHMARK_BUDGETS = new LinkedHashMap<>();

  static {
    BENCHMARK_BUDGETS.put(7, 1419);
    BENCHMARK_BUDGETS.put(9, 270);
    BENCHMARK_BUDGETS.put(10, 270);
    BENCHMARK_BUDGETS.put(22, 212);
    BENCHMARK_BUDGETS.put(27, 249);
    BENCHMARK_BUDGETS.put(28, 222);
    BENCHMARK_BUDGETS.put(30, 131);
  }

  /** Candidates of {@link GreedyJoinOrderBoundTest#WIDE}, in order, without the greedy bound. */
  private static final int[] WIDE_BUDGETS = {219, 205, 1058};

  private static int candidates(BoundStatement statement) {
    int total = 0;
    for (EnumeratedPlans plans : GreedyJoinOrderBoundTest.enumerate(statement, false)) {
      total += plans.candidates();
    }
    return total;
  }

  @Test
  void benchmarkQueriesStayWithinTheirBudgets() {
    for (Map.Entry<Integer, Integer> budget : BENCHMARK_BUDGETS.entrySet()) {
      int count = candidates(PlannerFixtures.bind(PlannerFixtures.benchmarkQuery(budget.getKey())));
      assertTrue(
          count <= budget.getValue(),
          "q" + budget.getKey() + " built " + count + " candidates, budget " + budget.getValue());
    }
  }

  @Test
  void wideShapesStayWithinTheirBudgets() {
    for (int i = 0; i < WIDE_BUDGETS.length; i++) {
      String query = GreedyJoinOrderBoundTest.WIDE.get(i);
      int count = candidates(PlannerFixtures.bind(query));
      assertTrue(
          count <= WIDE_BUDGETS[i],
          query + " built " + count + " candidates, budget " + WIDE_BUDGETS[i]);
    }
  }
}
