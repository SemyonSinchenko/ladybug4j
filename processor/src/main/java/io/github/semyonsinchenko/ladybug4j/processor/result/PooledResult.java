package io.github.semyonsinchenko.ladybug4j.processor.result;

import io.github.semyonsinchenko.ladybug4j.processor.ResultSet;
import io.github.semyonsinchenko.ladybug4j.processor.ResultSetPool;

/**
 * The borrow handle of one {@link ResultSetPool} generation: a worker- and batch-local view of one
 * reused result slot. The shell identity is stable for the batch; the slot's generation increases
 * on every acquisition, so a stale handle can never be confused with the live one.
 *
 * <p>Native counterpart: JVM-specific (no native counterpart; the borrow discipline of one result
 * batch). {@link #resultSet()} fails after {@link #close()}, a second {@link #close()} is rejected
 * as a double return, and the borrowed pair is reset only when the slot is handed out again.
 *
 * <p>Publication: a borrower that lets a buffer view escape the batch lifetime calls {@link
 * #markPublished()} before returning the result. The pool then discards the result slot together
 * with its chunk slot at {@link #close()}, so published authority never races a later acquisition;
 * the consumer's scope keeps the bytes alive until its lease closes.
 *
 * <p>Lifetime: one batch ({@code WORKER_LOCAL} + {@code BATCH_LOCAL}); close returns the exact
 * borrowed generation to the pool exactly once.
 */
public final class PooledResult implements AutoCloseable {

  private final ResultSetPool pool;
  final ResultSetPool.ResultSlot slot;
  private final long generation;
  private boolean published;
  private boolean returned;

  public PooledResult(ResultSetPool pool, ResultSetPool.ResultSlot slot, long generation) {
    this.pool = pool;
    this.slot = slot;
    this.generation = generation;
  }

  /**
   * The borrowed result shell, stable for this batch.
   *
   * @throws IllegalStateException if the result was returned to the pool
   */
  public ResultSet resultSet() {
    ensureNotReturned();
    return slot.resultSet;
  }

  /** The acquisition generation handed out by the pool; unique per slot over time. */
  public long generation() {
    return generation;
  }

  /**
   * Declares that a buffer view of this result escaped the batch lifetime. {@link #close()} then
   * discards the slot instead of returning it for reuse.
   *
   * @throws IllegalStateException if the result was returned to the pool
   */
  public void markPublished() {
    ensureNotReturned();
    published = true;
  }

  /**
   * Returns the result to its pool: a published result discards both slots; a normal result parks
   * the slot idle until the next acquisition resets it.
   *
   * @throws IllegalStateException if the result was already returned (double return)
   */
  @Override
  public void close() {
    ensureNotReturned();
    returned = true;
    pool.returnResult(slot, published);
  }

  private void ensureNotReturned() {
    if (returned) {
      throw new IllegalStateException(
          "pooled result of generation " + generation + " was already returned to its pool");
    }
  }
}
