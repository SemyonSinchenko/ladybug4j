package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.CardinalityEstimator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.JoinType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.CrossProduct;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Extend;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Flatten;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Intersect;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.RecursiveExtend;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalDouble;

/**
 * The join-order cost profile of the opt-in rule {@code SemiMaskedJoinCost}: native's sum of
 * cardinalities ({@link NativeCostModel}), except that below an inner hash join whose build the
 * semi-mask optimizer would let mask its probe side, the operators of the probe pipeline rooted at
 * a scan of the key's node count only the build's share of that node domain.
 *
 * <p>The share is the build's flat key tuples over the key's node domain, the smallest over the
 * keys, under the semi-mask optimizer's condition (a build with a filter or an index scan, or a
 * probe {@code SIP_RATIO} times larger than the build, both in planning cardinalities). Scaled are
 * the pipeline's own terms: an extension's input and output, a lookup join's probes, a hash join's
 * probe cardinality and output, and an intersection's probe cardinality. The builds of joins inside
 * that pipeline run in pipelines of their own and keep their full cost, as does every build
 * penalty. A cross product and a join with a recursive probe keep their native cost whole.
 * Cardinalities, and the costs attached to the final plan, stay native's.
 *
 * <p>Lifetime: confined to one optimization, like its estimator.
 */
public final class SemiMaskedNativeCostModel implements JoinOrderCostModel {

  private final CardinalityEstimator estimator;
  private final Map<LogicalOperator, Long> costs = new IdentityHashMap<>();

  public SemiMaskedNativeCostModel(CardinalityEstimator estimator) {
    this.estimator = Objects.requireNonNull(estimator, "estimator");
    if (estimator.mode() != CardinalityEstimator.Mode.PLANNING) {
      throw new IllegalArgumentException("join order is costed with planning estimates");
    }
  }

  @Override
  public long cost(LogicalOperator plan) {
    Long cached = costs.get(plan);
    if (cached != null) {
      return cached;
    }
    long cost = saturate(pipelineCost(plan, 1));
    costs.put(plan, cost);
    return cost;
  }

  @Override
  public long cardinality(LogicalOperator plan) {
    return estimator.nativeTuples(plan);
  }

  /**
   * Native {@code computeHashJoinCost} of the candidate, with the probe side and the probe
   * cardinality at the share a semi mask of {@code build} would keep.
   */
  @Override
  public long hashJoinCandidateCost(
      LogicalOperator probe, LogicalOperator build, List<PropertyExpression> keys) {
    double share = maskedShare(probe, build, keys);
    double flatBuild = estimator.joinKeyTuples(build, keys);
    double output = estimator.hashJoinOutput(probe, build, keys);
    return saturate(
        pipelineCost(probe, share)
            + estimator.cost(build)
            + share * estimator.cardinality(probe)
            + output
            + CardinalityEstimator.BUILD_PENALTY * flatBuild);
  }

  @Override
  public OptionalDouble extendFanoutUncertainty(Extend extend) {
    return estimator.extendFanoutUncertainty(extend);
  }

  /**
   * The native cost of {@code plan}'s subtree with the own terms of the operators of the pipeline
   * it ends, the chain of first children and join probe sides, at {@code share}.
   */
  private double pipelineCost(LogicalOperator plan, double share) {
    if (plan instanceof HashJoin join) {
      LogicalOperator probe = join.probe();
      while (probe instanceof Flatten flatten) {
        probe = flatten.child();
      }
      if (probe instanceof RecursiveExtend) {
        return estimator.cost(join);
      }
      double own =
          (double) estimator.cost(join)
              - estimator.cost(join.probe())
              - estimator.cost(join.build());
      double penalty =
          CardinalityEstimator.BUILD_PENALTY
              * (double) estimator.joinKeyTuples(join.build(), join.joinNodeIds());
      double probeCardinality = estimator.cardinality(join.probe());
      double output = own - penalty - probeCardinality;
      double mask = maskedShare(join);
      return share * (mask * probeCardinality + output)
          + penalty
          + estimator.cost(join.build())
          + pipelineCost(join.probe(), share * mask);
    }
    if (plan instanceof CrossProduct cross) {
      return estimator.cost(cross);
    }
    if (plan instanceof Intersect intersect) {
      double total = share * estimator.cardinality(intersect.probe());
      for (LogicalOperator build : intersect.builds()) {
        total += estimator.cost(build);
      }
      return total + pipelineCost(intersect.probe(), share);
    }
    List<LogicalOperator> children = plan.children();
    double childCosts = 0;
    double total = 0;
    for (int i = 0; i < children.size(); i++) {
      childCosts += estimator.cost(children.get(i));
      total += i == 0 ? pipelineCost(children.get(i), share) : estimator.cost(children.get(i));
    }
    return total + share * Math.max(0, estimator.cost(plan) - childCosts);
  }

  /** The share of {@code join}'s probe a build-to-probe semi mask keeps; one without a mask. */
  private double maskedShare(HashJoin join) {
    if (join.joinType() != JoinType.INNER) {
      return 1;
    }
    return maskedShare(join.probe(), join.build(), join.joinNodeIds());
  }

  private double maskedShare(
      LogicalOperator probe, LogicalOperator build, List<PropertyExpression> keys) {
    if (probe instanceof RecursiveExtend) {
      return 1;
    }
    double probeTuples = estimator.joinKeyTuples(probe, keys);
    double buildTuples = estimator.joinKeyTuples(build, keys);
    if (!HashJoinSipOptimizer.containsFilterOrIndexScan(build)
        && !(probeTuples / CardinalityEstimator.SIP_RATIO > buildTuples)) {
      return 1;
    }
    String masked = HashJoinSipOptimizer.pipelineMaskedNode(probe);
    double share = 1;
    for (PropertyExpression key : keys) {
      if (key.uniqueName().equals(masked)) {
        share = Math.min(share, buildTuples / Math.max(1, estimator.nodeDomain(key)));
      }
    }
    return share;
  }

  private static long saturate(double cost) {
    return cost >= Long.MAX_VALUE ? Long.MAX_VALUE : Math.max(0, Math.round(cost));
  }
}
