package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Flatten;

/**
 * Removal and re-insertion of explicit flattens, at the positions of native {@code
 * RemoveFactorizationRewriter} and {@code FactorizationRewriter} in the optimizer pass order.
 * Reconstruction applies the planner's own flatten rules ({@link FlattenRules}), so {@code
 * reconstruct(strip(p))} equals every planner-produced {@code p}.
 */
public final class Factorization {

  private Factorization() {}

  /** {@code root} with every {@code FLATTEN} removed; validate it at {@code FLATTEN_FREE}. */
  public static LogicalOperator strip(LogicalOperator root) {
    return PlanRewrites.transformUp(
        root, operator -> operator instanceof Flatten flatten ? flatten.child() : operator);
  }

  /**
   * The flatten-free plan {@code root} with flattens re-inserted bottom-up: below each operator,
   * the groups its native rule needs flat, in ascending group order, probe rules before build
   * rules. Validate the result at {@code FACTORIZED}.
   */
  public static LogicalOperator reconstruct(LogicalOperator root) {
    return PlanRewrites.transformUp(root, FlattenRules::flattenChildren);
  }
}
