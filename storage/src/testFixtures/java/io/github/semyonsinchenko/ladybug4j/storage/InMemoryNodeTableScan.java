package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.row.NestedValues;
import java.util.List;

/**
 * The scan of an {@link InMemoryNodeTable} with native batching: one batch per aligned window of
 * {@value NativeFormat#CHUNKED_NODE_GROUP_CAPACITY} offsets, holding its visible, semi-masked rows
 * in ascending order, as {@link NodeTableScanState} emits them. Only row metrics are counted: the
 * source touches no pages.
 *
 * <p>Nested columns are copied from their frozen store with one {@link NestedValues} per projected
 * nested slot, over a store view taken at construction, so a batch gathers exactly the selected
 * rows through the shared copy operations.
 *
 * <p>Lifetime: one worker; the scan holds primitive cursors, one position scratch array sized at
 * construction, and the nested copy state, so steady-state batches allocate nothing per row. The
 * nested store views stay valid until the owning {@link InMemoryTables} close.
 */
final class InMemoryNodeTableScan implements NodeTableScan {

  private static final int WINDOW = NativeFormat.CHUNKED_NODE_GROUP_CAPACITY;

  private final InMemoryNodeTable table;
  private final int[] columnIds;
  private final SemiMask mask;
  private final ScanMetrics metrics = new ScanMetrics();
  private final int[] positions = new int[WINDOW];
  private final NestedValues[] nestedCopies;
  private final VectorView[] nestedViews;
  private long cursor;
  private long end;
  private boolean closed;

  InMemoryNodeTableScan(InMemoryNodeTable table, int[] columnIds, SemiMask mask) {
    this.table = table;
    this.columnIds = columnIds;
    this.mask = mask;
    this.end = table.cardinality();
    this.nestedCopies = new NestedValues[columnIds.length];
    this.nestedViews = new VectorView[columnIds.length];
    for (int slot = 0; slot < columnIds.length; slot++) {
      if (columnIds[slot] != NodeTableSource.INTERNAL_ID_COLUMN_ID
          && columnIds[slot] != NodeTableSource.ABSENT_COLUMN_ID
          && table.column(columnIds[slot]).isNested()) {
        InMemoryColumn column = table.column(columnIds[slot]);
        nestedCopies[slot] = new NestedValues(column.layout(), column.storeGovernor());
        nestedViews[slot] = column.nestedStoreView();
      }
    }
  }

  @Override
  public List<VectorLayout> vectorLayouts() {
    return table.scanVectorLayouts(columnIds);
  }

  @Override
  public ScanMetrics metrics() {
    return metrics;
  }

  /** The range checks and messages of {@link NodeTableScanState#openRange}. */
  @Override
  public void openRange(long startOffset, long endOffset) {
    if (closed) {
      throw new IllegalStateException(table.tableName() + ": node scan state is closed");
    }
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
    if (startOffset % WINDOW != 0) {
      throw new IllegalArgumentException(
          table.tableName() + ": node range start " + startOffset + " is not aligned to " + WINDOW);
    }
    long group = startOffset / NativeFormat.NODE_GROUP_SIZE;
    long groupEnd = group * NativeFormat.NODE_GROUP_SIZE + table.numRowsInNodeGroup((int) group);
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
    if (endOffset != groupEnd && endOffset % WINDOW != 0) {
      throw new IllegalArgumentException(
          table.tableName()
              + ": node range end "
              + endOffset
              + " is neither aligned to "
              + WINDOW
              + " nor the end of node group "
              + group);
    }
    cursor = startOffset;
    end = endOffset;
  }

  @Override
  public boolean next(DataChunk output) {
    if (closed) {
      throw new IllegalStateException(table.tableName() + ": node scan state is closed");
    }
    if (output.capacity() < Limits.DEFAULT_VECTOR_CAPACITY) {
      throw new IllegalArgumentException(
          "morsel capacity "
              + output.capacity()
              + " below the vector capacity "
              + Limits.DEFAULT_VECTOR_CAPACITY);
    }
    output.reset(0);
    SemiMask enabled = mask != null && mask.isEnabled() ? mask : null;
    while (cursor < end) {
      long windowStart = cursor;
      // Node groups are whole windows, so the window end is aligned or the range end.
      long windowEnd = Math.min(end, windowStart - windowStart % WINDOW + WINDOW);
      cursor = windowEnd;
      if (enabled != null && !enabled.anyMasked(windowStart, windowEnd)) {
        continue;
      }
      int visible = 0;
      for (long offset = windowStart; offset < windowEnd; offset++) {
        if (table.isVisible(offset)) {
          positions[visible++] = (int) offset;
        }
      }
      metrics.recordRowsDroppedByVisibility(windowEnd - windowStart - visible);
      if (visible == 0) {
        continue;
      }
      if (enabled != null) {
        int kept = 0;
        for (int i = 0; i < visible; i++) {
          if (enabled.isMasked(positions[i])) {
            positions[kept++] = positions[i];
          }
        }
        metrics.recordRowsDroppedBySemiMask(visible - kept);
        visible = kept;
        if (visible == 0) {
          continue;
        }
      }
      decode(output, visible);
      metrics.recordMorselEmitted();
      return true;
    }
    return false;
  }

  /** The offset check and visibility of {@link NodeTableScanState#lookup}. */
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
    if (output.capacity() < Limits.DEFAULT_VECTOR_CAPACITY) {
      throw new IllegalArgumentException(
          "morsel capacity "
              + output.capacity()
              + " below the vector capacity "
              + Limits.DEFAULT_VECTOR_CAPACITY);
    }
    output.reset(0);
    if (!table.isVisible(offset)) {
      metrics.recordRowsDroppedByVisibility(1);
      return false;
    }
    positions[0] = (int) offset;
    decode(output, 1);
    return true;
  }

  private void decode(DataChunk output, int count) {
    for (int slot = 0; slot < columnIds.length; slot++) {
      if (columnIds[slot] == NodeTableSource.INTERNAL_ID_COLUMN_ID) {
        VectorView ids = output.vector(slot).openWriteView(0, count);
        long tableId = table.tableId();
        for (int i = 0; i < count; i++) {
          ids.setId(i, tableId, positions[i]);
        }
      } else if (columnIds[slot] == NodeTableSource.ABSENT_COLUMN_ID) {
        StructColumn.nullRows(output.vector(slot), 0, count);
      } else if (nestedCopies[slot] != null) {
        nestedCopies[slot].append(nestedViews[slot], positions, 0, count, output.vector(slot), 0);
      } else {
        table.column(columnIds[slot]).write(output.vector(slot), positions, count);
      }
    }
    output.selectAll(count);
    for (int slot = 0; slot < output.vectorSlots(); slot++) {
      output.vector(slot).setBaseAndCount(0, count);
    }
    output.validateForPublication();
  }

  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    for (NestedValues copies : nestedCopies) {
      if (copies != null) {
        copies.close();
      }
    }
  }
}
