package io.github.semyonsinchenko.ladybug4j.planner.plan;

/**
 * An internal planner invariant was violated: an operator consumed an expression outside its input
 * scope, a required group was not flat, or a plan did not cover its query graph. This is a planner
 * defect, never a user diagnostic.
 */
public final class PlannerInvariantException extends RuntimeException {

  public PlannerInvariantException(String message) {
    super(message);
  }

  /** An invariant failure that wraps the failure of a nested step, such as an optimizer pass. */
  public PlannerInvariantException(String message, Throwable cause) {
    super(message, cause);
  }
}
