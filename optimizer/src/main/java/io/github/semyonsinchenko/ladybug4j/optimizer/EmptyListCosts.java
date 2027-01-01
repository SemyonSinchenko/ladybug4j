package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule.Placement;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import java.util.Optional;

/**
 * The opt-in rule that makes {@code JoinOrder}, when it estimates with degree moments ({@link
 * DegreeMomentEstimates}), cost an extension by the input rows that reach it: a flat row whose list
 * from an earlier extension of the same bound node is empty ends there, so the extension and the
 * operators above it never see it. The share of rows that reach it comes from the relationship
 * statistics' active bound nodes per direction. Without {@link DegreeMomentEstimates} the rule
 * changes nothing. Like {@link ToOneExtensionCosts}, its effect is a setting of the join-order
 * step; its own pass changes no plan and only records the choice in the trace.
 */
final class EmptyListCosts implements OptimizerRule {

  @Override
  public String name() {
    return "EmptyListCosts";
  }

  @Override
  public Optional<Placement> placement() {
    return Optional.of(Placement.before("JoinOrder"));
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    context.reason("join order costs extensions by the rows whose earlier lists are not empty");
    return root;
  }
}
