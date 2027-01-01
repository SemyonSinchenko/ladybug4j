package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.PlanRewrites;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Intersect;
import java.util.Optional;

/**
 * The opt-in rule that lets the keys of a correlated leg mask the leg's scans when join order put
 * the keys on the probe side. The keys are the expressions scan of the leg's correlated nodes,
 * which native's probe qualification ({@code isProbeSideQualified}) does not take, so the leg's
 * build scans every node of the correlated table; with the keys on the build side, native's small
 * build qualifies for build-to-probe masks instead. Which of the two tied orientations native
 * {@code v0.22.1} keeps depends on the iteration order of its subplan table, an unordered map, so
 * the rule masks the leg in the orientation native's rule leaves unmasked. It runs after {@code
 * HashJoinSIPOptimizer} and changes only joins that pass left without SIP ({@link
 * HashJoinSipOptimizer#maskFromCorrelatedKeys}). An intersection over a leg's keys, such as a
 * triangle closed between two correlated nodes, gets the same masks on its builds' scans of the key
 * nodes ({@link HashJoinSipOptimizer#maskIntersectFromCorrelatedKeys}).
 */
final class CorrelatedKeyMasks implements OptimizerRule {

  @Override
  public String name() {
    return "CorrelatedKeyMasks";
  }

  @Override
  public Optional<Placement> placement() {
    return Optional.of(Placement.after("HashJoinSIPOptimizer"));
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    return PlanRewrites.transformUp(
        root,
        operator -> {
          if (operator instanceof HashJoin join) {
            return HashJoinSipOptimizer.maskFromCorrelatedKeys(join, context);
          }
          if (operator instanceof Intersect intersect) {
            return HashJoinSipOptimizer.maskIntersectFromCorrelatedKeys(intersect, context);
          }
          return operator;
        });
  }
}
