package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule.Placement;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import java.util.Optional;

/**
 * The built-in opt-in rule that makes {@code JoinOrder} estimate a hash join on several node keys,
 * or an intersect of several builds, by the sampled match counts of the cycles it closes ({@link
 * ClosureCycles}). With the rule on, statistics collection also samples the simple cycles of the
 * statement's query graphs. Its own pass, placed before {@code JoinOrder}, changes no plan;
 * estimates attached to the final plan stay native's.
 */
final class ClosureSampleEstimates implements OptimizerRule {

  @Override
  public String name() {
    return "ClosureSampleEstimates";
  }

  @Override
  public Optional<Placement> placement() {
    return Optional.of(Placement.before("JoinOrder"));
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    context.reason("join order estimates read sampled cycle counts");
    return root;
  }
}
