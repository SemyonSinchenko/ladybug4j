package io.github.semyonsinchenko.ladybug4j.common.memory;

/**
 * Why an allocation under an {@link SegmentLifetimeMode#EXECUTION_REGION} governor used an owner
 * arena of its own instead of a slice of the execution region.
 */
public enum RegionFallback {
  /** The allocation is at or above the region's size threshold. */
  SIZE,
  /**
   * The allocation replaces a buffer that grew and is at least the region's growth threshold;
   * geometric growth would pin up to twice the bytes.
   */
  GROWTH,
  /** The execution's closed-but-unreleased bytes reached the region's cap. */
  CAP,
  /** A new region chunk does not fit the query's remaining limit; the request alone may. */
  LIMIT
}
