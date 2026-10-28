package io.github.semyonsinchenko.ladybug4j.common.memory;

import java.util.List;

/**
 * An immutable snapshot of a {@link MemoryManager} budget. Counters are read one by one without
 * blocking reservations or releases, so the pool sum and the total agree only at quiescent points.
 *
 * @param budgetBytes the database budget
 * @param queryLimitBytes the effective per-query limit: the smaller of the configured limit and the
 *     budget
 * @param pools one entry per {@link MemoryPool}, in declaration order
 * @param holders the holders that are open or still hold bytes
 */
public record MemoryStatus(
    long budgetBytes, long queryLimitBytes, List<PoolStatus> pools, List<HolderStatus> holders) {

  public MemoryStatus {
    pools = List.copyOf(pools);
    holders = List.copyOf(holders);
  }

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
}
