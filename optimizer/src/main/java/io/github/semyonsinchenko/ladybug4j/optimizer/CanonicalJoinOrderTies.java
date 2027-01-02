package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule.Placement;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import java.util.Optional;

/**
 * The opt-in rule that makes {@code JoinOrder} break cost ties by {@link CanonicalTieOrder} instead
 * of by enumeration order, which follows the order the query writes its patterns in: subgraph
 * retention, the greedy pass and the final choice keep the plan the order puts first, and a hash
 * join whose candidate cost equals the subgraph's maximum cost is offered too. Like {@link
 * EmptyListCosts}, its effect is a setting of the join-order step; its own pass changes no plan and
 * only records the choice in the trace.
 */
final class CanonicalJoinOrderTies implements OptimizerRule {

  @Override
  public String name() {
    return "CanonicalJoinOrderTies";
  }

  @Override
  public Optional<Placement> placement() {
    return Optional.of(Placement.before("JoinOrder"));
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    context.reason("join order breaks cost ties by estimated rows, then join encoding");
    return root;
  }
}
