package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule.Placement;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import java.util.Optional;

/**
 * The built-in opt-in rule that makes {@code JoinOrder} estimate a filter {@code NOT (a)-[r]-(b)}
 * between two bound nodes by the edge's pair density: it keeps {@code 1 - edges(r) / (|a| * |b|)}
 * of its input instead of native's fixed 0.1 for a predicate without statistics. Its own pass,
 * placed before {@code JoinOrder}, changes no plan; estimates attached to the final plan stay
 * native's.
 */
final class NegatedEdgeDensity implements OptimizerRule {

  @Override
  public String name() {
    return "NegatedEdgeDensity";
  }

  @Override
  public Optional<Placement> placement() {
    return Optional.of(Placement.before("JoinOrder"));
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    context.reason("join order estimates negated edges by their pair density");
    return root;
  }
}
