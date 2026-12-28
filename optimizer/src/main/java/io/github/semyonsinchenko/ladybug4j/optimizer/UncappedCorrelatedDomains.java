package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule.Placement;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import java.util.Optional;

/**
 * The built-in opt-in rule that keeps the table domains of a correlated match clause's nodes in
 * {@code JoinOrder}. Native {@code rectifyCardinality} caps the domain of each node a clause shares
 * with the plan before it at that plan's cardinality, which estimates the clause's scan of the node
 * as if the plan before masked it. The mask comes only from probe-to-build SIP on the join of the
 * clause with the plan before; when the clause's side filters, that join takes build-to-probe SIP
 * and the scan reads its whole table, so the capped estimate starts the clause from its largest
 * node. Under this rule the clause is ordered over the nodes' table domains. Like {@link
 * GreedyJoinOrderBound}, its effect is a setting of the join-order step, which {@link
 * OptimizerRules#sequence()} configures when the rule runs; its own pass changes no plan and only
 * records the choice in the trace.
 */
final class UncappedCorrelatedDomains implements OptimizerRule {

  @Override
  public String name() {
    return "UncappedCorrelatedDomains";
  }

  @Override
  public Optional<Placement> placement() {
    return Optional.of(Placement.before("JoinOrder"));
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    context.reason("join order keeps the table domains of correlated clauses' nodes");
    return root;
  }
}
