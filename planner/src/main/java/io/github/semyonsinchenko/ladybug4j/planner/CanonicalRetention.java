package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperatorType;

/**
 * Statistics-free retention: keeps distinct plans in canonical enumeration order, up to the native
 * cap per root join kind. Native checks {@code plans.size() > MAX_NUM_PLANS} with {@code
 * MAX_NUM_PLANS = 16}, so 17 plans fit; Ladybug4j applies that cap separately to each root operator
 * type below the top filters and flattens (scan, extend, hash join, intersect), because without
 * costs an early flood of one join kind would otherwise hide every other legal kind.
 */
public final class CanonicalRetention implements SubgraphPlanRetention {

  /** Native {@code SubgraphPlans::MAX_NUM_PLANS}. */
  public static final int MAX_NUM_PLANS = 16;

  @Override
  public boolean offer(RetainedPlans retained, Candidate candidate) {
    if (retained.containsDuplicate(candidate)) {
      return true;
    }
    if (isFull(retained, rootType(candidate.plan()))) {
      return false;
    }
    retained.add(candidate, 0);
    return true;
  }

  @Override
  public boolean isFull(RetainedPlans retained, LogicalOperatorType rootType) {
    int count = 0;
    for (LogicalOperator plan : retained.plans()) {
      count += rootType(plan) == rootType ? 1 : 0;
    }
    return count > MAX_NUM_PLANS;
  }

  /** The type of the first operator below the plan's top filters and flattens. */
  static LogicalOperatorType rootType(LogicalOperator plan) {
    LogicalOperator current = plan;
    while (current instanceof LogicalOperator.Filter
        || current instanceof LogicalOperator.Flatten) {
      current = current.children().getFirst();
    }
    return current.type();
  }
}
