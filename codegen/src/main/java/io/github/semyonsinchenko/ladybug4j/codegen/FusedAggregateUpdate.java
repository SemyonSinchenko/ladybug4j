package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.codegen.runtime.OperatorFrame;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateEntries;
import io.github.semyonsinchenko.ladybug4j.processor.FusedUpdate;

/**
 * One worker's fused aggregate update: the link from a region's worker state to the sink it feeds.
 * While the region's state runs generated it is attached to that state, and the sink updates
 * through the region's stage instance, whose class carries the update, over the region's frame,
 * which holds the fused arguments' inputs for the batch. After the update it raises a fused
 * argument's failure first, as the interpreted projection fails before the sink runs, then the
 * lowest aggregate's overflow.
 *
 * <p>Lifetime: worker-local ({@code WORKER_LOCAL}); owned by the region's state, which outlives
 * every batch the sink consumes.
 */
final class FusedAggregateUpdate implements FusedUpdate {

  private final FusedArguments fused;
  private final OperatorFrame frame;
  private GeneratedRegionState region;
  // The adaptive region whose path choice sees the sink's updates, or null (eager mode).
  private AdaptiveRegionState owner;

  FusedAggregateUpdate(FusedArguments fused) {
    this.fused = fused;
    this.frame = new OperatorFrame(0, fused.update().steps().size());
  }

  /** Sets the adaptive region whose path choice the sink's update times are added to. */
  void owner(AdaptiveRegionState owner) {
    this.owner = owner;
  }

  /** Attaches the region's generated state, from which on every batch runs fused. */
  void attach(GeneratedRegionState state) {
    this.region = state;
  }

  /** Detaches the region's state: the sink updates itself again, from the interpreted outputs. */
  void detach() {
    this.region = null;
  }

  @Override
  public boolean active() {
    return region != null;
  }

  @Override
  public void update(
      AggregateEntries entries,
      int count,
      VectorView[] arguments,
      int[][] positions,
      boolean[] perTuple,
      int[] selected,
      long[] multiplicities) {
    OperatorCompilation.fill(
        frame,
        entries,
        count,
        arguments,
        positions,
        perTuple,
        selected,
        multiplicities,
        fused.roots());
    long start = owner == null ? -1 : owner.sinkStart();
    frame.expression = region.frame();
    try {
      ((CompiledOperatorStage) region.stage()).update(frame);
    } finally {
      frame.expression = null;
    }
    if (start >= 0) {
      owner.sinkEnd(start);
    }
    region.raiseFusedFailure();
    OperatorCompilation.raiseOverflow(frame, fused.update().steps());
  }

  @Override
  public long unfusedStart() {
    return owner == null ? -1 : owner.sinkStart();
  }

  @Override
  public void unfusedEnd(long start) {
    if (start >= 0) {
      owner.sinkEnd(start);
    }
  }
}
