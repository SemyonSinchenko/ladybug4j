package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;

/**
 * Bounded-interval cancellation checks for index loads, rebuilds, and traversals. A cancelled
 * operation publishes nothing and leaves cleanup to the normal failure path.
 */
final class IndexCancellation {

  private IndexCancellation() {}

  static void check(MemoryScope scope) {
    if (scope != null && scope.isClosed()) {
      throw new IndexCancelledException("the owning memory scope is closed");
    }
    if (Thread.currentThread().isInterrupted()) {
      throw new IndexCancelledException("the index operation was interrupted");
    }
  }

  /** Deterministic cancellation failure; never silently converted into a partial result. */
  static final class IndexCancelledException extends RuntimeException {
    IndexCancelledException(String message) {
      super("index operation cancelled: " + message);
    }
  }
}
