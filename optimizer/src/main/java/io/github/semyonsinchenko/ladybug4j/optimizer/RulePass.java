package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.PlannerInvariantException;
import java.util.Objects;

/**
 * A configured {@link OptimizerRule} as a step of a {@link PassSequence} (change 161, design D1).
 * Any unchecked failure of the rule becomes a planner error naming the rule, with the failure as
 * its cause.
 */
final class RulePass implements OptimizerPass {

  private final OptimizerRule rule;
  private final OptimizerTrace.RuleOrigin origin;

  RulePass(OptimizerRule rule, OptimizerTrace.RuleOrigin origin) {
    this.rule = Objects.requireNonNull(rule, "rule");
    this.origin = Objects.requireNonNull(origin, "origin");
  }

  OptimizerRule rule() {
    return rule;
  }

  OptimizerTrace.RuleOrigin origin() {
    return origin;
  }

  @Override
  public String nativeName() {
    return rule.name();
  }

  @Override
  public boolean isNative() {
    return false;
  }

  @Override
  public Status status() {
    return Status.IMPLEMENTED;
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, PassContext context) {
    LogicalOperator result;
    try {
      result = rule.apply(root, context);
    } catch (RuntimeException failure) {
      throw new PlannerInvariantException(
          "optimizer rule " + rule.name() + " (" + origin.label() + ") failed: " + failure,
          failure);
    }
    if (result == null) {
      throw new PlannerInvariantException(
          "optimizer rule " + rule.name() + " (" + origin.label() + ") returned no plan");
    }
    return result;
  }
}
