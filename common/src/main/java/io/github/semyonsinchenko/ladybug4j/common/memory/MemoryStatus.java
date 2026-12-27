package io.github.semyonsinchenko.ladybug4j.common.memory;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.lang.management.MemoryUsage;
import java.util.Comparator;
import java.util.List;

/**
 * An immutable snapshot of a {@link MemoryManager} budget. Counters are read one by one without
 * blocking reservations or releases, so the pool sum and the total agree only at quiescent points.
 *
 * @param budgetBytes the database budget
 * @param queryLimitBytes the effective per-query limit: the smaller of the configured limit and the
 *     budget
 * @param exportInteropCopyBytes the interop bytes copied by the Arrow exports handed out so far,
 *     such as packed Boolean bitmaps
 * @param exportCopiedBytes the bytes copied by those exports over every copy reason
 * @param pools one entry per {@link MemoryPool}, in declaration order
 * @param holders the holders that are open or still hold bytes
 * @param arenas the shared FFM arenas opened and closed since the budget was created, by holder
 *     kind, reason, and owner purpose; only non-zero entries
 * @param jvm the JVM's own memory regions; never part of the budget, the pools, or {@link
 *     #totalBytes()}
 * @param spill the database's spill directory, quota and spill bytes on disk
 * @param queries each running query's execution bytes by memory class
 * @param shared the process-level budget the database budget also draws from; {@link
 *     SharedBudgetStatus#NONE} without one
 */
public record MemoryStatus(
    long budgetBytes,
    long queryLimitBytes,
    long exportInteropCopyBytes,
    long exportCopiedBytes,
    List<PoolStatus> pools,
    List<HolderStatus> holders,
    List<ArenaCount> arenas,
    JvmMemory jvm,
    SpillStatus spill,
    List<QueryMemory> queries,
    SharedBudgetStatus shared) {

  public MemoryStatus {
    pools = List.copyOf(pools);
    holders = List.copyOf(holders);
    arenas = List.copyOf(arenas);
    queries = List.copyOf(queries);
    if (jvm == null || spill == null || shared == null) {
      throw new IllegalArgumentException("jvm, spill and shared");
    }
  }

  /** This status with the database's spill figures and its running queries' memory classes. */
  public MemoryStatus withSpill(SpillStatus spill, List<QueryMemory> queries) {
    return new MemoryStatus(
        budgetBytes,
        queryLimitBytes,
        exportInteropCopyBytes,
        exportCopiedBytes,
        pools,
        holders,
        arenas,
        jvm,
        spill,
        queries,
        shared);
  }

  /**
   * The process-level budget a database budget draws from.
   *
   * @param budgetBytes the shared budget; 0 without one
   * @param totalBytes the bytes all its member databases reserve now
   * @param databases the number of open member databases
   */
  public record SharedBudgetStatus(long budgetBytes, long totalBytes, int databases) {

    /** No shared budget. */
    public static final SharedBudgetStatus NONE = new SharedBudgetStatus(0, 0, 0);
  }

  /**
   * The spill figures of a database.
   *
   * @param directory the configured spill directory, or {@code null} with spilling off
   * @param quotaBytes the spill quota; 0 for none
   * @param usedBytes the bytes of spill files that exist now
   * @param highWaterBytes the most spill bytes that existed at once
   */
  public record SpillStatus(
      String directory, long quotaBytes, long usedBytes, long highWaterBytes) {

    /** Spilling off. */
    public static final SpillStatus OFF = new SpillStatus(null, 0, 0, 0);
  }

  /**
   * One running query's execution bytes by memory class: spillable consumer state, pinned state a
   * later reader needs, and working memory, plus what its consumers spilled so far.
   */
  public record QueryMemory(
      String name, long spillableBytes, long pinnedBytes, long workingBytes, long spilledBytes) {}

  /** The status of {@code pool}. */
  public PoolStatus pool(MemoryPool pool) {
    for (PoolStatus status : pools) {
      if (status.pool() == pool) {
        return status;
      }
    }
    throw new IllegalArgumentException("no status for pool " + pool);
  }

  /** The sum of the pools' current bytes. */
  public long totalBytes() {
    long total = 0;
    for (PoolStatus status : pools) {
      total += status.currentBytes();
    }
    return total;
  }

  /**
   * The counters of one pool.
   *
   * @param shareBytes the pool's share of the budget; a cap only for evictable pools
   * @param evictionCount evictor calls that released bytes on behalf of another pool
   * @param denialCount reservations of this pool that failed with the managed memory error
   * @param waitCount reservations of this pool that entered the bounded wait
   * @param waitNanos total time those reservations waited
   */
  public record PoolStatus(
      MemoryPool pool,
      long shareBytes,
      long currentBytes,
      long highWaterBytes,
      long evictionCount,
      long evictedBytes,
      long denialCount,
      long waitCount,
      long waitNanos) {}

  /** One holder of budget bytes: its name, pool, and current bytes. */
  public record HolderStatus(String name, MemoryPool pool, long bytes) {}

  /** The sum of {@link ArenaCount#closed()} over {@link #arenas()}. */
  public long arenasClosed() {
    long closed = 0;
    for (ArenaCount count : arenas) {
      closed += count.closed();
    }
    return closed;
  }

  /**
   * The shared FFM arenas of one census key, counted since the budget was created. A shared-arena
   * close is a handshake with every JVM thread, so the closes say which lifetime pays them.
   *
   * @param pool the pool of the governor whose owner or region opened the arena
   * @param holderKind the governor's holder name without its trailing identifier, such as {@code
   *     query}, {@code result}, or {@code retained chunks}
   * @param reason why the arena was opened
   * @param purpose the owner's purpose; {@code null} for an execution region's arena
   */
  public record ArenaCount(
      MemoryPool pool,
      String holderKind,
      ArenaReason reason,
      MemoryPurpose purpose,
      long opened,
      long closed) {

    /** Pool, holder kind, reason, then purpose with the region's {@code null} first. */
    static final Comparator<ArenaCount> ORDER =
        Comparator.comparing(ArenaCount::pool)
            .thenComparing(ArenaCount::holderKind)
            .thenComparing(ArenaCount::reason)
            .thenComparing(ArenaCount::purpose, Comparator.nullsFirst(Comparator.naturalOrder()));
  }

  /**
   * The JVM's heap, metaspace, and code cache as reported by its management interface, in bytes. A
   * value the JVM does not report is {@code -1}, the {@link MemoryUsage} convention for unknown.
   */
  public record JvmMemory(
      long heapUsed,
      long heapCommitted,
      long heapMax,
      long metaspaceUsed,
      long metaspaceCommitted,
      long codeCacheUsed,
      long codeCacheCommitted) {

    /** Reads the running JVM. */
    static JvmMemory read() {
      return read(ManagementFactory.getMemoryMXBean(), ManagementFactory.getMemoryPoolMXBeans());
    }

    /**
     * Reads {@code memory} and the {@code NON_HEAP} pools of {@code pools}: metaspace is the pool
     * named {@code Metaspace}, and the code cache is the sum of the pools named {@code Code Cache}
     * or starting with {@code CodeHeap}.
     */
    static JvmMemory read(MemoryMXBean memory, List<MemoryPoolMXBean> pools) {
      MemoryUsage heap = memory.getHeapMemoryUsage();
      long metaspaceUsed = -1;
      long metaspaceCommitted = -1;
      long codeCacheUsed = -1;
      long codeCacheCommitted = -1;
      for (MemoryPoolMXBean pool : pools) {
        if (pool.getType() != MemoryType.NON_HEAP) {
          continue;
        }
        String name = pool.getName();
        MemoryUsage usage = pool.getUsage();
        if (usage == null) {
          continue;
        }
        if (name.equals("Metaspace")) {
          metaspaceUsed = usage.getUsed();
          metaspaceCommitted = usage.getCommitted();
        } else if (name.equals("Code Cache") || name.startsWith("CodeHeap")) {
          codeCacheUsed = Math.max(0, codeCacheUsed) + usage.getUsed();
          codeCacheCommitted = Math.max(0, codeCacheCommitted) + usage.getCommitted();
        }
      }
      return new JvmMemory(
          heap.getUsed(),
          heap.getCommitted(),
          heap.getMax(),
          metaspaceUsed,
          metaspaceCommitted,
          codeCacheUsed,
          codeCacheCommitted);
    }
  }
}
