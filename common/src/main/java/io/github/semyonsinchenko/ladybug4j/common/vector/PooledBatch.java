package io.github.semyonsinchenko.ladybug4j.common.vector;

/**
 * The borrow handle of one {@link DataChunkPool} generation: a worker- and batch-local view of one
 * reused chunk slot. The shell identity is stable for the batch; the slot's generation increases on
 * every acquisition, so a stale handle can never be confused with the live one.
 *
 * <p>Native counterpart: JVM-specific (no native counterpart; the borrow discipline of one operator
 * batch). {@link #chunk()} fails after {@link #close()}, a second {@link #close()} is rejected as a
 * double return, and the chunk data of a returned slot is reset only when the slot is handed out
 * again.
 *
 * <p>Publication: a borrower that lets a buffer view escape the batch lifetime calls {@link
 * #markPublished()} before returning the batch. The pool then discards the slot at {@link #close()}
 * instead of reusing it, so published authority never races a later acquisition; the consumer's
 * scope keeps the bytes alive until its lease closes.
 *
 * <p>Lifetime: one batch ({@code WORKER_LOCAL} + {@code BATCH_LOCAL}); close returns the exact
 * borrowed generation to the pool exactly once.
 */
public final class PooledBatch implements AutoCloseable {

  private final DataChunkPool pool;
  final DataChunkPool.Slot slot;
  private final long generation;
  private boolean published;
  private boolean returned;

  PooledBatch(DataChunkPool pool, DataChunkPool.Slot slot, long generation) {
    this.pool = pool;
    this.slot = slot;
    this.generation = generation;
  }

  /**
   * The borrowed chunk shell, stable for this batch.
   *
   * @throws IllegalStateException if the batch was returned to the pool
   */
  public DataChunk chunk() {
    ensureNotReturned();
    return slot.chunk;
  }

  /** The acquisition generation handed out by the pool; unique per slot over time. */
  public long generation() {
    return generation;
  }

  /**
   * Declares that a buffer view of this batch escaped the batch lifetime. {@link #close()} then
   * discards the slot instead of returning it for reuse.
   *
   * @throws IllegalStateException if the batch was returned to the pool
   */
  public void markPublished() {
    ensureNotReturned();
    published = true;
  }

  /**
   * Returns the batch to its pool: a published (or retention-oversized) batch discards the slot; a
   * normal batch parks the slot idle until the next acquisition resets it.
   *
   * @throws IllegalStateException if the batch was already returned (double return)
   */
  @Override
  public void close() {
    ensureNotReturned();
    returned = true;
    pool.returnBatch(slot, published);
  }

  void ensureReturned() {
    if (!returned) {
      throw new IllegalStateException(
          "pooled batch of generation " + generation + " was not returned to its pool");
    }
  }

  private void ensureNotReturned() {
    if (returned) {
      throw new IllegalStateException(
          "pooled batch of generation " + generation + " was already returned to its pool");
    }
  }
}
