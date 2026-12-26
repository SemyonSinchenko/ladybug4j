package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.Factorization;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;

/**
 * Native {@code FactorizationRewriter}: flattens are re-inserted only where an operator's flatten
 * rule needs them, including above the semi maskers and accumulates SIP placed.
 */
final class FactorizationRewriter implements OptimizerRule {

  @Override
  public String name() {
    return "FactorizationRewriter";
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    return Factorization.reconstruct(root);
  }
}
