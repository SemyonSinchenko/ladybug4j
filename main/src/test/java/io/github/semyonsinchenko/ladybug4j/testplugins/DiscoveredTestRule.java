package io.github.semyonsinchenko.ladybug4j.testplugins;

import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import java.util.Optional;

/**
 * A plugin rule the test class path declares as an {@link OptimizerRule} provider: it refuses every
 * plan, so a query shows whether discovery loaded it.
 */
public final class DiscoveredTestRule implements OptimizerRule {

  @Override
  public String name() {
    return "DiscoveredTestRule";
  }

  @Override
  public Optional<Placement> placement() {
    return Optional.of(Placement.before("FilterPushDownOptimizer"));
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    throw new IllegalStateException("discovered rule refuses every plan");
  }
}
