package io.github.semyonsinchenko.ladybug4j.common.memory.accounting;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryLimitExceededException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;

/**
 * The managed memory error: a {@link MemoryManager} reservation that did not fit the database
 * budget, after eviction and the bounded wait for non-evictable pools, or immediately for evictable
 * pools. No budget state changed. It is a {@link MemoryLimitExceededException}, so callers with a
 * disclosed fallback keep recognizing it as a memory limit denial.
 */
public class MemoryBudgetExceededException extends MemoryLimitExceededException {

  private final MemoryPool pool;
  private final long requestedBytes;

  public MemoryBudgetExceededException(String message, MemoryPool pool, long requestedBytes) {
    super(message);
    this.pool = pool;
    this.requestedBytes = requestedBytes;
  }

  /** The pool of the denied reservation. */
  public MemoryPool pool() {
    return pool;
  }

  /** The bytes the denied reservation requested. */
  public long requestedBytes() {
    return requestedBytes;
  }
}
