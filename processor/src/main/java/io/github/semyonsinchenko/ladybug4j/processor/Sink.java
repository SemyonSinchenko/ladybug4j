package io.github.semyonsinchenko.ladybug4j.processor;

/**
 * The worker-local instance of a pipeline-ending operator.
 *
 * <p>Native counterpart: {@code Sink} in {@code src/include/processor/operator/sink.h}. A worker
 * runs {@link #execute()} (pull the child until it is exhausted, consuming each batch), then {@link
 * #combine()} (merge into the operator's shared state). The shared state's {@link
 * OperatorSharedState#finalizeState()} runs once after every worker combined.
 *
 * <p>Lifetime: owned by one worker thread for the duration of its task ({@code WORKER_LOCAL}).
 */
public interface Sink extends OperatorLocalState {

  /** Pulls the pipeline until it is exhausted, consuming every batch. */
  void execute();

  /** Merges the worker's local sink state into the shared state, exactly once. */
  void combine();

  /** Sinks are driven through {@link #execute()}, never pulled. */
  @Override
  default boolean getNextTuple() {
    throw new IllegalStateException("a sink is executed, not pulled");
  }
}
