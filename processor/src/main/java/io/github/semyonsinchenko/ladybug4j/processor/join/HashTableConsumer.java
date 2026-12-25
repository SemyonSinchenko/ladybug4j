package io.github.semyonsinchenko.ladybug4j.processor.join;

import io.github.semyonsinchenko.ladybug4j.common.spill.SpillableConsumer;
import io.github.semyonsinchenko.ladybug4j.processor.accumulate.OperatorSpill;

/**
 * One sink worker's hash-table state as a spillable consumer: an aggregate's partitions of the main
 * table and of every {@code DISTINCT} aggregate's table, or a join build's partitions of its table.
 * Sealing turns each partition's chunks since the last seal into a {@link HashTableRun}; after
 * {@link #finishSink} the consumer has no open state and its runs are the published state its
 * reader loads.
 *
 * <p>Threading: the owning worker calls {@link #checkGrant()} once per batch and {@link
 * #finishSink} at its combine. {@link #openBytes()} computes the open bytes on the owning thread
 * and caches them for other threads, which only read the cache.
 */
public final class HashTableConsumer extends SpillableConsumer {

  // Per table index (0 the main table, 1 + a the DISTINCT table of aggregate a): the worker's
  // partitions while the sink runs, null for a table the aggregate does not have or after the
  // sink finished, and the home of the table's runs.
  private final HashTable.WorkerPartitions[] partitions;
  private final HashTableRun.Home[] homes;
  private final int batchCapacity;
  private volatile Thread owner;
  private volatile long cachedOpenBytes;
  private volatile long cachedGrowthBytes;
  private boolean finishing;

  /** {@code kind} names the operator in diagnostics, such as {@code aggregate}. */
  public HashTableConsumer(
      String kind,
      OperatorSpill spill,
      int workerIndex,
      HashTable.WorkerPartitions[] partitions,
      int batchCapacity) {
    super(kind + " #" + spill.operatorId() + " worker " + workerIndex);
    this.partitions = partitions.clone();
    this.homes = new HashTableRun.Home[partitions.length];
    this.batchCapacity = batchCapacity;
    this.owner = Thread.currentThread();
    for (int t = 0; t < partitions.length; t++) {
      homes[t] = new HashTableRun.Home(spill, spill.label(workerIndex, t));
      homes[t].owner = owner;
    }
    openBytes();
    batchGrowthBytes();
  }

  @Override
  public long bytes() {
    long total = openBytes();
    for (HashTableRun.Home home : homes) {
      total += home.residentBytes.get();
    }
    return total;
  }

  @Override
  public long openBytes() {
    if (Thread.currentThread() != owner) {
      return cachedOpenBytes;
    }
    long total = 0;
    for (HashTable.WorkerPartitions open : partitions) {
      if (open != null) {
        total += open.openBytes();
      }
    }
    cachedOpenBytes = total;
    return total;
  }

  @Override
  protected void atBatchBoundary() {
    for (HashTable.WorkerPartitions open : partitions) {
      if (open != null) {
        open.settleTerms(batchCapacity);
      }
    }
  }

  /**
   * A batch's growth bound counts, per partition, the next chunk once the last one has fewer free
   * rows than a whole batch, so it also bounds any run of batches adding one batch's rows in total.
   */
  @Override
  protected int rowsPerCheck() {
    return batchCapacity;
  }

  @Override
  public long batchGrowthBytes() {
    if (Thread.currentThread() != owner) {
      return cachedGrowthBytes;
    }
    long total = 0;
    for (HashTable.WorkerPartitions open : partitions) {
      if (open != null) {
        total += open.growthBytes(batchCapacity);
      }
    }
    cachedGrowthBytes = total;
    return total;
  }

  @Override
  protected void seal() {
    // Half the margin below the seal threshold (half the fair share, less one batch's growth) stays
    // open, split over the tables by their open bytes, so a seal makes few large runs and the open
    // chunks keep filling.
    long keep = finishing ? 0 : Math.max(0, (entitlement() / 2 - batchGrowthBytes()) / 2);
    long open = openBytes();
    for (int t = 0; t < partitions.length; t++) {
      if (partitions[t] != null) {
        long tableOpen = partitions[t].openBytes();
        long tableKeep = open == 0 ? 0 : (long) ((double) keep * tableOpen / open);
        for (HashTableRun run : partitions[t].seal(homes[t], tableKeep)) {
          addRun(run);
        }
      }
    }
    cachedOpenBytes = openBytes();
  }

  /**
   * Seals the rest of the worker's state at its combine and leaves the consumer without an owner:
   * its runs are now spilled only by threads whose reservations are denied, and read by the result
   * source.
   */
  public void finishSink() {
    finishing = true;
    seal();
    for (int t = 0; t < partitions.length; t++) {
      partitions[t] = null;
      homes[t].owner = null;
    }
    owner = null;
    cachedOpenBytes = 0;
    cachedGrowthBytes = 0;
    ownedBy(null);
  }
}
