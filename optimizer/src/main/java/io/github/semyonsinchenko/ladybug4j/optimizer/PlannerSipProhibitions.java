package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.CardinalityEstimator;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.PlanRewrites;
import io.github.semyonsinchenko.ladybug4j.planner.plan.JoinType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Accumulate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Aggregate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.CountAntiEdgeChain;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.CountExtendChain;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.CountRelTable;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.CrossProduct;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Distinct;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.DummyScan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.EmptyResult;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ExpressionsScan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Extend;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Filter;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Flatten;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Intersect;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Limit;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.MultiplicityReducer;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.NodeLabelFilter;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.OrderBy;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.PathPropertyProbe;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Projection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.QueryPrimaryKeyLookup;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.RecursiveExtend;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.SemiMasker;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.TableFunctionCall;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SemiMaskPosition;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SipInfo;

/**
 * Ladybug4j step 0b: the SIP prohibitions native {@code appendHashJoin} and {@code appendIntersect}
 * set from planner cardinalities. A hash join whose probe exceeds {@code SIP_RATIO} times its build
 * is {@code PROHIBIT_PROBE_TO_BUILD}, except a mark join, for which native {@code appendMarkJoin}
 * sets none; so is an intersection with any build whose integer probe/build ratio exceeds {@code
 * SIP_RATIO}, as {@code v0.22.1} sets it. Skipped without usable statistics.
 */
final class PlannerSipProhibitions implements OptimizerRule {

  @Override
  public String name() {
    return "PlannerSipProhibitions";
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    if (context.estimator().isEmpty()) {
      context.reason(context.statisticsState() + ": no planner prohibition");
      return root;
    }
    CardinalityEstimator estimator = context.estimator().get();
    return PlanRewrites.transformUp(
        root,
        operator ->
            switch (operator) {
              case HashJoin join when join.joinType() == JoinType.MARK -> join;
              case HashJoin join -> {
                long probe = estimator.cardinality(join.probe());
                long build = estimator.cardinality(join.build());
                if (probe
                    <= CardinalityEstimator.saturatingMultiply(
                        build, CardinalityEstimator.SIP_RATIO)) {
                  yield join;
                }
                context.reason(
                    Describe.operator(join)
                        + ": probe "
                        + probe
                        + " > "
                        + CardinalityEstimator.SIP_RATIO
                        + " x build "
                        + build
                        + "; PROHIBIT_PROBE_TO_BUILD");
                yield join.withSipInfo(
                    withPosition(join.sipInfo(), SemiMaskPosition.PROHIBIT_PROBE_TO_BUILD));
              }
              case Intersect intersect -> {
                long probe = estimator.cardinality(intersect.probe());
                for (LogicalOperator build : intersect.builds()) {
                  long ratio =
                      probe / CardinalityEstimator.atLeastOne(estimator.cardinality(build));
                  if (ratio > CardinalityEstimator.SIP_RATIO) {
                    context.reason(
                        Describe.operator(intersect)
                            + ": probe/build ratio "
                            + ratio
                            + " > "
                            + CardinalityEstimator.SIP_RATIO
                            + "; PROHIBIT_PROBE_TO_BUILD");
                    yield new Intersect(
                        intersect.intersectNodeId(),
                        intersect.keyNodeIds(),
                        withPosition(intersect.sipInfo(), SemiMaskPosition.PROHIBIT_PROBE_TO_BUILD),
                        intersect.probe(),
                        intersect.builds(),
                        null);
                  }
                }
                yield intersect;
              }
              case ScanNodeTable _,
                  Extend _,
                  LogicalOperator.Unwind _,
                  RecursiveExtend _,
                  PathPropertyProbe _,
                  NodeLabelFilter _,
                  Flatten _,
                  Filter _,
                  Projection _,
                  Aggregate _,
                  Distinct _,
                  OrderBy _,
                  MultiplicityReducer _,
                  Limit _,
                  LogicalOperator.Union _,
                  CrossProduct _,
                  SemiMasker _,
                  Accumulate _,
                  CountRelTable _,
                  CountExtendChain _,
                  CountAntiEdgeChain _,
                  QueryPrimaryKeyLookup _,
                  DummyScan _,
                  TableFunctionCall _,
                  ExpressionsScan _,
                  EmptyResult _ ->
                  operator;
            });
  }

  /** Native sets only {@code SIPInfo::position}; dependency and direction stay. */
  private static SipInfo withPosition(SipInfo sipInfo, SemiMaskPosition position) {
    return new SipInfo(position, sipInfo.dependency(), sipInfo.direction());
  }
}
