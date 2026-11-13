package io.github.semyonsinchenko.ladybug4j.common.testing;

import io.github.semyonsinchenko.ladybug4j.common.memory.ExecutionRegion;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.SegmentLifetimeMode;

/**
 * Lets the mode-parameterized memory suites state their release expectations once for every {@link
 * SegmentLifetimeMode}. In the owner and checked-lease modes an owner's bytes return when its last
 * authority closes; in the execution-region mode they return when the execution ends. A suite calls
 * {@link #release} where it expects physical release, which ends the execution only in region mode,
 * so the owner modes keep asserting immediate release.
 */
public final class ExecutionEnd {

  private ExecutionEnd() {}

  /** Ends the execution of {@code governor} when it is in the execution-region mode. */
  public static void release(MemoryGovernor governor) {
    if (governor.segmentLifetimeMode() == SegmentLifetimeMode.EXECUTION_REGION) {
      governor.close();
    }
  }

  /**
   * The bytes Arrow and the governor hold for a live owner of {@code bytes} when it is the only
   * allocation of its execution: the owner's own allocation, or the region's first chunk.
   */
  public static long liveBytes(MemoryGovernor governor, long bytes) {
    ExecutionRegion region = governor.region();
    return region == null ? bytes : region.settings().chunkBytes();
  }

  /** Whether owners of {@code governor} are execution-region members that cannot be published. */
  public static boolean regionMode(SegmentLifetimeMode mode) {
    return mode == SegmentLifetimeMode.EXECUTION_REGION;
  }
}
