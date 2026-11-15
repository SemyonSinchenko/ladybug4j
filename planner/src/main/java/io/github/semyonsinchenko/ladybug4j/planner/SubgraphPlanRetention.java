package io.github.semyonsinchenko.ladybug4j.planner;

import java.util.Objects;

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
   * Whether the enumerator offers worst-case optimal intersections. Cost-based enumeration does not
   * until the processor executes an intersection (change 141): native would choose them, but a
   * chosen intersection would leave the query unsupported where its hash-join closure runs.
   */
  default boolean offersIntersections() {
    return true;
  }
}
