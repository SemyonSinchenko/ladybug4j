package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.CardinalityEstimator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.JoinType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ExpressionsScan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Extend;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Flatten;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.plan.ScanNodeTableType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SemiMaskPosition;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalDouble;

/**
 * The native {@code v0.22.1} cost model as a {@link PlanCostModel}: scans cost nothing, an
 * extension adds its input and output cardinality, a hash join adds the probe cardinality, its
 * output, and the build penalty times the flat build key cardinality, an intersection adds the
 * probe cardinality and the build costs, a cross product costs both cardinalities, and a
 * primary-key lookup join adds its probes to the outer cost. The model also supplies the planning
 * estimates of the enumerator's lookup-join candidate and hash-join cost gate ({@link
 * LookupJoinEstimates}). The cost is read from a {@link CardinalityEstimator.Mode#PLANNING}
 * estimator, so join-order retention and the final choice use one model. The costs attached to the
 * final plan evaluate the same formulas over {@link CardinalityEstimator.Mode#FINAL} cardinalities
 * instead (see {@code EstimateAttach}).
 *
 * <p>With masked closing builds on ({@link MaskedClosingBuilds}, not native), a two-key inner hash
 * join whose build is a bare scan of one key node under extensions, and to which the SIP optimizer
 * would give probe-to-build masks (no build-to-probe mask, a selective probe below the build's
 * cardinality), and whose probe reads no earlier query part, counts its build's cost and build
 * penalty only at the share of the scanned key's domain the probe names (its flat key tuples over
 * that node domain) and adds those tuples, which the SIP accumulation materializes. Every other
 * cost, the cardinalities, and the costs attached to the final plan stay native's.
 *
 * <p>Lifetime: confined to one optimization, like its estimator.
 */
public final class NativeCostModel implements JoinOrderCostModel {

  /** Native {@code PlannerKnobs::RECURSIVE_EXTEND_SOURCE_COST}. */
  public static final long RECURSIVE_EXTEND_SOURCE_COST = 1000;

  private final CardinalityEstimator estimator;
  private final boolean maskedClosingBuilds;
  private final Map<LogicalOperator, Double> maskedCosts = new IdentityHashMap<>();

  /** Native's costs. */
  public NativeCostModel(CardinalityEstimator estimator) {
    this(estimator, false);
  }

  /** Native's costs, with masked closing builds when {@code maskedClosingBuilds} is set. */
  public NativeCostModel(CardinalityEstimator estimator, boolean maskedClosingBuilds) {
    this.estimator = Objects.requireNonNull(estimator, "estimator");
    if (estimator.mode() != CardinalityEstimator.Mode.PLANNING) {
      throw new IllegalArgumentException("join order is costed with planning estimates");
    }
    this.maskedClosingBuilds = maskedClosingBuilds;
  }

  @Override
  public long cost(LogicalOperator plan) {
    return maskedClosingBuilds ? saturate(maskedCost(plan)) : estimator.cost(plan);
  }

  @Override
  public long cardinality(LogicalOperator plan) {
    return estimator.cardinality(plan);
  }

  @Override
  public long hashJoinCandidateCost(
      LogicalOperator probe, LogicalOperator build, List<PropertyExpression> keys) {
    long nativeCost = estimator.hashJoinCandidateCost(probe, build, keys);
    if (!maskedClosingBuilds) {
      return nativeCost;
    }
    return saturate(
        nativeCost
            - estimator.cost(probe)
            - estimator.cost(build)
            + maskedCost(probe)
            + maskedCost(build)
            - closingBuildCredit(probe, build, keys, estimator.planningCardinality(probe)));
  }

  @Override
  public OptionalDouble extendFanoutUncertainty(Extend extend) {
    return estimator.extendFanoutUncertainty(extend);
  }

  /** {@code plan}'s native cost with every masked closing build at its share. */
  private double maskedCost(LogicalOperator plan) {
    Double cached = maskedCosts.get(plan);
    if (cached != null) {
      return cached;
    }
    double total = estimator.cost(plan);
    for (LogicalOperator child : plan.children()) {
      total += maskedCost(child) - estimator.cost(child);
    }
    if (plan instanceof HashJoin join
        && join.joinType() == JoinType.INNER
        && join.sipInfo().position() == SemiMaskPosition.NONE) {
      total -=
          closingBuildCredit(
              join.probe(), join.build(), join.joinNodeIds(), estimator.probeCardinality(join));
    }
    maskedCosts.put(plan, total);
    return total;
  }

  /**
   * What probe-to-build masks save on a closing join's build: the build's cost and build penalty
   * beyond the share of the scanned key's domain the probe names (its flat key tuples over that
   * domain), less the probe's flat key tuples the SIP accumulation materializes. Zero when the join
   * is not a two-key join over a bare key-node scan under extensions, when the SIP optimizer would
   * not mask the build ({@code probeCardinality} is its probe cardinality), or when nothing is
   * saved.
   */
  private double closingBuildCredit(
      LogicalOperator probe,
      LogicalOperator build,
      List<PropertyExpression> keys,
      long probeCardinality) {
    if (keys.size() != 2) {
      return 0;
    }
    LogicalOperator operator = build;
    while (operator instanceof Flatten || operator instanceof Extend) {
      operator = operator.children().getFirst();
    }
    if (!(operator instanceof ScanNodeTable scan)
        || scan.scanType() != ScanNodeTableType.SCAN
        || !(keys.get(0).equals(scan.node().internalId())
            || keys.get(1).equals(scan.node().internalId()))) {
      return 0;
    }
    LogicalOperator unflattenedProbe = probe;
    while (unflattenedProbe instanceof Flatten flatten) {
      unflattenedProbe = flatten.child();
    }
    if (unflattenedProbe instanceof LogicalOperator.RecursiveExtend
        || !HashJoinSipOptimizer.probeQualified(unflattenedProbe)
        || readsEarlierPart(unflattenedProbe)) {
      return 0;
    }
    long buildCardinality = estimator.planningCardinality(build);
    // The SIP optimizer masks the probe instead when the build is this small.
    if (probeCardinality / CardinalityEstimator.SIP_RATIO > buildCardinality
        || probeCardinality >= buildCardinality) {
      return 0;
    }
    // The factorized probe cardinality counts one list per row; the accumulation and the join
    // flatten the key groups.
    double probeKeyTuples = estimator.joinKeyTuples(unflattenedProbe, keys);
    double domain = Math.max(1, estimator.nodeDomain(scan.node().internalId()));
    double share = Math.min(1, probeKeyTuples / domain);
    double penalty =
        CardinalityEstimator.BUILD_PENALTY * (double) estimator.joinKeyTuples(build, keys);
    return Math.max(0, (1 - share) * (maskedCost(build) + penalty) - probeKeyTuples);
  }

  /**
   * Whether {@code plan} reads the rows of an earlier query part: their estimate is native's cap at
   * that part's cardinality, which can be far below the rows the part yields, and a masked build
   * chosen on it trades a bounded build for a probe that can be several orders larger.
   */
  private static boolean readsEarlierPart(LogicalOperator plan) {
    if (plan instanceof ExpressionsScan) {
      return true;
    }
    for (LogicalOperator child : plan.children()) {
      if (readsEarlierPart(child)) {
        return true;
      }
    }
    return false;
  }

  private static long saturate(double cost) {
    return cost >= Long.MAX_VALUE ? Long.MAX_VALUE : Math.max(0, Math.round(cost));
  }
}
