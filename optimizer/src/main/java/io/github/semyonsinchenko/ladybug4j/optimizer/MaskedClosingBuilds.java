package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule.Placement;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import java.util.Optional;

/**
 * The built-in rule, on by default, that makes {@code JoinOrder}'s native costs count the build of
 * a two-key cycle-closing hash join at the share probe-to-build masks keep ({@link
 * NativeCostModel}). Native prices that build whole: closing a membership edge {@code (forum,
 * person)} after a selective probe costs the full relationship, so join order prefers expanding the
 * relationship early and joining the selective side late. The credit applies only where the SIP
 * optimizer would mask the build: a bare scan of a key node under extensions, no build-to-probe
 * mask, and a selective probe smaller than the build. Like {@link UncappedCorrelatedDomains}, its
 * effect is a setting of the join-order step, which {@link OptimizerRules#sequence()} configures
 * when the rule runs; its own pass changes no plan and only records the choice in the trace. The
 * opt-in cost profiles ({@code BatchAndByteJoinCost}, {@code SemiMaskedJoinCost}) take precedence.
 */
final class MaskedClosingBuilds implements OptimizerRule {

  @Override
  public String name() {
    return "MaskedClosingBuilds";
  }

  @Override
  public Optional<Placement> placement() {
    return Optional.of(Placement.before("JoinOrder"));
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    context.reason("join order counts probe-masked closing builds at their masked share");
    return root;
  }
}
