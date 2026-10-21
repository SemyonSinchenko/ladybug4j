package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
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
 * <p>Lifetime: one scan, single worker ({@code WORKER_LOCAL}); the state borrows the table and its
 * file and closes nothing.
 */
public final class NodeTableScanState {

  private final NodeTable table;
  private final NodeGroupScanState groupState;
  private final ScanMetrics metrics = new ScanMetrics();
  private int nodeGroupCursor;

  NodeTableScanState(NodeTable table, NodeGroupScanState groupState) {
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

  /** Declares the dense output window and validates the chunk for publication. */
  private void finish(DataChunk output, int rows) {
    output.setSelection(SelectionVector.all(0, rows));
    output.setCount(rows);
    for (int slot = 0; slot < output.vectorSlots(); slot++) {
      output.vector(slot).setBaseAndCount(0, rows);
    }
    output.validateForPublication();
    metrics.recordMorselEmitted();
  }
}
