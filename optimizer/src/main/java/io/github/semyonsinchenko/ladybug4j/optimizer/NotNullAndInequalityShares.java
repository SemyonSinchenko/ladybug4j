package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule.Placement;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import java.util.Optional;

/**
 * The built-in opt-in rule that makes {@code JoinOrder} estimate its candidate plans with {@code IS
 * NOT NULL} keeping 0.9 of its input and {@code <>} keeping one minus one over the distinct count
 * of its property, the shares of {@link CardinalityEstimator#rows} estimates, instead of native's
 * 0.1 for any non-equality predicate. Its effect is the estimator of the join-order step's cost
 * model, which {@link OptimizerRules#sequence()} configures when the rule runs; its own pass,
 * placed before {@code JoinOrder}, changes no plan. Estimates attached to the final plan stay
 * native's.
 */
final class NotNullAndInequalityShares implements OptimizerRule {

  @Override
  public String name() {
    return "NotNullAndInequalityShares";
  }

  @Override
  public Optional<Placement> placement() {
    return Optional.of(Placement.before("JoinOrder"));
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    context.reason("join order estimates IS NOT NULL at 0.9 and <> at 1 - 1/distinct");
    return root;
  }
}
