package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule.Placement;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import java.util.Optional;

/**
 * The built-in rule, on by default and switched off by name, that keeps native's cap on a
 * correlated match clause's node domains in {@code JoinOrder} only where the plan before masks the
 * clause. Native {@code rectifyCardinality} caps the domain of each node a clause shares with the
 * plan before it at that plan's cardinality, which is right when the join of the clause with the
 * plan before takes probe-to-build SIP, so that the plan before masks the clause's scans. Under
 * this rule the join-order step plans each such clause capped on a copy of its estimator, predicts
 * that join's SIP direction by running the SIP passes on a copy of the plan through the clause, and
 * keeps the cap for probe-to-build. Otherwise it plans the clause uncapped the same way: a clause
 * masked neither way is ordered over its nodes' table domains, as {@link UncappedCorrelatedDomains}
 * orders every clause, and a clause masked only uncapped drops the cap only when the mask is
 * selective (the plan before times {@code SIP_RATIO} below the smallest correlated domain). That
 * rule, switched on, takes precedence. Like it, its own pass changes no plan and only records the
 * choice in the trace.
 */
final class MaskedCorrelatedDomains implements OptimizerRule {

  @Override
  public String name() {
    return "MaskedCorrelatedDomains";
  }

  @Override
  public Optional<Placement> placement() {
    return Optional.of(Placement.before("JoinOrder"));
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    context.reason(
        "join order caps correlated clauses' node domains only where the plan before masks them");
    return root;
  }
}
