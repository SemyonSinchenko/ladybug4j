package io.github.semyonsinchenko.ladybug4j.processor;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * The early-completion cell of one pipeline execution: the highest pipeline index (source 0, sink
 * last) at which an operator completed the pipeline, or {@code -1}. An operator at index {@code j}
 * stops pulling its input once {@code j <= completedThrough}; operators above the completing one
 * still drain the rows they already received.
 *
 * <p>Completion is a successful end, unlike {@link ExecutionContext#cancel()}: it records no error,
 * ends no memory wait, and runs no cancel hook.
 *
 * <p>Lifetime: one pipeline of one execution ({@code EXECUTION_GLOBAL}); read by every worker of
 * that pipeline once per batch and once per morsel, written at most once per raise.
 */
final class PipelineCompletion {

  private final AtomicInteger completedThrough = new AtomicInteger(-1);

  /** The highest index completed so far, or {@code -1}; one volatile read. */
  int completedThrough() {
    return completedThrough.get();
  }

  /**
   * Raises the completed index to at least {@code index}. Returns whether this call raised it, so
   * that concurrent completers count one completion per new maximum.
   */
  boolean completeThrough(int index) {
    while (true) {
      int current = completedThrough.get();
      if (current >= index) {
        return false;
      }
      if (completedThrough.compareAndSet(current, index)) {
        return true;
      }
    }
  }
}
