package io.github.semyonsinchenko.ladybug4j.common.testing;

import io.github.semyonsinchenko.ladybug4j.common.memory.ExecutionRegion;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.ResultStreamRegion;
import io.github.semyonsinchenko.ladybug4j.common.memory.SegmentLifetimeMode;

/**
 * Lets the mode-parameterized memory suites state their release expectations once for every {@link
 * SegmentLifetimeMode}. In the owner and checked-lease modes an owner's bytes return when its last
 * authority closes; in the execution-region mode they return when the execution ends, and in the
 * result-stream region mode when the stream's region closes. A suite calls {@link #release} where
 * it expects physical release, which ends the region only in the region modes, so the owner modes
 * keep asserting immediate release.
 */
public final class ExecutionEnd {

  private ExecutionEnd() {}

  /** Ends the region of {@code governor} when it is in a region mode. */
  public static void release(MemoryGovernor governor) {
    if (regionMode(governor.segmentLifetimeMode())) {
      governor.close();
    }
  }

  /**
   * The bytes Arrow and the governor hold for a live owner of {@code bytes} when it is the only
   * allocation of its governor: the owner's own allocation, or the region's first chunk.
   */
  public static long liveBytes(MemoryGovernor governor, long bytes) {
    ExecutionRegion region = governor.region();
    if (region != null) {
      return region.settings().chunkBytes();
    }
    ResultStreamRegion stream = governor.resultRegion();
    return stream == null ? bytes : Math.max(bytes, ResultStreamRegion.FIRST_CHUNK_BYTES);
  }

  /**
   * Whether owners of {@code governor} are region members, which cannot be transferred to a result;
   * the suites skip publication in both region modes too (execution-region members cannot be
   * published, and result-stream publication has suites of its own).
   */
  public static boolean regionMode(SegmentLifetimeMode mode) {
    return mode == SegmentLifetimeMode.EXECUTION_REGION
        || mode == SegmentLifetimeMode.RESULT_STREAM_REGION;
  }
}
