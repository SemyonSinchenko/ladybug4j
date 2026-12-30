package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import java.util.Optional;

/**
 * The opt-in rule that makes {@code JoinOrder}'s native costs price an extension that reaches at
 * most one neighbour per bound node ({@link ToOneExtensions#toOne}) by its output alone ({@link
 * NativeCostModel}): native's input term counts the bound nodes the extension flattens, which a
 * to-one extension under {@link ToOneExtensions} does not. Like {@link MaskedClosingBuilds}, its
 * effect is a setting of the join-order step, which {@link OptimizerRules#sequence()} configures
 * when the rule runs; its own pass changes no plan and only records the choice in the trace.
 */
final class ToOneExtensionCosts implements OptimizerRule {

  @Override
  public String name() {
    return "ToOneExtensionCosts";
  }

  @Override
  public Optional<Placement> placement() {
    return Optional.of(Placement.before("JoinOrder"));
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    context.reason("join order costs to-one extensions by their output");
    return root;
  }
}
