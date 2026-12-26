package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;

/**
 * The cost of a subgraph plan for {@link CostBasedRetention}, native {@code LogicalPlan::getCost}.
 * Tests supply table-driven models; the optimizer supplies the estimator-backed one.
 */
public interface PlanCostModel {

  /** A non-negative cost; lower is cheaper. */
  long cost(LogicalOperator plan);
}
