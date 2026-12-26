package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import java.util.Objects;

/**
 * The result of one optimization: a plan valid before physical mapping, carrying estimates when
 * statistics were usable, and its trace.
 *
 * <p>Lifetime: immutable plan state ({@code IMMUTABLE_PLAN}).
 */
public record OptimizedPlan(LogicalPlan plan, OptimizerTrace trace) {

  public OptimizedPlan {
    Objects.requireNonNull(plan, "plan");
    Objects.requireNonNull(trace, "trace");
  }
}
