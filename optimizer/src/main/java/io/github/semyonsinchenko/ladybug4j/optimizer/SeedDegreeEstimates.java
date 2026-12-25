package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;

/**
 * The built-in opt-in rule that makes {@code JoinOrder} estimate an extension from a single bound
 * node, such as a primary-key seed, at the geometric mean of the average and the maximum degree of
 * each direction ({@link CardinalityEstimator#seedRate}) instead of the average. Its effect is the
 * estimator of the join-order step's cost model, which {@link OptimizerRules#sequence()} configures
 * when the rule runs; its own pass, placed before {@code JoinOrder}, changes no plan. Estimates
 * attached to the final plan stay native's.
 */
final class SeedDegreeEstimates implements OptimizerRule {

  @Override
  public String name() {
    return "SeedDegreeEstimates";
  }

  @Override
  public Placement placement() {
    return Placement.before("JoinOrder");
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    context.reason("join order estimates single-node extensions at the seed degree");
    return root;
  }
}
