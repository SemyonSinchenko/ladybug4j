package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule.Placement;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import java.util.Optional;

/**
 * The built-in opt-in rule that makes {@code JoinOrder} estimate with the degree moments of the
 * statistics: an extension from a node reached through a relationship, and a single-key hash join
 * of two sides that reach or leave the key's node through relationships, are scaled by the
 * correlation of the degrees involved, and a recursive extension over one node table is estimated
 * as walks whose later hops start from nodes reached by a hop ({@link
 * CardinalityEstimator#withCorrections(boolean, boolean, boolean)}). With the rule on, statistics
 * collection also computes the moments. Its own pass, placed before {@code JoinOrder}, changes no
 * plan; estimates attached to the final plan stay native's.
 */
final class DegreeMomentEstimates implements OptimizerRule {

  @Override
  public String name() {
    return "DegreeMomentEstimates";
  }

  @Override
  public Optional<Placement> placement() {
    return Optional.of(Placement.before("JoinOrder"));
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    context.reason("join order estimates read degree moments");
    return root;
  }
}
