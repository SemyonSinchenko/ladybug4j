package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.PlanCostModel;
import java.util.Objects;

/**
 * The native {@code v0.21.1} cost model as a {@link PlanCostModel} (design D4): scans cost nothing,
 * an extension adds its input and output cardinality, a hash join adds the probe cardinality, its
 * output, and the build penalty times the flat build key cardinality, an intersection adds the
 * probe cardinality and the build costs, and a cross product costs both cardinalities. The cost is
 * read from a {@link CardinalityEstimator.Mode#PLANNING} estimator, so join-order retention and the
 * final choice use one model. The costs attached to the final plan evaluate the same formulas over
 * {@link CardinalityEstimator.Mode#FINAL} cardinalities instead (see {@code EstimateAttach}).
 *
 * <p>Lifetime: confined to one optimization, like its estimator.
 */
public final class NativeCostModel implements PlanCostModel {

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
}
