package io.github.semyonsinchenko.ladybug4j.common.vector;

/**
 * The acquisition-generation token one {@link DataChunkPool} slot shares with its chunk shell, its
 * {@link DataChunkState}, and its vectors. Every acquisition hands out fresh chunk and vector
 * shells that capture the guard's generation immutably, and the guard advances at every
 * acquisition, so a reference saved from an earlier borrow fails every accessor with a stale-batch
 * diagnostic instead of silently touching the live generation. A reusable {@code boolean} cannot
 * provide this: once a slot is reacquired, saved references from generation N would see the pool
 * "active" again.
 *
 * <p>The slot's {@link DataChunkState} is one shared object across borrows (it owns the reusable
 * selection scratch), so it cannot carry a per-borrow generation; it checks {@link #isActive()}
 * instead, which rejects access in the returned window. Reacquire-window access through a state
 * reference saved from an earlier borrow is out of protocol: batch state is reached through the
 * borrowed chunk.
 *
 * <p>Visibility: both fields are volatile, so a stale thread's check observes the advance even when
 * it races the pool lock; batch access itself is single-threaded by contract.
 *
 * <p>Lifetime: one per pool slot ({@code BATCH_LOCAL} under {@code WORKER_LOCAL} acquisition).
 */
final class PoolGuard {

  private volatile long generation = 1;
  private volatile boolean active;

  /** Advances to a fresh acquisition generation, marks the slot active, and returns the token. */
  long acquire() {
    generation++;
    active = true;
    return generation;
  }

  /**
   * Marks the slot returned and advances the generation, so chunk and vector shells of the returned
   * borrow fail every guarded accessor immediately - during the returned window and after any
   * reacquisition - instead of silently touching the slot's live storage.
   */
  void retire() {
    active = false;
    generation++;
  }

  long generation() {
    return generation;
  }

  boolean isActive() {
    return active;
  }
}
