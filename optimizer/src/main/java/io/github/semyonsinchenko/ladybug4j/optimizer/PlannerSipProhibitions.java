package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.planner.JoinType;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Accumulate;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Aggregate;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.CountAntiEdgeChain;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.CountExtendChain;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.CountRelTable;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.CrossProduct;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Distinct;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.DummyScan;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.EmptyResult;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.ExpressionsScan;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Extend;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Filter;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Flatten;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Intersect;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Limit;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.MultiplicityReducer;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.NodeLabelFilter;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.OrderBy;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.PathPropertyProbe;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Projection;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.QueryPrimaryKeyLookup;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.RecursiveExtend;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.SemiMasker;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.TableFunctionCall;
import io.github.semyonsinchenko.ladybug4j.planner.PlanRewrites;
import io.github.semyonsinchenko.ladybug4j.planner.SemiMaskPosition;
import io.github.semyonsinchenko.ladybug4j.planner.SipInfo;

/**
 * Ladybug4j step 0b: the SIP prohibitions native {@code appendHashJoin} and {@code appendIntersect}
 * set from planner cardinalities. A hash join whose probe exceeds {@code SIP_RATIO} times its build
 * is {@code PROHIBIT_PROBE_TO_BUILD}, except a mark join, for which native {@code appendMarkJoin}
 * sets none; so is an intersection with any build whose integer probe/build ratio exceeds {@code
 * SIP_RATIO}, as {@code v0.22.1} sets it. Skipped without usable statistics.
 */
final class PlannerSipProhibitions implements OptimizerPass {

  @Override
  public String nativeName() {
    return "PlannerSipProhibitions";
  }

  @Override
  public boolean isNative() {
    return false;
  }

  @Override
  public Status status() {
    return Status.IMPLEMENTED;
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, PassContext context) {
    if (context.planningEstimator().isEmpty()) {
      context.reason(context.statisticsState() + ": no planner prohibition");
      return root;
    }
    CardinalityEstimator estimator = context.planningEstimator().get();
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
