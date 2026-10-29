package io.github.semyonsinchenko.ladybug4j.common.memory;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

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
  private final long waitTimeoutNanos;
  private final AtomicLong total = new AtomicLong();
  private final PoolState[] pools;
  private final Set<Holder> holders = ConcurrentHashMap.newKeySet();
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
    if (budgetBytes <= 0) {
      throw new IllegalArgumentException("memory budget must be positive: " + budgetBytes);
    }
    if (queryMemoryLimitBytes < 0) {
      throw new IllegalArgumentException("negative query memory limit: " + queryMemoryLimitBytes);
    }
    if (waitTimeout == null || waitTimeout.isNegative() || waitTimeout.isZero()) {
      throw new IllegalArgumentException("memory wait timeout must be positive: " + waitTimeout);
    }
    this.budgetBytes = budgetBytes;
    this.queryLimitBytes = Math.min(queryMemoryLimitBytes, budgetBytes);
    this.waitTimeoutNanos = waitTimeout.toNanos();
    MemoryPool[] values = MemoryPool.values();
    this.pools = new PoolState[values.length];
    for (MemoryPool pool : values) {
      pools[pool.ordinal()] = new PoolState(pool, shareOf(budgetBytes, pool.sharePercent()));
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
    holders.removeIf(Holder::finished);
    Holder holder = new Holder(this, name, pool);
    holders.add(holder);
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
    checkRequest(holder, bytes);
    requireOpen();
    if (bytes == 0 || tryAdmit(holder, bytes)) {
      return;
    }
    PoolState pool = pools[holder.pool.ordinal()];
    if (holder.pool.evictable()) {
      pool.denials.incrementAndGet();
      throw exceeded(holder, bytes, 0);
    }
    evict(bytes);
    if (tryAdmit(holder, bytes)) {
      return;
    }
    waitAndAdmit(holder, bytes, pool);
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
  }

  /** A snapshot of the budget; it never blocks reservations or releases. */
  public MemoryStatus status() {
    List<MemoryStatus.PoolStatus> poolStatus = new ArrayList<>(pools.length);
    for (PoolState pool : pools) {
      poolStatus.add(pool.status());
    }
    List<MemoryStatus.HolderStatus> holderStatus = new ArrayList<>();
    for (Holder holder : holders) {
      if (!holder.finished()) {
        holderStatus.add(holder.status());
      }
    }
    return new MemoryStatus(budgetBytes, queryLimitBytes, poolStatus, holderStatus);
  }

  /**
   * Closes the budget: new holders and reservations are rejected from now on, releases are still
   * accepted. Idempotent.
   *
   * @return the holders that still hold bytes; empty after a clean shutdown
   */
  public List<MemoryStatus.HolderStatus> close() {
    closed = true;
    List<MemoryStatus.HolderStatus> leaked = new ArrayList<>();
    for (Holder holder : holders) {
      long held = holder.bytes.get();
      if (held != 0) {
        leaked.add(new MemoryStatus.HolderStatus(holder.name, holder.pool, held));
      }
    }
    return leaked;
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
    } else {
      if (addWithin(total, bytes, budgetBytes) < 0) {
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

  /** Asks the evictable pools, in order, to release the shortfall of a {@code bytes} request. */
  private void evict(long bytes) {
    long shortfall = bytes - (budgetBytes - total.get());
    for (MemoryPool evictable : EVICTION_ORDER) {
      PoolState pool = pools[evictable.ordinal()];
      for (MemoryEvictor evictor : pool.evictors) {
        if (shortfall <= 0) {
          return;
        }
        long released = evictor.evict(evictable, shortfall);
        if (released > 0) {
          pool.evictions.incrementAndGet();
          pool.evictedBytes.addAndGet(released);
          shortfall -= released;
        }
      }
    }
  }

  private void waitAndAdmit(Holder holder, long bytes, PoolState pool) {
    pool.waits.incrementAndGet();
    long start = System.nanoTime();
    long deadline = start + waitTimeoutNanos;
    try {
      while (true) {
        if (holder.cancelled || Thread.currentThread().isInterrupted()) {
          throw new CancellationException(
              "memory wait of '" + holder.name + "' in " + holder.pool + " was cancelled");
        }
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) {
          pool.denials.incrementAndGet();
          throw exceeded(holder, bytes, System.nanoTime() - start);
        }
        LockSupport.parkNanos(Math.min(remaining, POLL_NANOS));
        requireOpen();
        evict(bytes);
        if (tryAdmit(holder, bytes)) {
          return;
        }
      }
    } finally {
      pool.waitNanos.addAndGet(System.nanoTime() - start);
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
            .append(pools[holder.pool.ordinal()].shareBytes)
            .append(", waited ")
            .append(TimeUnit.NANOSECONDS.toMillis(waitedNanos))
            .append(" ms; holders:");
    for (Holder other : holders) {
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
   * return to zero, so bytes of results that outlive their query are still named.
   *
   * <p>Threading: reservations and releases may come from any thread; {@link #cancelWaits()} may be
   * called from any thread.
   */
  public static final class Holder {

    private final MemoryManager manager;
    private final String name;
    private final MemoryPool pool;
    private final AtomicLong bytes = new AtomicLong();
    private volatile boolean cancelled;
    private volatile boolean closed;

    private Holder(MemoryManager manager, String name, MemoryPool pool) {
      this.manager = manager;
      this.name = name;
      this.pool = pool;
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
