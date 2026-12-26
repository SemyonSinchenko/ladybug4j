package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.Factorization;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;

/** Native {@code RemoveFactorizationRewriter}: every flatten is stripped before the rewrites. */
final class RemoveFactorizationRewriter implements OptimizerRule {

  @Override
  public String name() {
    return "RemoveFactorizationRewriter";
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    return Factorization.strip(root);
  }
}
