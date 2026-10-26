package io.github.semyonsinchenko.ladybug4j.planner;

import java.util.List;

/**
 * Decides which plans the join-order enumerator keeps for one subgraph, the role of native {@code
 * SubgraphPlans::addPlan}. Stage 13 ships the statistics-free {@link CanonicalRetention}; a
 * cost-based retention replaces it once statistics exist.
 */
public interface SubgraphPlanRetention {

  /**
   * Offers {@code candidate} for a subgraph whose retained plans are {@code retained} (mutable, in
   * enumeration order). Returns whether the candidate was kept or was already present; a rejected
   * candidate is reported as truncation.
   */
  boolean offer(List<LogicalOperator> retained, LogicalOperator candidate);

  /**
   * Whether every further candidate whose root join operator has type {@code rootType} would be
   * rejected, letting the enumerator skip building it.
   */
  default boolean isFull(List<LogicalOperator> retained, LogicalOperatorType rootType) {
    return false;
  }
}
