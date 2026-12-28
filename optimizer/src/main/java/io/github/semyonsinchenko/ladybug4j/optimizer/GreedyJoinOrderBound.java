package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule.Placement;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import java.util.Optional;

/**
 * The built-in opt-in rule that bounds {@code JoinOrder}'s enumeration of each query graph by the
 * cost of a greedy plan of that graph: candidates costing more are dropped, and joins whose
 * children already cost more together are never built (see {@code JoinOrderEnumerator}). It applies
 * under native's costs to graphs of at least {@code JoinOrderEnumerator.GREEDY_BOUND_MIN_VARIABLES}
 * variables without recursive relationships. Like {@link SemiMaskedJoinCost}, its effect is a
 * setting of the join-order step, which {@link OptimizerRules#sequence()} configures when the rule
 * runs; its own pass, placed before {@code JoinOrder}, changes no plan and only records the choice
 * in the trace.
 */
final class GreedyJoinOrderBound implements OptimizerRule {

  @Override
  public String name() {
    return "GreedyJoinOrderBound";
  }

  @Override
  public Optional<Placement> placement() {
    return Optional.of(Placement.before("JoinOrder"));
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    context.reason("join order bounds each graph's enumeration by a greedy plan's cost");
    return root;
  }
}
