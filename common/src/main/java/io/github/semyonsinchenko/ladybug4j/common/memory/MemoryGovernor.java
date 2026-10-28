package io.github.semyonsinchenko.ladybug4j.common.memory;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The hard byte limit and checked reserve/release accounting for one execution. Allocation and
 * growth reserve the complete aligned target before any allocation call is made; a failed
 * allocation rolls its reservation back. Denied reservations and overflow fail deterministically
 * and change no state.
 *
 * <p>Admission holds no monitor: one atomic outstanding total (reserved, current, and unused worker
 * credit) is advanced by compare-and-set against the limit. Workers that allocate often draw on a
 * {@link WorkerMemoryCredit} instead, which takes budget from this total in bounded chunks. Byte
 * gauges live in the governor's {@link MemoryMetrics} and are diagnostics; the outstanding total is
 * the limit authority.
 *
 * <p>Lifetime: one governor is shared for one execution and closed by its owner ({@code
 * EXECUTION_GLOBAL}).
 */
public final class MemoryGovernor {

  private final long limitBytes;
  private final MemoryMetrics metrics;

  /** Reserved plus current plus unused worker credit; the only admission authority. */
  private final AtomicLong outstanding = new AtomicLong();

  private final SegmentLifetimeMode segmentLifetimeMode;

  /**
   * Creates a governor with the hard limit {@code limitBytes} reporting into {@code metrics}, using
   * the default {@link SegmentLifetimeMode#OWNER} segment lifetime.
   */
  public MemoryGovernor(long limitBytes, MemoryMetrics metrics) {
    this(limitBytes, metrics, SegmentLifetimeMode.OWNER);
  }

  /**
   * Creates a governor with the hard limit {@code limitBytes} reporting into {@code metrics}. A
   * limit of zero admits no positive reservation; negative limits are rejected. Every owner
   * allocated or adopted under this governor scopes its segments by {@code segmentLifetimeMode}.
   */
  public MemoryGovernor(
      long limitBytes, MemoryMetrics metrics, SegmentLifetimeMode segmentLifetimeMode) {
    if (limitBytes < 0) {
      throw new IllegalArgumentException("negative memory limit: " + limitBytes);
    }
    if (metrics == null) {
      throw new IllegalArgumentException("metrics");
    }
    if (segmentLifetimeMode == null) {
      throw new IllegalArgumentException("segmentLifetimeMode");
    }
    this.limitBytes = limitBytes;
    this.metrics = metrics;
    this.segmentLifetimeMode = segmentLifetimeMode;
  }

  /** How owners under this governor scope their bounded segments. */
  public SegmentLifetimeMode segmentLifetimeMode() {
    return segmentLifetimeMode;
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
   * Reserves {@code bytes} for an imminent allocation of the complete aligned target. Admission is
   * one compare-and-set against the outstanding total, so the limit decision is exact under
   * concurrent reservers without a monitor.
   *
   * @throws MemoryLimitExceededException if the reservation would exceed the limit
   */
  public void reserve(long bytes) {
    checkRequest(bytes);
    if (bytes == 0) {
      return;
    }
    if (!tryAdmit(bytes)) {
      throw denial(bytes, 0);
    }
    metrics.reserveBytes(bytes);
  }

  /**
   * Converts an outstanding reservation into live bytes after the allocation succeeded. The
   * outstanding total already counts the bytes, so admission decisions never observe the meters'
   * two-step update.
   */
  public void commitReservation(long bytes) {
    checkRequest(bytes);
    metrics.commitReservation(bytes);
  }

  /** Rolls a reservation back after the allocation failed. */
  public void abandonReservation(long bytes) {
    checkRequest(bytes);
    if (bytes == 0) {
      return;
    }
    metrics.abandonReservation(bytes);
    outstanding.addAndGet(-bytes);
  }

  /** Releases live allocation bytes when an allocation is physically released. */
  public void releaseAllocation(long bytes) {
    checkRequest(bytes);
    if (bytes == 0) {
      return;
    }
    metrics.releaseBytes(bytes);
    outstanding.addAndGet(-bytes);
  }

  /**
   * The outstanding total - reserved plus current plus unused worker credit - that admission
   * compares against the limit. One atomic read: the hard-limit invariant {@code outstandingBytes()
   * <= limitBytes()} holds at every instant. The individual meter gauges are diagnostics and agree
   * with this total only at quiescent points.
   */
  public long outstandingBytes() {
    return outstanding.get();
  }

  /**
   * Credit chunk size for {@link WorkerMemoryCredit}: at most 1 MiB and a sixteenth of the limit.
   */
  long creditChunkBytes() {
    return Math.min(Limits.WORKER_CREDIT_CHUNK_BYTES, limitBytes >>> 4);
  }

  /**
   * Grants {@code bytes} of worker credit when the limit admits them; changes nothing otherwise.
   */
  boolean tryGrantCredit(long bytes) {
    if (bytes == 0) {
      return true;
    }
    if (!tryAdmit(bytes)) {
      return false;
    }
    metrics.addCreditBytes(bytes);
    return true;
  }

  /** Returns unused worker credit to the global budget. */
  void returnCredit(long bytes) {
    if (bytes == 0) {
      return;
    }
    metrics.addCreditBytes(-bytes);
    outstanding.addAndGet(-bytes);
  }

  /** Turns {@code bytes} of already admitted worker credit into a reservation. */
  void reserveFromCredit(long bytes) {
    metrics.addCreditBytes(-bytes);
    metrics.reserveBytes(bytes);
  }

  /**
   * The deterministic limit denial; built only on the failure path. A worker denied after returning
   * its own credit reports that amount, so the remaining credit gauge names what other workers
   * still hold.
   */
  MemoryLimitExceededException denial(long bytes, long callerCreditReturned) {
    return new MemoryLimitExceededException(
        "memory limit denied: reserved "
            + metrics.reservedBytes()
            + " + current "
            + metrics.currentBytes()
            + " + requested "
            + bytes
            + " exceeds limit "
            + limitBytes
            + "; unused credit held by other workers: "
            + metrics.creditBytes()
            + (callerCreditReturned > 0
                ? " (after returning " + callerCreditReturned + " bytes of the caller's credit)"
                : ""));
  }

  private boolean tryAdmit(long bytes) {
    while (true) {
      long current = outstanding.get();
      long next = MemorySizes.checkedAdd(current, bytes);
      if (next > limitBytes) {
        return false;
      }
      if (outstanding.compareAndSet(current, next)) {
        return true;
      }
    }
  }

  private static void checkRequest(long bytes) {
    if (bytes < 0) {
      throw new IllegalArgumentException("negative memory request: " + bytes);
    }
  }
}
