package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;

/**
 * A native pass this stage does not implement: it returns its input unchanged. Each is used only
 * where skipping it preserves results and is disclosed as a placeholder in the support output and
 * the trace ({@link PassSequence.Status#PLACEHOLDER}).
 */
record PlaceholderPass(String name) implements OptimizerRule {

  static PlaceholderPass of(String nativeName) {
    return new PlaceholderPass(nativeName);
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    return root;
  }
}
