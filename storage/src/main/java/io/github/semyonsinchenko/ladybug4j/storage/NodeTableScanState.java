package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import java.util.ArrayList;
import java.util.List;

/**
 * The scan state of one node table: the node-group cursor, the per-chunked-group scan state, and
 * the morsel loop, mirroring the committed part of the native {@code TableScanState}/{@code
 * NodeTableScanState} for a single worker.
 *
 * <p>{@link #next} fills caller-provided {@link DataChunk}s of at most {@value
 * SystemConfig#DEFAULT_VECTOR_CAPACITY} rows with dense, ascending output and returns whether a
 * morsel was emitted. The chunk capacity bounds the morsel; a chunk of the default vector capacity
 * receives exactly one morsel. Empty tables end the scan immediately.
 *
 * <p>Lifetime: one scan, single worker ({@code WORKER_LOCAL}); the state borrows the table and owns
 * its page-access frames (one whole-file lease plus governed frame memory) and decode scratch,
 * which {@link #close()} releases.
 */
public final class NodeTableScanState implements AutoCloseable {

  /**
   * The documented per-batch heap allowance of a steady-state storage scan state beyond the
   * borrowed chunk's shell ({@code DataChunkPool.borrowShellBudgetBytes}): the write views a node
   * or CSR batch opens per projected vector (two for UTF-8 output, one more for relationship-ID
   * validation) and the bound-batch view of a CSR re-initialization. Column objects are reopened
   * per chunked or CSR group, not per batch. Allocation-budget tests assert against this constant;
   * it is not a runtime limit.
   */
  static final long SCAN_STATE_BUDGET_BYTES = 512;

  private final NodeTable table;
  private final NodeGroupScanState groupState;
  private final ScanMetrics metrics = new ScanMetrics();
  private int nodeGroupCursor;
  private boolean closed;

  NodeTableScanState(
      NodeTable table,
      NodeGroupScanState groupState,
      PageFile file,
      MemoryGovernor governor,
      MemoryScope scope,
      int frameCount) {
    this.table = table;
    this.groupState = groupState;
    // Validate every projected stored column's pairing at scan open, before any page read.
    for (int slot = 0; slot < groupState.columnIds.length; slot++) {
      int columnId = groupState.columnIds[slot];
      if (columnId != NodeTable.INTERNAL_ID_COLUMN_ID) {
        Column.layoutOf(
            table.columnType(columnId), table.tableName(), columnId, table.columnName(columnId));
      }
    }
    int budget =
        frameCount > 0
            ? frameCount
            : Math.max(PageFrames.DEFAULT_FRAME_COUNT, 4 * groupState.streamCount());
    PageFrames frames = new PageFrames(file, budget, governor, scope, groupState.metrics);
    try {
      groupState.scratch = new DecodeScratch(governor, scope);
    } catch (RuntimeException | Error failure) {
      frames.close();
      throw failure;
    }
    groupState.frames = frames;
  }

  /** The execution vector layout per output slot, for building output chunks. */
  public List<VectorLayout> vectorLayouts() {
    List<VectorLayout> layouts = new ArrayList<>(groupState.columnIds.length);
    for (int slot = 0; slot < groupState.columnIds.length; slot++) {
      int columnId = groupState.columnIds[slot];
      if (columnId == NodeTable.INTERNAL_ID_COLUMN_ID) {
        layouts.add(VectorLayout.internalId());
      } else {
        layouts.add(
            Column.layoutOf(
                table.columnType(columnId),
                table.tableName(),
                columnId,
                table.columnName(columnId)));
      }
    }
    return layouts;
  }

  /** The scanned table. */
  public NodeTable table() {
    return table;
  }

  /**
   * The accounting of this scan; identical scans of one fixture report identical snapshots.
   * Counters accumulate across morsels until {@link #resetMetrics()}.
   */
  public ScanMetrics metrics() {
    return metrics;
  }

  /** Zeroes the scan counters so the same state can be re-accounted. */
  public void resetMetrics() {
    metrics.reset();
  }

  /**
   * Fills {@code output} with the next morsel and returns whether one was emitted. The chunk must
   * be open with capacity at least the default vector capacity and no vectors inserted; the scan
   * fixes its vector shape to the projection.
   */
  public boolean next(DataChunk output) {
    if (closed) {
      throw new IllegalStateException(table.tableName() + ": node scan state is closed");
    }
    if (output.capacity() < SystemConfig.DEFAULT_VECTOR_CAPACITY) {
      throw new IllegalArgumentException(
          "morsel capacity "
              + output.capacity()
              + " below the vector capacity "
              + SystemConfig.DEFAULT_VECTOR_CAPACITY);
    }
    output.reset(0);
    List<NodeGroup> groups = table.nodeGroups().groups();
    while (nodeGroupCursor < groups.size()) {
      groupState.metrics.reset();
      NodeGroup group = groups.get(nodeGroupCursor);
      int emitted = group.scan(groupState, output);
      if (emitted < 0) {
        nodeGroupCursor++;
        groupState.nextRowToScan = 0;
        groupState.chunkedGroupIdx = -1;
        metrics.accumulate(groupState.metrics);
        continue;
      }
      metrics.accumulate(groupState.metrics);
      finish(output, emitted);
      return true;
    }
    return false;
  }

  /**
   * Idempotently closes the scan state, releasing its page-access frames and decode scratch; later
   * {@link #next} calls fail.
   */
  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    try {
      groupState.scratch.close();
    } finally {
      groupState.frames.close();
    }
  }

  /**
   * Rewinds the scan to its first morsel while keeping its frames, scratch, and opened columns, so
   * repeated passes over the same projection allocate nothing.
   */
  void restart() {
    nodeGroupCursor = 0;
    groupState.nextRowToScan = 0;
    groupState.chunkedGroupIdx = -1;
  }

  /** The page-access frames of this scan, for accounting and tests. */
  PageFrames frames() {
    return groupState.frames;
  }

  /** Declares the dense output window and validates the chunk for publication. */
  private void finish(DataChunk output, int rows) {
    output.selectAll(rows);
    for (int slot = 0; slot < output.vectorSlots(); slot++) {
      output.vector(slot).setBaseAndCount(0, rows);
    }
    output.validateForPublication();
    metrics.recordMorselEmitted();
  }
}
