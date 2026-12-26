package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.CorrelatedScans;
import io.github.semyonsinchenko.ladybug4j.planner.PlanRewrites;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SipDependency;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SipDirection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SipInfo;

/**
 * Native {@code CorrelatedSubqueryUnnestSolver}: every hash join over an accumulate, the correlated
 * optional leg or subquery, gets {@code BUILD_DEPENDS_ON_PROBE} and {@code PROBE_TO_BUILD}, so the
 * accumulate finishes before the build side's expressions scan reads it. Native checks no join
 * type. Its semi-mask position is kept, so a planner prohibition survives. The link from each
 * expressions scan to its accumulate is derived, not stored ({@link CorrelatedScans}); the pass
 * checks that every scan has one.
 */
final class CorrelatedSubqueryUnnestSolver implements OptimizerRule {

  @Override
  public String name() {
    return "CorrelatedSubqueryUnnestSolver";
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    LogicalOperator solved =
        PlanRewrites.transformUp(
            root,
            operator -> {
              if (!(operator instanceof HashJoin join)
                  || CorrelatedScans.outerAccumulate(join) == null) {
                return operator;
              }
              SipInfo sip =
                  new SipInfo(
                      join.sipInfo().position(),
                      SipDependency.BUILD_DEPENDS_ON_PROBE,
                      SipDirection.PROBE_TO_BUILD);
              if (sip.equals(join.sipInfo())) {
                return operator;
              }
              context.reason(
                  Describe.operator(join) + ": build side reads the probe side's accumulate");
              return join.withSipInfo(sip);
            });
    CorrelatedScans.link(solved);
    return solved;
  }
}
