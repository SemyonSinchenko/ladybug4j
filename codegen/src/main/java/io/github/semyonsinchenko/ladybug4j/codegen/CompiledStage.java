package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.codegen.runtime.StageFrame;

/**
 * The ABI generated stage classes implement: one call evaluates one batch of one expression-stage
 * region over a worker's {@link StageFrame}.
 *
 * <p>Native counterpart: none; {@code codegen} is a deliberate JVM-specific execution backend. The
 * stage borrows the frame's segments, masks, scratch, and outputs for the call only: it owns no
 * buffer, closes nothing, retains nothing, and publishes nothing; the worker-local region state
 * publishes the frame's results after a successful call. A generated class has one constructor
 * argument, its immutable constants, and no other state: only {@code static final} primitive
 * fields.
 *
 * <p>Lifetime: an instance is immutable plan state shared read-only by every worker of every
 * execution of its prepared statement ({@code IMMUTABLE_PLAN}).
 */
public interface CompiledStage {

  /**
   * Evaluates one batch: refines the frame's working masks, writes projected values into the
   * frame's outputs, and records each filter step's surviving row count. Returns {@code false} when
   * a filter leaves no row, after recording that step in {@link StageFrame#droppedStep}, or when a
   * fallible node failed, after recording its deferred first error in the frame.
   *
   * @throws io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluationException for the
   *     scalar first error, before anything is published
   */
  boolean run(StageFrame frame);
}
