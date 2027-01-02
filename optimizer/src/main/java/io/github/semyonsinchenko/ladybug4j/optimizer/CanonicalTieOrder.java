package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.planner.LookupJoinEstimates;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import java.util.Comparator;

/**
 * The order {@link CanonicalJoinOrderTies} breaks join-order cost ties by, independent of the order
 * the query text writes its patterns in: fewer estimated rows summed over the plan's operators
 * first, then the smaller join encoding ({@link LogicalPlan#encodeJoin(LogicalOperator)}). Two
 * plans alike in both stay in the order they were offered.
 */
final class CanonicalTieOrder implements Comparator<LogicalOperator> {

  private final LookupJoinEstimates estimates;

  CanonicalTieOrder(LookupJoinEstimates estimates) {
    this.estimates = estimates;
  }

  @Override
  public int compare(LogicalOperator first, LogicalOperator second) {
    int rows = Long.compare(rows(first), rows(second));
    return rows != 0
        ? rows
        : LogicalPlan.encodeJoin(first).compareTo(LogicalPlan.encodeJoin(second));
  }

  /** The estimated rows of every operator of {@code plan}, saturating. */
  private long rows(LogicalOperator plan) {
    long sum = estimates.cardinality(plan);
    for (LogicalOperator child : plan.children()) {
      long rows = rows(child);
      sum = sum > Long.MAX_VALUE - rows ? Long.MAX_VALUE : sum + rows;
    }
    return sum;
  }
}
