package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule.Placement;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import java.util.Optional;

/**
 * The built-in opt-in rule that makes {@code JoinOrder} cost its candidate plans by native's sum of
 * cardinalities with semi-masked probe pipelines at their masked share ({@link
 * SemiMaskedNativeCostModel}). Like {@link BatchAndByteJoinCost}, its effect is the cost model of
 * the join-order step, which {@link OptimizerRules#sequence()} configures when the rule runs; its
 * own pass, placed before {@code JoinOrder}, changes no plan and only records the choice in the
 * trace. With {@code BatchAndByteJoinCost} also on, that profile, which credits the same share,
 * costs join order.
 */
final class SemiMaskedJoinCost implements OptimizerRule {

  @Override
  public String name() {
    return "SemiMaskedJoinCost";
  }

  @Override
  public Optional<Placement> placement() {
    return Optional.of(Placement.before("JoinOrder"));
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    context.reason("join order costs semi-masked probe pipelines at their masked share");
    return root;
  }
}
