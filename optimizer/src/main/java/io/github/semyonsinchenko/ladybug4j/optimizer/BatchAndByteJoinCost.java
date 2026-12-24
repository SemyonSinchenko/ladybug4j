package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;

/**
 * The built-in opt-in rule that makes {@code JoinOrder} cost its candidate plans by estimated
 * batches, rows and hash-table bytes ({@link BatchByteCostModel}) instead of native's sum of
 * cardinalities. Its effect is the cost model of the join-order step, which {@link
 * OptimizerRules#sequence()} configures when the rule runs; the rule's own pass, placed before
 * {@code JoinOrder}, changes no plan and only records the choice in the trace.
 */
final class BatchAndByteJoinCost implements OptimizerRule {

  @Override
  public String name() {
    return "BatchAndByteJoinCost";
  }

  @Override
  public Placement placement() {
    return Placement.before("JoinOrder");
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    context.reason("join order costs estimated batches, rows and hash-table bytes");
    return root;
  }
}
