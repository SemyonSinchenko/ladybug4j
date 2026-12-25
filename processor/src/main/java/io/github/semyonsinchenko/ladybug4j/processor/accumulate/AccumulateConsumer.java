package io.github.semyonsinchenko.ladybug4j.processor.accumulate;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillableConsumer;
import io.github.semyonsinchenko.ladybug4j.processor.Cleanup;
import java.util.ArrayList;
import java.util.List;

/**
 * One accumulate worker's table as a spillable consumer: the open table the worker appends to, in a
 * spill-unit scope of its own, and the runs it sealed ({@link AccumulateRun}). Sealing turns the
 * open table into a run and starts a new one, so a run holds whole tuples with their lists. {@link
 * #finishSink} seals the rest at the worker's combine and returns the worker's runs in append
 * order, which is the order its reader scans them in.
 *
 * <p>Threading: the owning worker calls {@link #table()}, {@link #checkGrant()} and {@link
 * #finishSink}. {@link #openBytes()} and {@link #batchGrowthBytes()} measure on the owning thread
 * and cache for other threads, which only read the cache.
 */
public final class AccumulateConsumer extends SpillableConsumer implements AutoCloseable {

  private final AccumulateRun.Home home;
  private final MemoryGovernor governor;
  private final MemoryScope parent;
  private final String scopeName;
  private final long initialRows;
  // The rows a grant check covers (rowsPerCheck): initialRows when every buffer grows by its rows
  // alone, else 0, so a table with string or nested columns measures at every block.
  private final int rowsPerCheck;
  private final List<AccumulateRun> sealed = new ArrayList<>();
  private volatile Thread owner;
  private volatile long cachedOpenBytes;
  private volatile long cachedGrowthBytes;
  private FactorizedTable open;
  private MemoryScope openScope;

  /**
   * A consumer named for operator {@code operatorId} and worker {@code workerIndex}, whose tables
   * lease from {@code governor} in children of {@code parent}, each first allocation holding {@code
   * initialRows} rows.
   */
  public AccumulateConsumer(
      AccumulateRun.Home home,
      int operatorId,
      int workerIndex,
      MemoryGovernor governor,
      MemoryScope parent,
      long initialRows) {
    super("accumulate #" + operatorId + " worker " + workerIndex);
    this.home = home;
    this.governor = governor;
    this.parent = parent;
    this.scopeName = "collector-" + operatorId + "-worker-" + workerIndex + "-run-";
    this.initialRows = initialRows;
    this.rowsPerCheck =
        FactorizedTable.growsByRows(home.shape, home.payloadLayouts) ? (int) initialRows : 0;
    this.owner = Thread.currentThread();
    home.owner = owner;
    startTable();
  }

  /** The open table the owner appends to; replaced by a seal. */
  public FactorizedTable table() {
    return open;
  }

  private void startTable() {
    MemoryScope scope = parent.createChild(scopeName + sealed.size(), ScopeRole.SINK);
    // A run spills or closes with its scope as a whole: one spill unit.
    scope.markSpillUnit();
    try {
      open =
          FactorizedTable.create(
              home.shape, home.payloadLayouts, governor, scope, initialRows, true);
    } catch (RuntimeException | Error failure) {
      RuntimeException cleanup = Cleanup.close(scope, null);
      if (cleanup != null) {
        failure.addSuppressed(cleanup);
      }
      throw failure;
    }
    openScope = scope;
  }

  @Override
  public long bytes() {
    return openBytes() + home.residentBytes.get();
  }

  @Override
  public long openBytes() {
    if (Thread.currentThread() != owner) {
      return cachedOpenBytes;
    }
    long bytes = open == null ? 0 : open.allocatedBytes();
    cachedOpenBytes = bytes;
    return bytes;
  }

  /**
   * The rows of one block when every buffer grows by its rows alone: a table's buffers hold at
   * least that many rows from their first allocation, so any run of blocks adding that many rows to
   * each buffer in total doubles each buffer at most once. A string or nested column grows by its
   * bytes, which the rows do not bound, so such a table measures at every block (0).
   */
  @Override
  public int rowsPerCheck() {
    return rowsPerCheck;
  }

  /**
   * A block's growth: every buffer may double, and a buffer's new allocation comes before its old
   * one goes; a table that allocated nothing yet grows by its first allocations.
   */
  @Override
  public long batchGrowthBytes() {
    if (Thread.currentThread() != owner) {
      return cachedGrowthBytes;
    }
    long allocated = open == null ? 0 : open.allocatedBytes();
    long growth = Math.max(2 * allocated, initialRows * 64);
    cachedGrowthBytes = growth;
    return growth;
  }

  @Override
  protected void seal() {
    if (open == null || open.tuples().rows() == 0) {
      return;
    }
    open.flushCopies();
    AccumulateRun run = new AccumulateRun(home, sealed.size(), open, openScope);
    open = null;
    openScope = null;
    sealed.add(run);
    addRun(run);
    cachedOpenBytes = 0;
    startTable();
  }

  /**
   * Seals the rest of the worker's table at its combine, closes the empty open table, and leaves
   * the consumer without an owner; returns the worker's runs in append order.
   */
  public List<AccumulateRun> finishSink() {
    seal();
    RuntimeException failure = closeOpen(null);
    owner = null;
    home.owner = null;
    cachedOpenBytes = 0;
    cachedGrowthBytes = 0;
    ownedBy(null);
    if (failure != null) {
      throw failure;
    }
    return List.copyOf(sealed);
  }

  private RuntimeException closeOpen(RuntimeException failure) {
    if (open != null) {
      failure = Cleanup.close(open, failure);
      open = null;
    }
    if (openScope != null) {
      failure = Cleanup.close(openScope, failure);
      openScope = null;
    }
    return failure;
  }

  /**
   * Closes the open table of a worker that did not finish; its sealed runs are dropped with the
   * operator's spill state.
   */
  @Override
  public void close() {
    RuntimeException failure = closeOpen(null);
    if (failure != null) {
      throw failure;
    }
  }
}
