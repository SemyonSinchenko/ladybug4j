package io.github.semyonsinchenko.ladybug4j.planner.plan;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import java.util.List;

/**
 * Native {@code planner::FactorizationGroup}: the expressions of one factorization domain and
 * whether that domain is flat (one tuple at a time) or single-state (at most one tuple, so also
 * flat). The native cardinality multiplier is a costing fact and is not part of the logical plan.
 *
 * <p>Lifetime: immutable plan state ({@code IMMUTABLE_PLAN}).
 */
public record FactorizationGroup(
    List<BoundExpression> expressions, boolean flat, boolean singleState) {

  public FactorizationGroup {
    expressions = List.copyOf(expressions);
    if (singleState && !flat) {
      throw new IllegalArgumentException("a single-state group is flat");
    }
  }
}
