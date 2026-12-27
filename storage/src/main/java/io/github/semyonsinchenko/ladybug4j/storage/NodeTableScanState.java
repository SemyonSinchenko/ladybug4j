package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanMetrics;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeTableScan;
import java.util.List;

/**
 * The scan state of one node table: the node-group cursor, the per-chunked-group scan state, and
 * the morsel loop, mirroring the committed part of the native {@code TableScanState}/{@code
 * NodeTableScanState} for a single worker.
 *
 * <p>{@link #next} fills caller-provided {@link DataChunk}s with dense, ascending output and
 * returns whether a morsel was emitted. The chunk capacity, the execution's vector capacity, bounds
 * the morsel as native {@code DEFAULT_VECTOR_CAPACITY} does: a morsel never crosses a chunked
 * group, starts where the previous one of its range ended, and holds at most that many rows. Range
 * alignment is the format's chunked-node-group capacity and independent of it. Empty tables end the
 * scan immediately.
 *
 * <p>Lifetime: one scan, single worker ({@code WORKER_LOCAL}); the state borrows the table and its
 * database's {@link BufferManager}, and owns its page pins (returned after every batch) and decode
 * scratch, which {@link #close()} releases.
 */
public final class NodeTableScanState implements NodeTableScan {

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
  // The opened range: groups [nodeGroupCursor, endGroupExclusive), and in the last of them only
  // the group-local rows below lastGroupEndRow. The whole table is the initial range.
  private int endGroupExclusive;
  private long lastGroupEndRow;
  private boolean closed;

  NodeTableScanState(
      NodeTable table,
      NodeGroupScanState groupState,
      BufferManager cache,
      MemoryGovernor governor,
      MemoryScope scope,
      int pinCapacity) {
    this.table = table;
    this.groupState = groupState;
    // Validate every projected stored column's pairing at scan open, before any page read.
    for (int slot = 0; slot < groupState.columnIds.length; slot++) {
      int columnId = groupState.columnIds[slot];
      if (!NodeGroupScanState.synthesized(columnId)) {
        Column.layoutOf(
            table.columnType(columnId), table.tableName(), columnId, table.columnName(columnId));
      }
    }
    int capacity =
        pinCapacity > 0
            ? pinCapacity
            : Math.max(PagePins.DEFAULT_CAPACITY, 4 * groupState.streamCount());
    PagePins frames = new PagePins(cache, capacity, groupState.metrics);
    try {
      groupState.scratch = new DecodeScratch(governor, scope);
    } catch (RuntimeException | Error failure) {
      frames.close();
      throw failure;
    }
    groupState.frames = frames;
    openWholeTable();
  }

  /** The execution vector layout per output slot, for building output chunks. */
  public List<VectorLayout> vectorLayouts() {
    return table.scanVectorLayouts(groupState.columnIds);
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

  /**
   * The accounting of the morsel in flight or last attempted: {@link #next} resets it per node
   * group scan and folds it into {@link #metrics()} only when the group scan returns, so after a
   * failure it holds what the failing morsel did. For tests.
   */
  ScanMetrics morselMetrics() {
    return groupState.metrics;
  }

  /** Zeroes the scan counters so the same state can be re-accounted. */
  public void resetMetrics() {
    metrics.reset();
  }

  /**
   * Positions the scan at the table-local node offset range {@code [startOffset, endOffset)}, which
   * must lie inside one node group: the start is aligned to the chunked-node-group capacity
   * ({@value NativeFormat#CHUNKED_NODE_GROUP_CAPACITY} rows) and the end is either aligned or the
   * end of its node group. {@link #next} then emits only that range, with the same batch windows as
   * the sequential scan. Frames, scratch, and opened columns are kept, so reopening allocates
   * nothing. Each window keeps rank slice {@code slice} of {@code sliceCount} of its visible,
   * semi-masked rows (see {@link NodeTableScan#openRange(long, long, int, int)}). Bounds are
   * checked here, before any page access.
   *
   * @throws IllegalStateException if the scan state is closed
   * @throws IllegalArgumentException for an empty, out-of-table, misaligned, or group-crossing
   *     range, or a slice outside {@code [0, sliceCount)}
   */
  @Override
  public void openRange(long startOffset, long endOffset, int slice, int sliceCount) {
    if (closed) {
      throw new IllegalStateException(table.tableName() + ": node scan state is closed");
    }
    NodeTableScan.checkSlice(table.tableName(), slice, sliceCount);
    long rows = table.cardinality();
    if (startOffset < 0 || endOffset <= startOffset || endOffset > rows) {
      throw new IllegalArgumentException(
          table.tableName()
              + ": node range ["
              + startOffset
              + ", "
              + endOffset
              + ") outside the table's "
              + rows
              + " rows or empty");
    }
    int alignment = NativeFormat.CHUNKED_NODE_GROUP_CAPACITY;
    if (startOffset % alignment != 0) {
      throw new IllegalArgumentException(
          table.tableName()
              + ": node range start "
              + startOffset
              + " is not aligned to "
              + alignment);
    }
    long group = startOffset / NativeFormat.NODE_GROUP_SIZE;
    long groupStart = group * NativeFormat.NODE_GROUP_SIZE;
    long groupEnd = groupStart + table.numRowsInNodeGroup((int) group);
    if (endOffset > groupEnd) {
      throw new IllegalArgumentException(
          table.tableName()
              + ": node range ["
              + startOffset
              + ", "
              + endOffset
              + ") crosses the end of node group "
              + group
              + " at "
              + groupEnd);
    }
    if (endOffset != groupEnd && endOffset % alignment != 0) {
      throw new IllegalArgumentException(
          table.tableName()
              + ": node range end "
              + endOffset
              + " is neither aligned to "
              + alignment
              + " nor the end of node group "
              + group);
    }
    nodeGroupCursor = (int) group;
    endGroupExclusive = (int) group + 1;
    lastGroupEndRow = endOffset - groupStart;
    groupState.nextRowToScan = startOffset - groupStart;
    groupState.chunkedGroupIdx = -1;
    groupState.slice = slice;
    groupState.sliceCount = sliceCount;
  }

  /** Positions the scan at the whole table: the sequential scan. */
  private void openWholeTable() {
    nodeGroupCursor = 0;
    endGroupExclusive = table.nodeGroups().numGroups();
    lastGroupEndRow = Long.MAX_VALUE;
    groupState.nextRowToScan = 0;
    groupState.chunkedGroupIdx = -1;
    groupState.slice = 0;
    groupState.sliceCount = 1;
  }

  /**
   * Fills {@code output} with the next batch of the opened range (the whole table unless {@link
   * #openRange} narrowed it) and returns whether one was emitted. The chunk must be open, carry
   * exactly the vectors of {@link #vectorLayouts()} in slot order, and its capacity bounds the
   * batch.
   */
  public boolean next(DataChunk output) {
    if (closed) {
      throw new IllegalStateException(table.tableName() + ": node scan state is closed");
    }
    groupState.batchCapacity = output.capacity();
    output.reset(0);
    List<NodeGroup> groups = table.nodeGroups().groups();
    try {
      while (nodeGroupCursor < endGroupExclusive) {
        groupState.metrics.reset();
        groupState.scanEndRow =
            nodeGroupCursor == endGroupExclusive - 1 ? lastGroupEndRow : Long.MAX_VALUE;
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
    } finally {
      groupState.frames.endWindow();
    }
  }

  @Override
  public boolean lookup(long offset, DataChunk output) {
    if (closed) {
      throw new IllegalStateException(table.tableName() + ": node scan state is closed");
    }
    if (offset < 0 || offset >= table.cardinality()) {
      throw new IllegalArgumentException(
          table.tableName()
              + ": node offset "
              + offset
              + " outside the table's "
              + table.cardinality()
              + " rows");
    }
    groupState.batchCapacity = output.capacity();
    output.reset(0);
    int group = (int) (offset / NativeFormat.NODE_GROUP_SIZE);
    try {
      groupState.metrics.reset();
      int rows =
          table
              .nodeGroups()
              .groups()
              .get(group)
              .lookup(groupState, offset - (long) group * NativeFormat.NODE_GROUP_SIZE, output);
      metrics.accumulate(groupState.metrics);
      if (rows == 0) {
        return false;
      }
      output.selectAll(rows);
      for (int slot = 0; slot < output.vectorSlots(); slot++) {
        output.vector(slot).setBaseAndCount(0, rows);
      }
      output.validateForPublication();
      return true;
    } finally {
      groupState.frames.endWindow();
    }
  }

  /**
   * Idempotently closes the scan state, releasing its page pins and decode scratch; later {@link
   * #next} calls fail.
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
    openWholeTable();
  }

  /** The page pins of this scan, for accounting and tests. */
  PagePins frames() {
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
