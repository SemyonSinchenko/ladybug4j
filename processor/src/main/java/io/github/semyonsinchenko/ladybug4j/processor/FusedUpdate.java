package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateEntries;

/**
 * The generated update of an aggregate sink whose argument expressions the region feeding it
 * computes inside the update loop (fused arguments). The region's worker state hands it to the sink
 * through {@link WorkerContext#bindFusedUpdate}; it is active exactly while that state evaluates
 * batches generated, and then the region leaves the fused argument columns unwritten, so the sink
 * must update through it.
 *
 * <p>While the region runs interpreted, the sink's own update of a batch is part of what the
 * region's measured path choice compares: the generated path evaluates the fused arguments inside
 * {@link #update}, the interpreted path inside the region, so each path's time must include the
 * sink's update for the two to be comparable. The sink brackets its own update with {@link
 * #unfusedStart} and {@link #unfusedEnd}.
 *
 * <p>Native counterpart: JVM-specific (no native counterpart).
 *
 * <p>Lifetime: worker-local ({@code WORKER_LOCAL}); owned by the region's state, borrowed by the
 * sink of the same worker and pipeline.
 */
public interface FusedUpdate {

  /**
   * Whether the region evaluated the current batch generated, leaving fused arguments unwritten.
   */
  boolean active();

  /**
   * Applies every non-{@code DISTINCT} aggregate to the {@code count} tuples, as {@link
   * AggregateStage#update} does; the views of fused arguments are not read.
   *
   * @throws QueryExecutionException for a failing fused argument, raised as the region raises it
   * @throws io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateOverflowException with
   *     the overflow the interpreted updates report for the batch
   */
  void update(
      AggregateEntries entries,
      int count,
      VectorView[] arguments,
      int[][] positions,
      boolean[] perTuple,
      int[] selected,
      long[] multiplicities);

  /**
   * Called before the sink's own update of the current batch while this update is not {@link
   * #active}: a clock reading when the region timed the batch for its path choice, else {@code -1},
   * and then no clock is read.
   */
  long unfusedStart();

  /** Adds the time since {@code start} to the region's path choice; nothing for {@code -1}. */
  void unfusedEnd(long start);
}
