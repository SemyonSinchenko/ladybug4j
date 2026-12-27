package io.github.semyonsinchenko.ladybug4j.common.memory;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.accounting.MemorySizes;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The hard byte limit and checked reserve/release accounting for one execution, as a child of a
 * {@link MemoryManager} budget. Allocation and growth reserve the complete aligned target before
 * any allocation call is made; a failed allocation rolls its reservation back. Denied reservations
 * and overflow fail deterministically and change no state.
 *
 * <p>Admission is two steps without a monitor. First one atomic outstanding total (reserved,
 * current, and unused worker credit) is advanced by compare-and-set against the query limit; a
 * failure is the immediate {@link MemoryLimitExceededException} and the budget is untouched. Then
 * the same bytes are reserved from the budget through the governor's {@link MemoryManager.Holder};
 * a budget denial rolls the first step back. Workers that allocate often draw on a {@link
 * WorkerMemoryCredit}, so the budget is reached at credit-chunk granularity, never per batch. Byte
 * gauges live in the governor's {@link MemoryMetrics} and are diagnostics; the outstanding total is
 * the limit authority.
 *
 * <p>A governor may hold a floor: budget reserved at creation that admissions consume before they
 * reach the budget, and that releases refill before they return bytes to the budget. {@link
 * #close()} returns the unused floor; bytes of results that outlive the governor stay on its holder
 * until they are released.
 *
 * <p>Lifetime: one governor is shared for one execution and closed by its owner ({@code
 * EXECUTION_GLOBAL}).
 */
public final class MemoryGovernor {

  /** {@link #floorRemaining} after {@link #close()}: releases no longer refill the floor. */
  private static final long FLOOR_CLOSED = -1;

  private final long limitBytes;
  private final MemoryMetrics metrics;
  private final MemoryManager.Holder holder;

  /** The database-wide arena census row of this governor's holder kind. */
  private final ArenaCensus.Row arenaCensus;

  /** Reserved plus current plus unused worker credit; the only admission authority. */
  private final AtomicLong outstanding = new AtomicLong();

  private final long floorBytes;

  /** Unconsumed floor bytes held in the budget, or {@link #FLOOR_CLOSED}. */
  private final AtomicLong floorRemaining;

  /** Bytes reserved from the budget beyond the floor. */
  private final AtomicLong aboveFloor = new AtomicLong();

  private final MemoryManager.LocalBytes floorBytesWhileWaiting =
      new MemoryManager.LocalBytes() {
        @Override
        public long take(long bytes) {
          return takeFloor(bytes);
        }

        @Override
        public void giveBack(long bytes) {
          returnFloor(bytes);
        }
      };

  /**
   * What a denied reservation calls to free spillable memory of this execution before it fails or
   * waits; {@code null} with spilling off. Set once, before the execution's workers start.
   */
  private volatile SpillHook spillHook;

  /** The floor while waiting, then spilling through the hook when the floor cannot cover. */
  private final MemoryManager.LocalBytes floorOrSpillWhileWaiting =
      new MemoryManager.LocalBytes() {
        @Override
        public long take(long bytes) {
          long taken = takeFloor(bytes);
          SpillHook hook = spillHook;
          if (taken < bytes && hook != null && hook.free(bytes - taken) > 0) {
            taken += takeFloor(bytes - taken);
          }
          return taken;
        }

        @Override
        public void giveBack(long bytes) {
          returnFloor(bytes);
        }
      };

  private final SegmentLifetimeMode segmentLifetimeMode;

  /** The execution region of {@code EXECUTION_REGION} mode; {@code null} in the other modes. */
  private final ExecutionRegion region;

  /** The stream region of {@code RESULT_STREAM_REGION} mode; {@code null} in the other modes. */
  private final ResultStreamRegion resultRegion;

  /**
   * Creates a standalone root governor with the hard limit {@code limitBytes} reporting into {@code
   * metrics}, using the default {@link SegmentLifetimeMode#OWNER} segment lifetime. For unit tests
   * and benchmarks; production governors are {@link #child children} of a database budget.
   */
  public MemoryGovernor(long limitBytes, MemoryMetrics metrics) {
    this(limitBytes, metrics, SegmentLifetimeMode.OWNER);
  }

  /**
   * Creates a standalone root governor with the hard limit {@code limitBytes} reporting into {@code
   * metrics}: its private budget equals the limit, so only the limit ever denies. A limit of zero
   * admits no positive reservation; negative limits are rejected. Every owner allocated or adopted
   * under this governor scopes its segments by {@code segmentLifetimeMode}; an {@code
   * EXECUTION_REGION} governor uses {@link ExecutionRegion.Settings#defaults} for its limit.
   */
  public MemoryGovernor(
      long limitBytes, MemoryMetrics metrics, SegmentLifetimeMode segmentLifetimeMode) {
    this(
        standaloneHolder(limitBytes),
        limitBytes,
        0,
        metrics,
        segmentLifetimeMode,
        ExecutionRegion.Settings.defaults(limitBytes));
  }

  /**
   * Creates a standalone root governor in {@link SegmentLifetimeMode#EXECUTION_REGION} mode whose
   * region uses {@code regionSettings}; for unit tests and benchmarks.
   */
  public MemoryGovernor(
      long limitBytes, MemoryMetrics metrics, ExecutionRegion.Settings regionSettings) {
    this(
        standaloneHolder(limitBytes),
        limitBytes,
        0,
        metrics,
        SegmentLifetimeMode.EXECUTION_REGION,
        regionSettings);
  }

  /**
   * Creates a standalone root governor in {@link SegmentLifetimeMode#RESULT_STREAM_REGION} mode
   * whose stream region uses {@code streamSettings}; for unit tests and benchmarks.
   */
  public MemoryGovernor(
      long limitBytes, MemoryMetrics metrics, ResultStreamRegion.Settings streamSettings) {
    this(standaloneHolder(limitBytes), limitBytes, 0, metrics, streamSettings);
  }

  private MemoryGovernor(
      MemoryManager.Holder holder,
      long limitBytes,
      long floorBytes,
      MemoryMetrics metrics,
      ResultStreamRegion.Settings streamSettings) {
    this(
        holder,
        limitBytes,
        floorBytes,
        metrics,
        SegmentLifetimeMode.RESULT_STREAM_REGION,
        null,
        streamSettings);
  }

  private MemoryGovernor(
      MemoryManager.Holder holder,
      long limitBytes,
      long floorBytes,
      MemoryMetrics metrics,
      SegmentLifetimeMode segmentLifetimeMode,
      ExecutionRegion.Settings regionSettings) {
    this(
        holder,
        limitBytes,
        floorBytes,
        metrics,
        segmentLifetimeMode,
        regionSettings,
        ResultStreamRegion.Settings.defaults(limitBytes));
  }

  private MemoryGovernor(
      MemoryManager.Holder holder,
      long limitBytes,
      long floorBytes,
      MemoryMetrics metrics,
      SegmentLifetimeMode segmentLifetimeMode,
      ExecutionRegion.Settings regionSettings,
      ResultStreamRegion.Settings streamSettings) {
    if (metrics == null) {
      throw new IllegalArgumentException("metrics");
    }
    if (segmentLifetimeMode == null) {
      throw new IllegalArgumentException("segmentLifetimeMode");
    }
    if (floorBytes < 0 || floorBytes > limitBytes) {
      throw new IllegalArgumentException(
          "memory floor " + floorBytes + " outside [0, limit " + limitBytes + "]");
    }
    this.holder = holder;
    this.arenaCensus = holder.arenaCensusRow();
    this.limitBytes = limitBytes;
    this.floorBytes = floorBytes;
    this.floorRemaining = new AtomicLong();
    this.metrics = metrics;
    this.segmentLifetimeMode = segmentLifetimeMode;
    if (segmentLifetimeMode == SegmentLifetimeMode.EXECUTION_REGION) {
      if (regionSettings == null) {
        throw new IllegalArgumentException("regionSettings");
      }
      this.region = new ExecutionRegion(this, regionSettings);
    } else {
      this.region = null;
    }
    if (segmentLifetimeMode == SegmentLifetimeMode.RESULT_STREAM_REGION) {
      if (streamSettings == null) {
        throw new IllegalArgumentException("streamSettings");
      }
      this.resultRegion = new ResultStreamRegion(this, streamSettings);
    } else {
      this.resultRegion = null;
    }
  }

  private static MemoryManager.Holder standaloneHolder(long limitBytes) {
    if (limitBytes < 0) {
      throw new IllegalArgumentException("negative memory limit: " + limitBytes);
    }
    // A budget must be positive; a zero limit still denies every positive request first.
    MemoryManager manager =
        new MemoryManager(
            Math.max(1, limitBytes),
            limitBytes,
            Duration.ofMillis(Limits.MEMORY_WAIT_TIMEOUT_MILLIS));
    return manager.createHolder("standalone governor", MemoryPool.EXECUTION);
  }

  /**
   * Creates a governor under {@code manager} with a new holder named {@code holderName} in {@code
   * pool}, and reserves its floor of {@code floorBytes} from the budget with the waiting path, so a
   * query that obtains its floor keeps it until {@link #close()}.
   *
   * @throws MemoryBudgetExceededException if the floor cannot be reserved within the wait timeout;
   *     nothing stays reserved
   * @throws java.util.concurrent.CancellationException if the wait was cancelled
   */
  public static MemoryGovernor child(
      MemoryManager manager,
      MemoryPool pool,
      String holderName,
      long limitBytes,
      long floorBytes,
      MemoryMetrics metrics) {
    return child(
        manager,
        pool,
        holderName,
        limitBytes,
        floorBytes,
        metrics,
        SegmentLifetimeMode.OWNER,
        null);
  }

  /**
   * Creates a governor like {@link #child(MemoryManager, MemoryPool, String, long, long,
   * MemoryMetrics)} whose owners scope their segments by {@code segmentLifetimeMode}. An {@code
   * EXECUTION_REGION} governor uses {@code regionSettings}, or {@link
   * ExecutionRegion.Settings#defaults} for {@code limitBytes} when it is {@code null}; the other
   * modes ignore it. A {@code RESULT_STREAM_REGION} governor uses {@link
   * ResultStreamRegion.Settings#defaults} for {@code limitBytes}.
   */
  public static MemoryGovernor child(
      MemoryManager manager,
      MemoryPool pool,
      String holderName,
      long limitBytes,
      long floorBytes,
      MemoryMetrics metrics,
      SegmentLifetimeMode segmentLifetimeMode,
      ExecutionRegion.Settings regionSettings) {
    if (limitBytes < 0) {
      throw new IllegalArgumentException("negative memory limit: " + limitBytes);
    }
    MemoryManager.Holder holder = manager.createHolder(holderName, pool);
    try {
      MemoryGovernor governor =
          new MemoryGovernor(
              holder,
              limitBytes,
              floorBytes,
              metrics,
              segmentLifetimeMode,
              regionSettings != null
                  ? regionSettings
                  : ExecutionRegion.Settings.defaults(limitBytes));
      manager.reserve(holder, floorBytes);
      governor.floorRemaining.set(floorBytes);
      return governor;
    } catch (RuntimeException | Error failure) {
      holder.close();
      throw failure;
    }
  }

  /**
   * Installs the hook a denied reservation calls to spill before it fails at the limit or waits for
   * the budget; {@code null} removes it.
   */
  public void spillHook(SpillHook hook) {
    this.spillHook = hook;
  }

  /** How owners under this governor scope their bounded segments. */
  public SegmentLifetimeMode segmentLifetimeMode() {
    return segmentLifetimeMode;
  }

  /** The execution region of {@code EXECUTION_REGION} mode, or {@code null} in the other modes. */
  public ExecutionRegion region() {
    return region;
  }

  /**
   * The client-result stream region of {@code RESULT_STREAM_REGION} mode, or {@code null} in the
   * other modes.
   */
  public ResultStreamRegion resultRegion() {
    return resultRegion;
  }

  /** The arena census row that every arena of this governor's owners and region counts in. */
  ArenaCensus.Row arenaCensus() {
    return arenaCensus;
  }

  /** The configured hard limit in bytes. */
  public long limitBytes() {
    return limitBytes;
  }

  /** The metrics instance every governed allocation reports into. */
  public MemoryMetrics metrics() {
    return metrics;
  }

  /** The budget holder every admitted byte of this governor is reserved under. */
  public MemoryManager.Holder holder() {
    return holder;
  }

  /** The floor reserved at creation; 0 for standalone governors. */
  public long floorBytes() {
    return floorBytes;
  }

  /**
   * Ends every current and future budget wait of this governor with a cancellation; idempotent and
   * callable from any thread.
   */
  public void cancelWaits() {
    holder.cancelWaits();
  }

  /**
   * Ends the execution or result-stream region, if any, then returns the unused floor to the budget
   * and closes the holder; idempotent. Bytes still outstanding, such as those of a live result,
   * stay reserved under the holder until released. A region whose members are still open stays
   * allocated and accounted as a leak: the floor and holder still close, and the region's failure
   * is thrown afterwards.
   *
   * @throws IllegalStateException if the region still had open members
   */
  public void close() {
    RuntimeException regionFailure = null;
    try {
      if (region != null) {
        region.close();
      }
      if (resultRegion != null) {
        resultRegion.close();
      }
    } catch (RuntimeException failure) {
      regionFailure = failure;
    }
    long unused = floorRemaining.getAndSet(FLOOR_CLOSED);
    if (unused > 0) {
      holder.manager().release(holder, unused);
    }
    holder.close();
    if (regionFailure != null) {
      throw regionFailure;
    }
  }

  /**
   * Reserves {@code bytes} for an imminent allocation of the complete aligned target. Admission is
   * one compare-and-set against the outstanding total, so the limit decision is exact under
   * concurrent reservers without a monitor, followed by the budget reservation, which may evict and
   * wait.
   *
   * @throws MemoryLimitExceededException if the reservation would exceed the limit; a {@link
   *     MemoryBudgetExceededException} if it fits the limit but not the budget. Either way no state
   *     changed
   */
  public void reserve(long bytes) {
    checkRequest(bytes);
    if (bytes == 0) {
      return;
    }
    admit(bytes, 0);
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
    releaseToBudget(bytes);
  }

  /** Releases live allocation bytes when an allocation is physically released. */
  public void releaseAllocation(long bytes) {
    checkRequest(bytes);
    if (bytes == 0) {
      return;
    }
    metrics.releaseBytes(bytes);
    outstanding.addAndGet(-bytes);
    releaseToBudget(bytes);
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
   * Grants {@code bytes} of worker credit when the limit and the budget admit them without waiting;
   * changes nothing otherwise.
   */
  boolean tryGrantCredit(long bytes) {
    if (bytes == 0) {
      return true;
    }
    if (!tryAdmitLimit(bytes)) {
      return false;
    }
    if (!tryReserveFromBudget(bytes)) {
      outstanding.addAndGet(-bytes);
      return false;
    }
    metrics.addCreditBytes(bytes);
    return true;
  }

  /**
   * Grants exactly {@code bytes} of worker credit after the worker returned {@code
   * callerCreditReturned} bytes of its own: an immediate limit denial, or the budget's waiting
   * path.
   *
   * @throws MemoryLimitExceededException on denial; no state changed
   */
  void grantCredit(long bytes, long callerCreditReturned) {
    admit(bytes, callerCreditReturned);
    metrics.addCreditBytes(bytes);
  }

  /** Returns unused worker credit to the global budget. */
  void returnCredit(long bytes) {
    if (bytes == 0) {
      return;
    }
    metrics.addCreditBytes(-bytes);
    outstanding.addAndGet(-bytes);
    releaseToBudget(bytes);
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

  /** Both admission steps with the budget's waiting path; rolls the limit step back on failure. */
  private void admit(long bytes, long callerCreditReturned) {
    if (!tryAdmitLimit(bytes) && !spillThenAdmitLimit(bytes)) {
      throw denial(bytes, callerCreditReturned);
    }
    try {
      reserveFromBudget(bytes);
    } catch (RuntimeException | Error failure) {
      outstanding.addAndGet(-bytes);
      throw failure;
    }
  }

  /**
   * Spills through the hook until {@code bytes} fit the limit or nothing spillable is left; every
   * round frees the current shortfall on the calling thread.
   */
  private boolean spillThenAdmitLimit(long bytes) {
    SpillHook hook = spillHook;
    if (hook == null) {
      return false;
    }
    while (true) {
      long shortfall = Math.max(1, outstanding.get() + bytes - limitBytes);
      if (hook.free(shortfall) <= 0) {
        return tryAdmitLimit(bytes);
      }
      if (tryAdmitLimit(bytes)) {
        return true;
      }
    }
  }

  private void reserveFromBudget(long bytes) {
    long fromFloor = takeFloor(bytes);
    long rest = bytes - fromFloor;
    if (rest == 0) {
      return;
    }
    SpillHook hook = spillHook;
    long fromBudget;
    try {
      // While it waits, floor bytes that sibling workers release reach this reservation too, and
      // with spilling on every poll, the first one before any park, spills what is spillable
      // after the manager evicted the evictable pools.
      fromBudget =
          holder
              .manager()
              .reserve(
                  holder, rest, hook != null ? floorOrSpillWhileWaiting : floorBytesWhileWaiting);
    } catch (RuntimeException | Error failure) {
      returnFloor(fromFloor);
      throw failure;
    }
    aboveFloor.addAndGet(fromBudget);
  }

  private boolean tryReserveFromBudget(long bytes) {
    long fromFloor = takeFloor(bytes);
    long rest = bytes - fromFloor;
    if (rest == 0) {
      return true;
    }
    if (!holder.manager().tryReserve(holder, rest)) {
      returnFloor(fromFloor);
      return false;
    }
    aboveFloor.addAndGet(rest);
    return true;
  }

  /**
   * Returns {@code bytes} to the budget: bytes above the floor first, then refills the floor. After
   * close the floor no longer refills and everything goes back to the budget.
   */
  private void releaseToBudget(long bytes) {
    long fromAbove = takeAtMost(aboveFloor, bytes);
    long notAbsorbed = (bytes - fromAbove) - refillFloor(bytes - fromAbove);
    long toBudget = fromAbove + notAbsorbed;
    if (toBudget > 0) {
      holder.manager().release(holder, toBudget);
    }
  }

  /** Takes up to {@code bytes} of the unconsumed floor; returns the amount taken. */
  private long takeFloor(long bytes) {
    if (floorBytes == 0) {
      return 0;
    }
    while (true) {
      long remaining = floorRemaining.get();
      if (remaining <= 0) {
        return 0;
      }
      long taken = Math.min(remaining, bytes);
      if (floorRemaining.compareAndSet(remaining, remaining - taken)) {
        return taken;
      }
    }
  }

  private void returnFloor(long bytes) {
    long notAbsorbed = bytes - refillFloor(bytes);
    if (notAbsorbed > 0) {
      holder.manager().release(holder, notAbsorbed);
    }
  }

  /** Refills the floor with up to {@code bytes}, never above its size; returns the amount kept. */
  private long refillFloor(long bytes) {
    if (floorBytes == 0 || bytes == 0) {
      return 0;
    }
    while (true) {
      long remaining = floorRemaining.get();
      if (remaining == FLOOR_CLOSED) {
        return 0;
      }
      long kept = Math.min(bytes, floorBytes - remaining);
      if (floorRemaining.compareAndSet(remaining, remaining + kept)) {
        return kept;
      }
    }
  }

  private static long takeAtMost(AtomicLong counter, long bytes) {
    while (true) {
      long current = counter.get();
      if (current <= 0) {
        return 0;
      }
      long taken = Math.min(current, bytes);
      if (counter.compareAndSet(current, current - taken)) {
        return taken;
      }
    }
  }

  private boolean tryAdmitLimit(long bytes) {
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
