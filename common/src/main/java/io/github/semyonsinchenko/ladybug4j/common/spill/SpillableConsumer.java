package io.github.semyonsinchenko.ladybug4j.common.spill;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Spillable operator state of one query under a fair grant: a worker's sink state, or the published
 * state of a finished pipeline that a later pipeline reads.
 *
 * <p>The state is an open run, which only the owning worker appends to, and sealed runs ({@link
 * SpillableRun}) registered here. The owner calls {@link #checkGrant()} at each batch boundary,
 * before the batch grows its state:
 *
 * <ul>
 *   <li>its open run plus one batch's growth must stay within half its entitlement, so everything
 *       it holds beyond that is sealed and any thread can spill it, including a reservation its own
 *       thread makes in the middle of a batch; a seal waits until the open run holds a quarter of
 *       one batch's growth (capped by the planner's minimum run size and the grant), so a growth
 *       bound near half the share never seals runs of a few rows, and a held seal is measured again
 *       at the next batch;
 *   <li>its bytes plus one batch's growth must stay within its grant: otherwise it seals, asks the
 *       planner for more, and when refused spills its own sealed runs on its own thread.
 * </ul>
 *
 * <p>The planner keeps one batch's growth of every consumer out of the shared room, so consumers
 * within their grants never exhaust the budget between two checks. A consumer never waits for
 * memory and never waits for another operator to spill. Any thread may spill a sealed run through
 * the query's plan when a reservation is denied.
 *
 * <p>An owner whose {@link #batchGrowthBytes()} bounds the growth of any run of batches adding at
 * most {@link #rowsPerCheck()} rows in total may call {@link #checkGrant(int)} instead: it measures
 * only when the rows since the last measurement would pass that count, the grant or the fair share
 * changed, or a seal was requested, so a run of small batches costs a constant number of field
 * reads per batch.
 *
 * <p>Threading: {@link #checkGrant()} and {@link #seal()} run on the owning thread; the grant and
 * the seal request are written by the planner and read once per batch; sealed runs and counters are
 * safe for any thread.
 */
public abstract class SpillableConsumer {

  private final String name;
  private final ConcurrentLinkedQueue<SpillableRun> runs = new ConcurrentLinkedQueue<>();
  private final AtomicLong spilledBytes = new AtomicLong();
  private final AtomicLong spilledRuns = new AtomicLong();
  private final AtomicLong stolenRuns = new AtomicLong();
  private volatile long grant = Long.MAX_VALUE;
  private volatile long entitlement = Long.MAX_VALUE;
  private volatile boolean sealRequested;
  private volatile QueryMemoryPlan plan;
  private volatile Thread owner;
  // Owner-only state of checkGrant(int): rows the last measurement still covers, and the grant and
  // fair share it measured against.
  private long rowsBeforeCheck;
  private long checkedGrant = -1;
  private long checkedEntitlement = -1;

  protected SpillableConsumer(String name) {
    this.name = name;
  }

  /** The consumer's name for diagnostics, such as {@code aggregate #4 worker 2}. */
  public final String name() {
    return name;
  }

  /** The memory bytes the consumer holds: its open run and its sealed runs still in memory. */
  public abstract long bytes();

  /** The memory bytes of the open run; racy for other threads, a hint for them. */
  public abstract long openBytes();

  /**
   * An upper bound of the bytes one batch may add to the consumer's state, such as one chunk; the
   * planner keeps it free for the consumer.
   */
  public abstract long batchGrowthBytes();

  /**
   * Seals the open run on the owning thread and registers it with {@link #addRun}; a consumer
   * without an open run does nothing.
   */
  protected abstract void seal();

  /** The most bytes the consumer may hold before it seals and spills; measured, never estimated. */
  public final long grant() {
    return grant;
  }

  /** The consumer's fair share, below which no other consumer's reservation spills its runs. */
  public final long entitlement() {
    return entitlement;
  }

  /** Whether the planner asked the owner to seal its open run at its next batch boundary. */
  public final boolean sealRequested() {
    return sealRequested;
  }

  /** Registers a sealed run, which any thread may now spill. */
  public final void addRun(SpillableRun run) {
    runs.add(run);
  }

  /** The sealed runs in registration order, spilled ones included; a snapshot. */
  public final List<SpillableRun> runs() {
    return List.copyOf(runs);
  }

  /** Removes a run the consumer dropped or merged away. */
  public final void removeRun(SpillableRun run) {
    runs.remove(run);
  }

  /** Bytes of this consumer's runs written to spill files. */
  public final long spilledBytes() {
    return spilledBytes.get();
  }

  /** Runs of this consumer written to spill files. */
  public final long spilledRuns() {
    return spilledRuns.get();
  }

  /** Runs of this consumer spilled by a thread other than its owner. */
  public final long stolenRuns() {
    return stolenRuns.get();
  }

  /**
   * Called on the owning thread when a grant check measures, at a batch boundary where the state's
   * appends of the batches before it have finished; a consumer that caches its byte measures may
   * settle them here. Does nothing by default.
   */
  protected void atBatchBoundary() {}

  /**
   * The rows of any run of batches whose growth {@link #batchGrowthBytes()} bounds, such as the
   * rows of one batch whose entries each fill at most one row; 0, the default, when the bound holds
   * only for one batch.
   */
  protected int rowsPerCheck() {
    return 0;
  }

  /**
   * The owner's batch-boundary check, before the batch grows the state: measures the consumer's
   * bytes against its entitlement and grant, and seals, borrows or spills as needed.
   *
   * @throws SpillException if a spill fails
   */
  public final void checkGrant() {
    measure();
  }

  /**
   * The owner's check before a batch that adds {@code rows} rows: as {@link #checkGrant()}, but
   * without measuring while the rows since the last measurement that found the consumer within its
   * entitlement and grant stay within {@link #rowsPerCheck()}, the grant and fair share are
   * unchanged, and no seal was requested.
   *
   * @throws SpillException if a spill fails
   */
  public final void checkGrant(int rows) {
    long limit = grant;
    long share = entitlement;
    if (rows <= rowsBeforeCheck
        && limit == checkedGrant
        && share == checkedEntitlement
        && !sealRequested) {
      rowsBeforeCheck -= rows;
      return;
    }
    boolean within = measure();
    checkedGrant = grant;
    checkedEntitlement = entitlement;
    rowsBeforeCheck = within ? Math.max(0, rowsPerCheck() - rows) : 0;
  }

  /**
   * The measuring check; returns whether the consumer was within entitlement and grant, and false
   * while a seal is held back, so the next batch measures again. A seal, by the share rule or the
   * planner's request, waits until the open run holds {@link #sealFloor}.
   */
  private boolean measure() {
    atBatchBoundary();
    long growth = batchGrowthBytes();
    long limit = grant;
    long open = openBytes();
    boolean wantsSeal = sealRequested || open + growth > entitlement / 2;
    QueryMemoryPlan current = plan;
    boolean seal = wantsSeal && (current == null || open >= sealFloor(current, limit, growth));
    if (!seal && bytes() + growth <= limit) {
      // A seal the floor holds back is measured again at the next batch, not after rowsPerCheck.
      return !wantsSeal;
    }
    if (seal) {
      sealRequested = false;
      seal();
    }
    long need = bytes() + growth - limit;
    if (need > 0 && (current == null || !current.borrow(this, need))) {
      spillDownTo(Math.max(0, grant - growth));
    }
    return false;
  }

  /**
   * The smallest open run a seal takes: the planner's minimum run size, the grant, or a quarter of
   * the growth bound that asks for the seal, whichever is least. A consumer whose growth bound
   * comes from doubling its open run (about twice the run) seals as soon as the share rule asks;
   * one whose bound is fixed per partition and stays near half the share after a reset would
   * otherwise seal a run of a few rows at every batch, so it waits until the run is worth a reset.
   * The planner keeps the minimum run size free for every consumer when its pipeline starts.
   */
  private static long sealFloor(QueryMemoryPlan plan, long grant, long growth) {
    return Math.min(Math.min(plan.minRunBytes(), grant), growth / 4);
  }

  /**
   * Spills this consumer's sealed, unpinned runs, largest first, until it holds at most {@code
   * target} bytes or nothing claimable is left.
   *
   * @return the memory bytes released
   */
  public final long spillDownTo(long target) {
    long freed = 0;
    for (SpillableRun run : claimableLargestFirst()) {
      if (bytes() <= target) {
        break;
      }
      freed += spill(run);
    }
    return freed;
  }

  /** Sealed runs that are in memory and unpinned now, largest first; a snapshot. */
  final List<SpillableRun> claimableLargestFirst() {
    List<SpillableRun> claimable = new ArrayList<>();
    for (SpillableRun run : runs) {
      if (run.claimable()) {
        claimable.add(run);
      }
    }
    claimable.sort(Comparator.comparingLong(SpillableRun::bytes).reversed());
    return claimable;
  }

  /**
   * Spills {@code run} of this consumer on the calling thread and counts it; 0 when the run was
   * pinned, already claimed, or dropped.
   */
  public final long spill(SpillableRun run) {
    QueryMemoryPlan current = plan;
    long freed;
    if (current != null) {
      current.spillStarted();
    }
    try {
      freed = run.trySpill();
    } finally {
      if (current != null) {
        current.spillEnded();
      }
    }
    if (freed > 0) {
      spilledBytes.addAndGet(freed);
      spilledRuns.incrementAndGet();
      if (Thread.currentThread() != owner) {
        stolenRuns.incrementAndGet();
      }
    }
    return freed;
  }

  void attach(QueryMemoryPlan plan, Thread owner) {
    this.plan = plan;
    this.owner = owner;
  }

  /**
   * Whether a worker still owns the consumer's open state; a finished or archive consumer holds
   * only sealed runs, which any denied reservation of its query may spill.
   */
  public final boolean owned() {
    return owner != null;
  }

  /** The thread that calls {@link #checkGrant()}; set when a published state changes hands. */
  public final void ownedBy(Thread thread) {
    this.owner = thread;
  }

  void assign(long entitlement, long grant) {
    this.entitlement = entitlement;
    this.grant = grant;
  }

  void raiseGrant(long grant) {
    this.grant = grant;
  }

  void requestSeal() {
    sealRequested = true;
  }
}
