package io.github.semyonsinchenko.ladybug4j.common.memory;

/**
 * Why a shared FFM arena was opened: the key of the database-wide arena census ({@link
 * MemoryStatus.ArenaCount}). Every shared-arena open in the memory layer names exactly one reason;
 * together with the governor's holder kind and the owner's {@link MemoryPurpose} it says which
 * lifetime the arena's handshake belongs to.
 */
public enum ArenaReason {
  /** The one arena of an execution region, closed when the execution ends. */
  EXECUTION_REGION,
  /**
   * An owner arena of an execution-region or result-stream governor: {@link RegionFallback#SIZE}.
   */
  REGION_SIZE,
  /** An owner arena of an execution-region governor: {@link RegionFallback#CAP}. */
  REGION_CAP,
  /**
   * An owner arena of an execution-region or result-stream governor: {@link RegionFallback#LIMIT}.
   */
  REGION_LIMIT,
  /** An owner arena of an execution-region governor: {@link RegionFallback#SPILLABLE}. */
  REGION_SPILLABLE,
  /**
   * The arena of one {@link SpillUnit} of an execution region, closed when its scope has closed and
   * its last member is released, or when the execution ends.
   */
  SPILL_UNIT,
  /** An owner arena of an adopted Arrow buffer, in any lifetime mode. */
  ADOPTED,
  /** An owner arena of a first allocation under a {@link SegmentLifetimeMode#OWNER} governor. */
  OWNER,
  /**
   * An owner arena of the replacement of a buffer that grew ({@link MemoryOwner#allocateGrown})
   * under a {@link SegmentLifetimeMode#OWNER} governor.
   */
  OWNER_GROWN,
  /** A per-lease arena of {@link SegmentLifetimeMode#CHECKED_LEASE}. */
  CHECKED_LEASE,
  /**
   * The first epoch arena of a {@link ResultStreamRegion}, closed when the stream's last member
   * goes.
   */
  RESULT_STREAM_REGION,
  /**
   * A later epoch arena of a {@link ResultStreamRegion}, opened because the previous epoch's
   * closed-but-unreleased bytes reached the retention cap.
   */
  RESULT_RETENTION_CAP;

  /** The reason of an owner arena that an execution region excluded for {@code fallback}. */
  static ArenaReason of(RegionFallback fallback) {
    return switch (fallback) {
      case SIZE -> REGION_SIZE;
      case CAP -> REGION_CAP;
      case LIMIT -> REGION_LIMIT;
      case SPILLABLE -> REGION_SPILLABLE;
    };
  }
}
