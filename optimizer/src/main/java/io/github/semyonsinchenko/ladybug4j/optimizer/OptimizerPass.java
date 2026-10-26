package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.PlanValidator;
import java.util.Optional;

/**
 * One step of the optimizer pipeline (design D3): a native {@code Optimizer::optimize} pass of
 * Ladybug {@code v0.21.1}, or a Ladybug4j step at a fixed, documented position. A pass maps a plan
 * root to a plan root without mutating anything; it changed the plan exactly when it returns a
 * different root, since copy-on-write rewrites keep untouched trees identical. A placeholder
 * returns its input and is used only where skipping the native pass preserves results.
 *
 * <p>Native counterpart: one {@code *_optimizer.h} header per pass behind {@code optimizer.h}.
 *
 * <p>Lifetime: pass objects are stateless immutable configuration ({@code IMMUTABLE_PLAN}).
 */
public interface OptimizerPass {

  /** Whether a pass is implemented or a disclosed no-op placeholder. */
  enum Status {
    IMPLEMENTED,
    PLACEHOLDER
  }

  /** The native pass class name, or the name of a Ladybug4j step. */
  String nativeName();

  /** Whether this is a native pass rather than a Ladybug4j step. */
  boolean isNative();

  Status status();

  /**
   * The rewritten {@code root}. Decisions taken or declined are reported through {@link
   * PassContext#reason}.
   *
   * @throws io.github.semyonsinchenko.ladybug4j.planner.PlannerInvariantException for a malformed
   *     rewrite
   */
  LogicalOperator apply(LogicalOperator root, PassContext context);

  /** The checkpoint at which the plan is validated right after this pass, if any. */
  default Optional<PlanValidator.Checkpoint> checkpoint() {
    return Optional.empty();
  }
}
