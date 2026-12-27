package io.github.semyonsinchenko.ladybug4j.common.memory;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.accounting.MemoryBudgetExceededException;
import io.github.semyonsinchenko.ladybug4j.common.memory.accounting.MemorySizes;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.function.LongSupplier;

/**
 * The single memory budget of one database, divided into the named {@link MemoryPool}s. Every
 * reservation goes through a {@link Holder}, so denials and leak reports can name who holds what.
 * Query governors are children: they reach the budget only when worker credit is refilled or
 * returned, never per batch.
 *
 * <p>Admission holds no lock. The {@code total} and each evictable pool's {@code current} are
 * advanced by compare-and-set against the budget and the pool's share, so both hold at every
 * instant. Release only decrements atomics: it never takes a lock and never wakes a waiter. Waiters
 * poll every {@link Limits#TASK_POLL_MILLIS} instead, which keeps release safe on foreign threads
 * such as Arrow release callbacks.
 *
 * <p>A non-evictable reservation that does not fit asks the registered evictors of {@link
 * MemoryPool#PAGE_CACHE} and then {@link MemoryPool#DERIVED} for the shortfall, retries, and then
 * waits up to the wait timeout, observing its holder's cancellation. An evictable reservation that
 * does not fit is denied immediately.
 *
 * <p>Lifetime: owned by a database ({@code EXECUTION_GLOBAL}) and closed after every other cleanup
 * step. After {@link #close()} new reservations are rejected and releases are still accepted.
 */
public final class MemoryManager {

  private static final long POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(Limits.TASK_POLL_MILLIS);
  private static final MemoryPool[] EVICTION_ORDER = {MemoryPool.PAGE_CACHE, MemoryPool.DERIVED};

  private final long budgetBytes;
  private final long queryLimitBytes;

  /** The process-level budget this budget also draws from, or {@code null}. */
  private final SharedMemoryBudget shared;

  private final long waitTimeoutNanos;

  /** The clock of memory waits; read only on the waiting path. */
  private final LongSupplier nanoClock;

  private final AtomicLong total = new AtomicLong();
  private final PoolState[] pools;

  /**
   * Listed holders, each with the token of its current listing. Pruning a finished holder removes
   * it only together with the token it observed, so a holder that {@link #moveToPool} reopened and
   * re-listed under a new token is never dropped by a racing prune.
   */
  private final ConcurrentHashMap<Holder, Object> holders = new ConcurrentHashMap<>();

  private final AtomicLong releaseFailures = new AtomicLong();
  private final AtomicLong exportInteropCopyBytes = new AtomicLong();
  private final AtomicLong exportCopiedBytes = new AtomicLong();
  private final ArenaCensus arenaCensus = new ArenaCensus();

  private volatile boolean closed;

  /**
   * Creates a budget of {@code budgetBytes} whose pool shares come from the {@link Limits}
   * percentages. The effective per-query limit is the smaller of {@code queryMemoryLimitBytes} and
   * the budget.
   *
   * @throws IllegalArgumentException for a non-positive budget, a negative query limit, or a
   *     non-positive wait timeout
   */
  public MemoryManager(long budgetBytes, long queryMemoryLimitBytes, Duration waitTimeout) {
    this(budgetBytes, queryMemoryLimitBytes, waitTimeout, System::nanoTime, null);
  }

  /**
   * {@link #MemoryManager(long, long, Duration)} that also draws every reservation from {@code
   * shared}, when not {@code null}: the budget is the smaller of {@code budgetBytes} and the shared
   * budget, and a reservation fits only when it fits both. The manager joins {@code shared} now and
   * leaves it on {@link #close()}.
   */
  public MemoryManager(
      long budgetBytes,
      long queryMemoryLimitBytes,
      Duration waitTimeout,
      SharedMemoryBudget shared) {
    this(budgetBytes, queryMemoryLimitBytes, waitTimeout, System::nanoTime, shared);
  }

  /**
   * {@link #MemoryManager(long, long, Duration)} whose waits measure their timeout on {@code
   * nanoClock} instead of {@link System#nanoTime()}. A waiter still polls every {@link
   * Limits#TASK_POLL_MILLIS} of real time, so a test that advances the clock past the timeout ends
   * the wait at the next poll.
   */
  MemoryManager(
      long budgetBytes, long queryMemoryLimitBytes, Duration waitTimeout, LongSupplier nanoClock) {
    this(budgetBytes, queryMemoryLimitBytes, waitTimeout, nanoClock, null);
  }

  private MemoryManager(
      long budgetBytes,
      long queryMemoryLimitBytes,
      Duration waitTimeout,
      LongSupplier nanoClock,
      SharedMemoryBudget shared) {
    if (nanoClock == null) {
      throw new IllegalArgumentException("nanoClock");
    }
    if (budgetBytes <= 0) {
      throw new IllegalArgumentException("memory budget must be positive: " + budgetBytes);
    }
    if (queryMemoryLimitBytes < 0) {
      throw new IllegalArgumentException("negative query memory limit: " + queryMemoryLimitBytes);
    }
    if (waitTimeout == null || waitTimeout.isNegative() || waitTimeout.isZero()) {
      throw new IllegalArgumentException("memory wait timeout must be positive: " + waitTimeout);
    }
    if (shared != null) {
      budgetBytes = Math.min(budgetBytes, shared.budgetBytes());
    }
    this.budgetBytes = budgetBytes;
    this.shared = shared;
    this.queryLimitBytes = Math.min(queryMemoryLimitBytes, budgetBytes);
    this.waitTimeoutNanos = waitTimeout.toNanos();
    this.nanoClock = nanoClock;
    MemoryPool[] values = MemoryPool.values();
    this.pools = new PoolState[values.length];
    for (MemoryPool pool : values) {
      pools[pool.ordinal()] = new PoolState(pool, shareOf(budgetBytes, pool.sharePercent()));
    }
    if (shared != null) {
      shared.join(this);
    }
  }

  /** {@code budget * percent / 100} without overflow, rounded down. */
  static long shareOf(long budget, int percent) {
    return budget / 100 * percent + budget % 100 * percent / 100;
  }

  /** The total budget in bytes. */
  public long budgetBytes() {
    return budgetBytes;
  }

  /** The effective per-query limit: the smaller of the configured limit and the budget. */
  public long queryLimitBytes() {
    return queryLimitBytes;
  }

  /** The current bytes of {@code pool}; one atomic read, for the memory planner's room. */
  public long currentBytes(MemoryPool pool) {
    return pools[pool.ordinal()].current.get();
  }

  /** The bound of every memory wait, in nanoseconds; other resource waits reuse it. */
  public long waitTimeoutNanos() {
    return waitTimeoutNanos;
  }

  /** The share of {@code pool}; a hard cap only for evictable pools. */
  public long shareBytes(MemoryPool pool) {
    return pools[pool.ordinal()].shareBytes;
  }

  /** The bytes currently reserved across all pools. */
  public long totalBytes() {
    return total.get();
  }

  /**
   * Creates a holder named {@code name} in {@code pool}. Holders are created per query or per
   * database structure, never per batch.
   *
   * @throws IllegalStateException if the budget has closed
   */
  public Holder createHolder(String name, MemoryPool pool) {
    if (name == null || pool == null) {
      throw new IllegalArgumentException("holder name and pool are required");
    }
    requireOpen();
    pruneFinishedHolders();
    Holder holder = new Holder(this, name, pool);
    holders.put(holder, new Object());
    return holder;
  }

  /**
   * Registers {@code evictor} for the evictable {@code pool}. Registration is rare; the evictor
   * list is copy-on-write.
   */
  public void registerEvictor(MemoryPool pool, MemoryEvictor evictor) {
    if (!pool.evictable()) {
      throw new IllegalArgumentException("pool " + pool + " is not evictable");
    }
    if (evictor == null) {
      throw new IllegalArgumentException("evictor");
    }
    pools[pool.ordinal()].evictors.add(evictor);
  }

  /**
   * Reserves {@code bytes} for {@code holder} in its pool. An evictable pool admits only within its
   * share and the free budget, and is otherwise denied immediately. A non-evictable pool evicts,
   * retries, and then waits up to the wait timeout.
   *
   * @throws MemoryBudgetExceededException if the reservation does not fit; no state changed
   * @throws CancellationException if the holder's waits were cancelled while it waited
   * @throws IllegalStateException if the budget has closed
   */
  public void reserve(Holder holder, long bytes) {
    reserve(holder, bytes, LocalBytes.NONE);
  }

  /**
   * {@link #reserve(Holder, long)} for a holder whose owner may free bytes of its own while this
   * reservation waits: every wait poll first takes what {@code local} can supply, so the wait ends
   * as soon as those bytes plus the free budget cover the request. On failure every byte taken from
   * {@code local} is given back to it.
   *
   * @return the bytes reserved from the budget; the rest of {@code bytes} came from {@code local}
   * @throws MemoryBudgetExceededException if the reservation does not fit; no state changed
   * @throws CancellationException if the holder's waits were cancelled while it waited
   * @throws IllegalStateException if the budget has closed
   */
  public long reserve(Holder holder, long bytes, LocalBytes local) {
    checkRequest(holder, bytes);
    requireOpen();
    if (bytes == 0 || tryAdmit(holder, bytes)) {
      return bytes;
    }
    PoolState pool = pools[holder.pool.ordinal()];
    if (holder.pool.evictable()) {
      pool.denials.incrementAndGet();
      throw exceeded(holder, bytes, 0);
    }
    evict(bytes);
    if (tryAdmit(holder, bytes)) {
      return bytes;
    }
    return waitAndAdmit(holder, bytes, pool, local);
  }

  /**
   * Bytes a holder's owner already holds and can hand to one of its own waiting reservations, such
   * as a query's unused minimum that a sibling worker refilled.
   */
  public interface LocalBytes {

    /** Supplies nothing. */
    LocalBytes NONE =
        new LocalBytes() {
          @Override
          public long take(long bytes) {
            return 0;
          }

          @Override
          public void giveBack(long bytes) {}
        };

    /** Takes at most {@code bytes}; returns the amount taken. Non-blocking. */
    long take(long bytes);

    /** Returns {@code bytes} earlier taken by {@link #take} when the reservation fails. */
    void giveBack(long bytes);
  }

  /**
   * One admission attempt without eviction or waiting.
   *
   * @return whether {@code bytes} were reserved; on false nothing changed
   * @throws IllegalStateException if the budget has closed
   */
  public boolean tryReserve(Holder holder, long bytes) {
    checkRequest(holder, bytes);
    requireOpen();
    return bytes == 0 || tryAdmit(holder, bytes);
  }

  /**
   * Releases {@code bytes} of {@code holder}. Lock-free and non-blocking from any thread; accepted
   * after close.
   */
  public void release(Holder holder, long bytes) {
    checkRequest(holder, bytes);
    if (bytes == 0) {
      return;
    }
    holder.bytes.addAndGet(-bytes);
    pools[holder.pool.ordinal()].current.addAndGet(-bytes);
    total.addAndGet(-bytes);
    if (shared != null) {
      shared.subtract(bytes);
    }
  }

  /**
   * Moves every byte of the closed {@link MemoryPool#EXECUTION} holder {@code holder} into the
   * non-evictable {@code pool}, renames the holder {@code name}, and reopens it. The budget total
   * is untouched, so the move can never be denied, never waits, and never evicts; the target pool's
   * high-water mark is raised.
   *
   * <p>The caller guarantees that no other thread releases the holder's bytes during the move: the
   * holder's bytes are read once and moved between the two pool counters, and a concurrent release
   * would be charged to whichever pool the holder names at that instant.
   *
   * @throws IllegalArgumentException if the holder is open, its pool is not {@code EXECUTION}, or
   *     {@code pool} is evictable or {@code EXECUTION}
   */
  public void moveToPool(Holder holder, MemoryPool pool, String name) {
    if (holder == null || holder.manager != this) {
      throw new IllegalArgumentException("holder does not belong to this memory budget");
    }
    if (pool == null || name == null) {
      throw new IllegalArgumentException("target pool and holder name are required");
    }
    if (!holder.closed) {
      throw new IllegalArgumentException("holder '" + holder.name + "' is still open");
    }
    if (holder.pool != MemoryPool.EXECUTION) {
      throw new IllegalArgumentException(
          "holder '" + holder.name + "' is in " + holder.pool + ", not EXECUTION");
    }
    if (pool.evictable() || pool == MemoryPool.EXECUTION) {
      throw new IllegalArgumentException("cannot move holder bytes into " + pool);
    }
    long bytes = holder.bytes.get();
    PoolState target = pools[pool.ordinal()];
    target.raiseHighWater(target.current.addAndGet(bytes));
    holder.pool = pool;
    holder.name = name;
    holder.closed = false;
    holders.put(holder, new Object());
    pools[MemoryPool.EXECUTION.ordinal()].current.addAndGet(-bytes);
  }

  private void pruneFinishedHolders() {
    for (Map.Entry<Holder, Object> listed : holders.entrySet()) {
      if (listed.getKey().finished()) {
        holders.remove(listed.getKey(), listed.getValue());
      }
    }
  }

  /**
   * A snapshot of the budget, followed by the JVM's own memory regions; it never blocks
   * reservations or releases.
   */
  public MemoryStatus status() {
    List<MemoryStatus.PoolStatus> poolStatus = new ArrayList<>(pools.length);
    for (PoolState pool : pools) {
      poolStatus.add(pool.status());
    }
    List<MemoryStatus.HolderStatus> holderStatus = new ArrayList<>();
    for (Holder holder : holders.keySet()) {
      if (!holder.finished()) {
        holderStatus.add(holder.status());
      }
    }
    return new MemoryStatus(
        budgetBytes,
        queryLimitBytes,
        exportInteropCopyBytes.get(),
        exportCopiedBytes.get(),
        poolStatus,
        holderStatus,
        arenaCensus.snapshot(),
        MemoryStatus.JvmMemory.read(),
        MemoryStatus.SpillStatus.OFF,
        List.of(),
        shared == null ? MemoryStatus.SharedBudgetStatus.NONE : shared.status());
  }

  /**
   * Closes the budget: new holders and reservations are rejected from now on, releases are still
   * accepted. Idempotent.
   *
   * @return the holders that still hold bytes, except those marked {@link Holder#markLiveExport()
   *     live exports}; empty after a clean shutdown
   */
  public List<MemoryStatus.HolderStatus> close() {
    closed = true;
    if (shared != null) {
      shared.leave(this);
    }
    List<MemoryStatus.HolderStatus> leaked = new ArrayList<>();
    for (Holder holder : holders.keySet()) {
      long held = holder.bytes.get();
      if (held != 0 && !holder.liveExport) {
        leaked.add(new MemoryStatus.HolderStatus(holder.name, holder.pool, held));
      }
    }
    return leaked;
  }

  /**
   * Counts one release that failed where it cannot be reported to a caller, such as a cleanup run
   * from an Arrow release callback. Lock-free and callable from any thread, also after close.
   */
  public void recordReleaseFailure() {
    releaseFailures.incrementAndGet();
  }

  /**
   * Adds the copies of one exported batch as it is handed to its consumer: {@code interopBytes}
   * interop copies within {@code copiedBytes} copied over every reason. Lock-free, callable from
   * any thread.
   */
  public void recordExportCopies(long interopBytes, long copiedBytes) {
    exportInteropCopyBytes.addAndGet(interopBytes);
    exportCopiedBytes.addAndGet(copiedBytes);
  }

  /** The number of {@link #recordReleaseFailure() recorded} release failures. */
  public long releaseFailures() {
    return releaseFailures.get();
  }

  /** Whether {@link #close()} ran. */
  public boolean isClosed() {
    return closed;
  }

  private boolean tryAdmit(Holder holder, long bytes) {
    PoolState pool = pools[holder.pool.ordinal()];
    long poolBytes;
    if (holder.pool.evictable()) {
      poolBytes = addWithin(pool.current, bytes, pool.shareBytes);
      if (poolBytes < 0) {
        return false;
      }
      if (addWithin(total, bytes, budgetBytes) < 0) {
        pool.current.addAndGet(-bytes);
        return false;
      }
      if (shared != null && !shared.tryAdd(bytes)) {
        total.addAndGet(-bytes);
        pool.current.addAndGet(-bytes);
        return false;
      }
    } else {
      if (addWithin(total, bytes, budgetBytes) < 0) {
        return false;
      }
      if (shared != null && !shared.tryAdd(bytes)) {
        total.addAndGet(-bytes);
        return false;
      }
      poolBytes = pool.current.addAndGet(bytes);
    }
    pool.raiseHighWater(poolBytes);
    holder.bytes.addAndGet(bytes);
    return true;
  }

  /** Adds {@code bytes} when the result stays within {@code cap}; returns it, or -1. */
  private static long addWithin(AtomicLong counter, long bytes, long cap) {
    while (true) {
      long current = counter.get();
      long next = MemorySizes.checkedAdd(current, bytes);
      if (next > cap) {
        return -1;
      }
      if (counter.compareAndSet(current, next)) {
        return next;
      }
    }
  }

  /**
   * Asks this budget's evictable pools, in order, to release the shortfall of a {@code bytes}
   * request; with a shared budget, then the other members' evictable pools for what the shared
   * budget still lacks.
   */
  private void evict(long bytes) {
    long shortfall = bytes - (budgetBytes - total.get());
    if (shared != null) {
      shortfall = Math.max(shortfall, shared.shortfall(bytes));
    }
    evictLocal(shortfall);
    if (shared != null) {
      long sharedShortfall = shared.shortfall(bytes);
      if (sharedShortfall > 0) {
        shared.evictOthers(this, sharedShortfall);
      }
    }
  }

  /**
   * Asks this budget's evictable pools, in order, to release {@code shortfall} bytes; returns the
   * bytes released. Never waits.
   */
  long evictLocal(long shortfall) {
    long released = 0;
    for (MemoryPool evictable : EVICTION_ORDER) {
      PoolState pool = pools[evictable.ordinal()];
      for (MemoryEvictor evictor : pool.evictors) {
        if (released >= shortfall) {
          return released;
        }
        long evicted = evictor.evict(evictable, shortfall - released);
        if (evicted > 0) {
          pool.evictions.incrementAndGet();
          pool.evictedBytes.addAndGet(evicted);
          released += evicted;
        }
      }
    }
    return released;
  }

  /** Waits for {@code bytes}; returns the bytes reserved from the budget, the rest is local. */
  private long waitAndAdmit(Holder holder, long bytes, PoolState pool, LocalBytes local) {
    long start = nanoClock.getAsLong();
    long deadline = start + waitTimeoutNanos;
    long needed = bytes;
    boolean admitted = false;
    boolean waited = false;
    try {
      while (true) {
        if (holder.cancelled || Thread.currentThread().isInterrupted()) {
          throw new CancellationException(
              "memory wait of '" + holder.name + "' in " + holder.pool + " was cancelled");
        }
        long remaining = deadline - nanoClock.getAsLong();
        if (remaining <= 0) {
          pool.denials.incrementAndGet();
          throw exceeded(holder, bytes, nanoClock.getAsLong() - start);
        }
        requireOpen();
        needed -= local.take(needed);
        if (needed == 0) {
          admitted = true;
          return 0;
        }
        evict(needed);
        if (tryAdmit(holder, needed)) {
          admitted = true;
          return needed;
        }
        if (!waited) {
          // A wait counts once it parks: local bytes or a spill may cover the request first.
          pool.waits.incrementAndGet();
          waited = true;
        }
        LockSupport.parkNanos(Math.min(remaining, POLL_NANOS));
      }
    } finally {
      if (waited) {
        pool.waitNanos.addAndGet(nanoClock.getAsLong() - start);
      }
      if (!admitted && needed < bytes) {
        local.giveBack(bytes - needed);
      }
    }
  }

  /** The managed memory error; built only on the failure path. */
  private MemoryBudgetExceededException exceeded(Holder holder, long bytes, long waitedNanos) {
    long reserved = total.get();
    StringBuilder message =
        new StringBuilder("memory budget denied: pool ")
            .append(holder.pool)
            .append(" holder '")
            .append(holder.name)
            .append("' requested ")
            .append(bytes)
            .append(" bytes; budget ")
            .append(budgetBytes)
            .append(", free ")
            .append(Math.max(0, budgetBytes - reserved))
            .append(", pool share ")
            .append(pools[holder.pool.ordinal()].shareBytes);
    if (shared != null) {
      message
          .append(", shared budget ")
          .append(shared.budgetBytes())
          .append(", shared free ")
          .append(Math.max(0, shared.budgetBytes() - shared.totalBytes()));
    }
    message
        .append(", waited ")
        .append(TimeUnit.NANOSECONDS.toMillis(waitedNanos))
        .append(" ms; holders:");
    for (Holder other : holders.keySet()) {
      long held = other.bytes.get();
      if (held != 0) {
        message
            .append(" '")
            .append(other.name)
            .append("' ")
            .append(other.pool)
            .append(' ')
            .append(held)
            .append(" bytes;");
      }
    }
    return new MemoryBudgetExceededException(message.toString(), holder.pool, bytes);
  }

  private void requireOpen() {
    if (closed) {
      throw new IllegalStateException("memory budget is closed");
    }
  }

  private void checkRequest(Holder holder, long bytes) {
    if (holder == null || holder.manager != this) {
      throw new IllegalArgumentException("holder does not belong to this memory budget");
    }
    if (bytes < 0) {
      throw new IllegalArgumentException("negative memory request: " + bytes);
    }
  }

  /**
   * One named holder of budget bytes in one pool. A closed holder stays listed until its bytes
   * return to zero, so bytes of results that outlive their query are still named. {@link
   * MemoryManager#moveToPool} may re-pool and rename a closed holder once.
   *
   * <p>Threading: reservations and releases may come from any thread; {@link #cancelWaits()} may be
   * called from any thread.
   */
  public static final class Holder {

    private final MemoryManager manager;
    private volatile String name;
    private volatile MemoryPool pool;
    private final AtomicLong bytes = new AtomicLong();
    private volatile boolean cancelled;
    private volatile boolean closed;
    private volatile boolean liveExport;

    private Holder(MemoryManager manager, String name, MemoryPool pool) {
      this.manager = manager;
      this.name = name;
      this.pool = pool;
    }

    /** The arena census row of this holder's kind; resolved once per governor. */
    ArenaCensus.Row arenaCensusRow() {
      return manager.arenaCensus.row(pool, name);
    }

    /** The manager this holder reserves from. */
    public MemoryManager manager() {
      return manager;
    }

    /** The holder's diagnostic name. */
    public String name() {
      return name;
    }

    /** The pool every reservation of this holder draws from. */
    public MemoryPool pool() {
      return pool;
    }

    /** The bytes this holder currently holds. */
    public long bytes() {
      return bytes.get();
    }

    /**
     * Makes every current and future wait of this holder end with a {@link CancellationException}
     * within one poll interval; idempotent and callable from any thread.
     */
    public void cancelWaits() {
      cancelled = true;
    }

    /** Whether {@link #cancelWaits()} ran; waits outside the manager observe it too. */
    public boolean waitsCancelled() {
      return cancelled;
    }

    /**
     * Marks the holder's bytes as held by a live Arrow export, which an external consumer releases
     * on its own schedule and which may outlive the database: {@link MemoryManager#close()} does
     * not report the holder as a leak. Idempotent; the holder stays listed until its bytes return.
     */
    public void markLiveExport() {
      liveExport = true;
    }

    /** Marks the holder closed; it disappears from the status once its bytes reach zero. */
    public void close() {
      closed = true;
    }

    private boolean finished() {
      return closed && bytes.get() == 0;
    }

    private MemoryStatus.HolderStatus status() {
      return new MemoryStatus.HolderStatus(name, pool, bytes.get());
    }
  }

  private static final class PoolState {
    private final MemoryPool pool;
    private final long shareBytes;
    private final AtomicLong current = new AtomicLong();
    private final AtomicLong highWater = new AtomicLong();
    private final AtomicLong evictions = new AtomicLong();
    private final AtomicLong evictedBytes = new AtomicLong();
    private final AtomicLong denials = new AtomicLong();
    private final AtomicLong waits = new AtomicLong();
    private final AtomicLong waitNanos = new AtomicLong();
    private final List<MemoryEvictor> evictors = new CopyOnWriteArrayList<>();

    private PoolState(MemoryPool pool, long shareBytes) {
      this.pool = pool;
      this.shareBytes = shareBytes;
    }

    private void raiseHighWater(long bytes) {
      long seen = highWater.get();
      while (bytes > seen && !highWater.compareAndSet(seen, bytes)) {
        seen = highWater.get();
      }
    }

    private MemoryStatus.PoolStatus status() {
      return new MemoryStatus.PoolStatus(
          pool,
          shareBytes,
          current.get(),
          highWater.get(),
          evictions.get(),
          evictedBytes.get(),
          denials.get(),
          waits.get(),
          waitNanos.get());
    }
  }
}
