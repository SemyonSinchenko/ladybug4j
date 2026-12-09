package io.github.semyonsinchenko.ladybug4j.processor;

/**
 * Execution-shared operator state: morsel dispensers, limit counters, and sink tables.
 *
 * <p>Native counterpart: {@code SharedState} in {@code
 * src/include/processor/operator/physical_operator.h}. It is created once per execution, in
 * operator-ID order, before the pipeline's first worker starts, and stored in an array indexed by
 * operator ID inside {@link ExecutionContext}, never in the prototype. Cross-thread publication
 * happens only through scheduler joins or atomic cursors.
 *
 * <p>Lifetime: one execution, shared across its workers ({@code EXECUTION_GLOBAL}).
 */
public interface OperatorSharedState extends AutoCloseable {

  /** The shared state of an operator that needs none. */
  OperatorSharedState NONE = new OperatorSharedState() {};

  /**
   * Native {@code finalize}: called once by the coordinating thread after every worker of the
   * pipeline was joined without failure, for each operator of the pipeline from its source to its
   * sink, before any dependent pipeline starts.
   */
  default void finalizeState() {}

  /**
   * Called by the coordinating thread after every worker of one pass of a pipeline run once per
   * spilled-join pass ended, before the next pass starts (change 140, design D4); not after the
   * last pass, which {@link #finalizeState()} follows.
   */
  default void passEnded() {}

  /** Releases everything the shared state owns; idempotent. */
  @Override
  default void close() {}
}
