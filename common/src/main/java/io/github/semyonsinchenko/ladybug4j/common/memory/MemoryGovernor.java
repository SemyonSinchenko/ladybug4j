package io.github.semyonsinchenko.ladybug4j.common.memory;

/**
 * The hard byte limit and checked reserve/release accounting for one execution. Allocation and
 * growth reserve the complete aligned target before any allocation call is made; a failed
 * allocation rolls its reservation back. Denied reservations and overflow fail deterministically
 * and change no state.
 *
 * <p>Byte gauges live in the governor's {@link MemoryMetrics}; the governor owns the limit policy.
 *
 * <p>Lifetime: one governor is shared for one execution and closed by its owner ({@code
 * EXECUTION_GLOBAL}).
 */
public final class MemoryGovernor {

  private final long limitBytes;
  private final MemoryMetrics metrics;

  /**
   * Creates a governor with the hard limit {@code limitBytes} reporting into {@code metrics}. A
   * limit of zero admits no positive reservation; negative limits are rejected.
   */
  public MemoryGovernor(long limitBytes, MemoryMetrics metrics) {
    if (limitBytes < 0) {
      throw new IllegalArgumentException("negative memory limit: " + limitBytes);
    }
    this.limitBytes = limitBytes;
    this.metrics = metrics;
  }

  /** The configured hard limit in bytes. */
  public long limitBytes() {
    return limitBytes;
  }

  /** The metrics instance every governed allocation reports into. */
  public MemoryMetrics metrics() {
    return metrics;
  }

  /**
   * Reserves {@code bytes} for an imminent allocation of the complete aligned target. Reservation
   * is serialized so the limit decision is exact under concurrent reservers.
   *
   * @throws MemoryLimitExceededException if the reservation would exceed the limit
   */
  public synchronized void reserve(long bytes) {
    checkRequest(bytes);
    if (bytes == 0) {
      return;
    }
    long reservedNow = metrics.reservedBytes();
    long current = metrics.currentBytes();
    long total = MemorySizes.checkedAdd(MemorySizes.checkedAdd(reservedNow, current), bytes);
    if (total > limitBytes) {
      throw new MemoryLimitExceededException(
          "memory limit denied: reserved "
              + reservedNow
              + " + current "
              + current
              + " + requested "
              + bytes
              + " exceeds limit "
              + limitBytes);
    }
    metrics.reserveBytes(bytes);
  }

  /**
   * Converts an outstanding reservation into live bytes after the allocation succeeded. Serialized
   * with {@link #reserve(long)} so a concurrent admission decision can never observe the commit's
   * two-step meter update and under-count the live total.
   */
  public synchronized void commitReservation(long bytes) {
    checkRequest(bytes);
    metrics.commitReservation(bytes);
  }

  /** Rolls a reservation back after the allocation failed. */
  public synchronized void abandonReservation(long bytes) {
    checkRequest(bytes);
    metrics.abandonReservation(bytes);
  }

  /** Releases live allocation bytes when an allocation is physically released. */
  public synchronized void releaseAllocation(long bytes) {
    checkRequest(bytes);
    metrics.releaseBytes(bytes);
  }

  /**
   * The live byte total (reserved plus current) observed atomically under the same monitor that
   * serializes admission: the hard-limit invariant {@code outstandingBytes() <= limitBytes()} must
   * hold at every instant. Diagnostics and concurrency tests read this instead of summing the
   * meter's two buckets with separate reads.
   */
  public synchronized long outstandingBytes() {
    return MemorySizes.checkedAdd(metrics.reservedBytes(), metrics.currentBytes());
  }

  private static void checkRequest(long bytes) {
    if (bytes < 0) {
      throw new IllegalArgumentException("negative memory request: " + bytes);
    }
  }
}
