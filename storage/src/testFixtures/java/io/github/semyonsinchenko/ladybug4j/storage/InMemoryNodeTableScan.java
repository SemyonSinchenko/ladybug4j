package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.row.NestedValues;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanMetrics;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanRowFilter;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeTableScan;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeTableSource;
import java.util.List;

/**
 * The scan of an {@link InMemoryNodeTable} with native batching: one batch per window of the output
 * chunk's capacity of offsets from the opened range's start, holding its visible, semi-masked rows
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
  private final ScanRowFilter rowFilter;
  private int[] kept = new int[WINDOW];
  private final ScanMetrics metrics = new ScanMetrics();
  private int[] positions = new int[WINDOW];
  private final NestedValues[] nestedCopies;
  private final VectorView[] nestedViews;
  private long cursor;
  private long end;
  private int slice;
  private int sliceCount = 1;
  private boolean closed;

  InMemoryNodeTableScan(
      InMemoryNodeTable table, int[] columnIds, SemiMask mask, ScanRowFilter rowFilter) {
    this.table = table;
    this.columnIds = columnIds;
    this.mask = mask;
    this.rowFilter = rowFilter;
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
    this.slice = slice;
    this.sliceCount = sliceCount;
  }

  @Override
  public boolean next(DataChunk output) {
    if (closed) {
      throw new IllegalStateException(table.tableName() + ": node scan state is closed");
    }
    int batch = output.capacity();
    if (positions.length < batch) {
      positions = new int[batch];
      kept = new int[batch];
    }
    output.reset(0);
    SemiMask enabled = mask != null && mask.isEnabled() ? mask : null;
    while (cursor < end) {
      long windowStart = cursor;
      // A window holds the chunk's capacity of offsets and never crosses a node group.
      long groupEnd =
          windowStart - windowStart % NativeFormat.NODE_GROUP_SIZE + NativeFormat.NODE_GROUP_SIZE;
      long windowEnd = Math.min(Math.min(end, groupEnd), windowStart + batch);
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
      if (sliceCount > 1) {
        visible = NodeTableScan.keepRankSlice(positions, visible, slice, sliceCount);
        if (visible == 0) {
          continue;
        }
      }
      if (rowFilter != null && rowFilter.active()) {
        visible = applyRowFilter(output, visible);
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
    output.reset(0);
    if (!table.isVisible(offset)) {
      metrics.recordRowsDroppedByVisibility(1);
      return false;
    }
    positions[0] = (int) offset;
    decode(output, 1);
    return true;
  }

  /**
   * The row filter's stages over the window's visible positions, as {@code
   * ChunkedNodeGroup.decodeFiltered} runs them: each stage writes the slots it reads at the current
   * positions, evaluates, and keeps the passing positions; {@link #decode} then writes every slot
   * at the survivors. Returns the surviving count.
   */
  private int applyRowFilter(DataChunk output, int visible) {
    int count = visible;
    for (int position = 0; position < rowFilter.stages() && count > 0; position++) {
      int stage = rowFilter.stageAt(position);
      for (int slot = 0; slot < columnIds.length; slot++) {
        if (rowFilter.reads(stage, slot)) {
          output.vector(slot).resetForBatch(0);
          writeSlot(output, slot, count);
          output.vector(slot).setBaseAndCount(0, count);
        }
      }
      output.selectAll(count);
      int passing = rowFilter.filter(stage, output, count, kept);
      if (passing < 0 || passing > count) {
        throw new IllegalStateException(
            "scan predicates kept " + passing + " of " + count + " rows");
      }
      for (int i = 0; i < passing; i++) {
        positions[i] = positions[kept[i]];
      }
      count = passing;
    }
    metrics.recordRowsDroppedByPredicates(visible - count);
    return count;
  }

  private void decode(DataChunk output, int count) {
    for (int slot = 0; slot < columnIds.length; slot++) {
      if (rowFilter != null && rowFilter.reads(slot)) {
        // A UTF-8 vector appends only from its cursor, so a slot a stage wrote restarts empty.
        output.vector(slot).resetForBatch(0);
      }
      writeSlot(output, slot, count);
    }
    output.selectAll(count);
    for (int slot = 0; slot < output.vectorSlots(); slot++) {
      output.vector(slot).setBaseAndCount(0, count);
    }
    output.validateForPublication();
  }

  private void writeSlot(DataChunk output, int slot, int count) {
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
