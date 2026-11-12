package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Extend;
import io.github.semyonsinchenko.ladybug4j.planner.LookupJoinEstimates;
import io.github.semyonsinchenko.ladybug4j.planner.PlanCostModel;
import java.util.List;
import java.util.Objects;
import java.util.OptionalDouble;

/**
 * The native {@code v0.22.1} cost model as a {@link PlanCostModel} (design D4): scans cost nothing,
 * an extension adds its input and output cardinality, a hash join adds the probe cardinality, its
 * output, and the build penalty times the flat build key cardinality, an intersection adds the
 * probe cardinality and the build costs, a cross product costs both cardinalities, and a
 * primary-key lookup join adds its probes to the outer cost. The model also supplies the planning
 * estimates of the enumerator's lookup-join candidate and hash-join cost gate ({@link
 * LookupJoinEstimates}). The cost is read from a {@link CardinalityEstimator.Mode#PLANNING}
 * estimator, so join-order retention and the final choice use one model. The costs attached to the
 * final plan evaluate the same formulas over {@link CardinalityEstimator.Mode#FINAL} cardinalities
 * instead (see {@code EstimateAttach}).
 *
 * <p>Lifetime: confined to one optimization, like its estimator.
 */
public final class NativeCostModel implements PlanCostModel, LookupJoinEstimates {

  /** Native {@code PlannerKnobs::RECURSIVE_EXTEND_SOURCE_COST}. */
  public static final long RECURSIVE_EXTEND_SOURCE_COST = 1000;

  private final CardinalityEstimator estimator;

  public NativeCostModel(CardinalityEstimator estimator) {
    this.estimator = Objects.requireNonNull(estimator, "estimator");
    if (estimator.mode() != CardinalityEstimator.Mode.PLANNING) {
      throw new IllegalArgumentException("join order is costed with planning estimates");
    }
  }

  @Override
  public long cost(LogicalOperator plan) {
    return estimator.cost(plan);
  }

  @Override
  public long cardinality(LogicalOperator plan) {
    return estimator.cardinality(plan);
  }

  @Override
  public long hashJoinCandidateCost(
      LogicalOperator probe, LogicalOperator build, List<PropertyExpression> keys) {
    return estimator.hashJoinCandidateCost(probe, build, keys);
  }

  @Override
  public OptionalDouble extendFanoutUncertainty(Extend extend) {
    return estimator.extendFanoutUncertainty(extend);
  }
}
