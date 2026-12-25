package io.github.semyonsinchenko.ladybug4j.common.memory;

/**
 * Why an allocation under an {@link SegmentLifetimeMode#EXECUTION_REGION} or {@link
 * SegmentLifetimeMode#RESULT_STREAM_REGION} governor used an owner arena of its own instead of a
 * region slice.
 */
public enum RegionFallback {
  /**
   * A first allocation at or above the execution region's size threshold, or a request at or above
   * a result-stream region's retention cap.
   */
  SIZE,
  /**
   * The execution's closed-but-unreleased bytes reached the region's cap; for the replacement of a
   * grown buffer, they would pass it once the replaced buffer closes.
   */
  CAP,
  /** A new region chunk does not fit the query's or the result's remaining limit. */
  LIMIT,
  /**
   * Spillable operator state outside a spill unit ({@link MemoryOwner#allocateSpillable}, a scope
   * not marked {@link MemoryScope#markSpillUnit()}, or a unit allocation at or above the size
   * threshold or past the units' cap): spilling must return its bytes to the budget when the run is
   * written, not when the execution ends.
   */
  SPILLABLE
}
