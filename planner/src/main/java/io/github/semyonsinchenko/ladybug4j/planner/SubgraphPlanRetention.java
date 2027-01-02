package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperatorType;
import java.util.Comparator;
import java.util.Objects;
import java.util.Optional;

/**
 * Decides which plans the join-order enumerator keeps for one subgraph, the role of native {@code
 * SubgraphPlans::addPlan}: {@link CanonicalRetention} without statistics, {@link
 * CostBasedRetention} with a cost model.
 */
public interface SubgraphPlanRetention {

  /**
   * One offered plan with the facts retention keys on, computed once by the enumerator.
   *
   * @param fingerprint the plan's structural hash code
   * @param factorizationKey native {@code encodePlan}: bit {@code i} is whether the group of the
   *     {@code i}-th selected node, in query-graph order, is flat
   */
  record Candidate(LogicalOperator plan, int fingerprint, long factorizationKey) {

    public Candidate {
      Objects.requireNonNull(plan, "plan");
    }
  }

  /**
   * Offers {@code candidate} for a subgraph whose retained plans are {@code retained} (mutable, in
   * enumeration order). Returns whether the candidate was kept, was already present, or lost to a
   * retained plan; a rejected candidate ({@code false}) is reported as truncation.
   */
  boolean offer(RetainedPlans retained, Candidate candidate);

  /**
   * Whether every further candidate whose root join operator has type {@code rootType} would be
   * rejected, letting the enumerator skip building it.
   */
  default boolean isFull(RetainedPlans retained, LogicalOperatorType rootType) {
    return false;
  }

  /**
   * Whether the enumerator seeds its table with the steps of the statistics-free reference plan, so
   * the reference join order is among the complete plans. Native never seeds; an extension chain of
   * the reference plan is not a native transition (see {@link
   * JoinOrderEnumerator#isNodeSequential}).
   */
  default boolean seedsReferencePlan() {
    return true;
  }

  /**
   * The order that breaks cost ties, or empty when ties keep the first offered plan (native). With
   * an order, the enumerator also offers a hash join whose candidate cost equals the subgraph's
   * maximum cost, and its greedy pass keeps the first subgraph by cost, then by this order.
   */
  default Optional<Comparator<LogicalOperator>> tieOrder() {
    return Optional.empty();
  }
}
