package io.github.semyonsinchenko.ladybug4j.common.memory;

/**
 * Bounded, single-worker allocation credit taken from a {@link MemoryGovernor}'s global budget in
 * chunks, so frequent small allocations admit without touching the shared outstanding total. Unused
 * credit counts against the hard limit; it never exceeds one chunk (or one oversized request) per
 * worker, and it returns to the governor when the worker's scope closes or when a request would
 * otherwise be denied.
 *
 * <p>Only admission uses credit. Physical release returns bytes directly to the governor, because
 * the final lease of an allocation may close on any thread.
 *
 * <p>Lifetime: created by {@link MemoryScope#createWorkerCredit(MemoryGovernor)} for one worker
 * scope ({@code WORKER_LOCAL}), used by that worker's thread only, and closed by the scope on every
 * close path.
 *
 * <p>Threading: the fields are plain and unsynchronized. The scope may close this credit on a
 * different thread (for example a coordinator), but only after the worker's last {@link
 * #reserve(long)}, with a happens-before edge from that reserve to the close, normally a successful
 * join of the worker task. Closing while the worker may still reserve is a defect: unused credit
 * could be returned twice or lost.
 */
public final class WorkerMemoryCredit implements AutoCloseable {

  private final MemoryGovernor governor;
  private final long chunkBytes;
  private long availableBytes;
  private boolean closed;

  WorkerMemoryCredit(MemoryGovernor governor) {
    this.governor = governor;
    this.chunkBytes = governor.creditChunkBytes();
  }

  /** The governor this credit draws from. */
  public MemoryGovernor governor() {
    return governor;
  }

  /** Unused credit this worker holds; diagnostics and tests. */
  public long availableBytes() {
    return availableBytes;
  }

  /**
   * Reserves {@code bytes} like {@link MemoryGovernor#reserve(long)}, drawing on local credit first
   * and refilling it with one chunk from the governor when short; the refill never waits. When the
   * governor cannot supply a chunk, the worker returns its unused credit and retries the exact
   * request once: the query limit denies immediately, while the database budget may evict and wait.
   *
   * @throws MemoryLimitExceededException if the retry is denied as well; the message of a limit
   *     denial reports the credit still held by other workers, a budget denial is the {@link
   *     MemoryBudgetExceededException}
   * @throws IllegalStateException if the credit has closed
   */
  public void reserve(long bytes) {
    if (bytes < 0) {
      throw new IllegalArgumentException("negative memory request: " + bytes);
    }
    if (closed) {
      throw new IllegalStateException("worker memory credit is closed");
    }
    if (bytes == 0) {
      return;
    }
    if (bytes > availableBytes) {
      long shortfall = bytes - availableBytes;
      if (governor.tryGrantCredit(Math.max(shortfall, chunkBytes))) {
        availableBytes += Math.max(shortfall, chunkBytes);
      } else {
        long returned = availableBytes;
        governor.returnCredit(returned);
        availableBytes = 0;
        governor.grantCredit(bytes, returned);
        availableBytes = bytes;
      }
    }
    availableBytes -= bytes;
    governor.reserveFromCredit(bytes);
  }

  /** Returns all unused credit to the governor; idempotent. */
  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    governor.returnCredit(availableBytes);
    availableBytes = 0;
  }
}
