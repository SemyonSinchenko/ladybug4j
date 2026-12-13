package io.github.semyonsinchenko.ladybug4j.processor;

/**
 * The executable worker-local instance of one physical operator.
 *
 * <p>Native counterpart: the per-thread operator copy and its {@code LocalState} in {@code
 * src/include/processor/operator/physical_operator.h}. A streaming instance holds its child's
 * instance and pulls from it, as native {@code children[0]->getNextTuple()} does. Every call checks
 * the worker's cancellation flag and updates worker-local profile counters.
 *
 * <p>Lifetime: owned by one worker thread for the duration of its task ({@code WORKER_LOCAL}).
 */
public interface OperatorLocalState extends AutoCloseable {

  /**
   * The documented steady-state heap allowance of one operator instance per batch: the view, write
   * view, and segment shells its kernels and storage state open per batch (storage scans document
   * 512 bytes, expression evaluators 64 per view). Nothing per row and no native allocation.
   * Allocation-budget tests assert a pipeline's per-batch allocation against the operator count
   * times this constant; it is not a runtime limit.
   */
  long BATCH_SHELL_BUDGET_BYTES = 1024;

  /**
   * Produces the next non-empty batch into the worker's result set and returns whether one was
   * produced; {@code false} means exhausted.
   *
   * @throws QueryExecutionException with the cancellation diagnostic if the execution was cancelled
   */
  boolean getNextTuple();

  /** Releases everything the instance owns, exactly once; idempotent. */
  @Override
  void close();
}
