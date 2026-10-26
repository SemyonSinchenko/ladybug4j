package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.support.StateOwnership;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.PackedSliceWriter;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionCursor;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;

/**
 * The reusable worker-local scan state of one relationship table: a captured bound internal-ID
 * batch sorted by node offset, selective CSR header decode, packed one-hop expansion into at most
 * {@value SystemConfig#DEFAULT_VECTOR_CAPACITY} children, and exact degree helpers.
 *
 * <p>The state publishes the served parent positions in serving (ascending node-offset) order and a
 * monotonic prefix-offset array whose terminal entry is the batch child count, then installs the
 * owned {@link PackedChildSlices} descriptor on the output chunk state. A single served parent is
 * reported as one {@code {0, childCount}} slice.
 *
 * <p>Lifetime: one scan, one worker ({@code WORKER_LOCAL}); columns are reopened per CSR group and
 * header values are decoded into reusable scratch, never retained. The packed descriptor is
 * batch-local and released by the output chunk reset.
 */
public final class RelTableScanState implements AutoCloseable {

  /** Support entry for the relationship scan contract. */
  public static final SupportEntry SUPPORT =
      SupportEntry.implemented(
          "storage",
          "RelTableScanState",
          "LBJ-storage-rel-table-scan-state",
          java.util.Set.of(StateOwnership.WORKER_LOCAL),
          "single-worker packed CSR expansion over ALL/INDEXED/BITMASK/flat bound selections: "
              + "parents "
              + "served in node-offset order with an owned packed descriptor (ordered parent "
              + "positions plus prefix offsets) installed on the output chunk, duplicate parents "
              + "preserved, zero-child parents omitted, cursor resume inside a long list, optional "
              + "neighbor semi mask, and exact degree/count helpers");

  private static final int BATCH_CAPACITY = SystemConfig.DEFAULT_VECTOR_CAPACITY;

  private final RelTable table;
  private final RelTableData data;
  private final int[] projection;
  private final SemiMask mask;
  private final PageFile file;
  private final long boundRowCount;
  private final long neighborRowCount;
  private final long nextRelOffset;
  private final int neighborSlot;
  private final MemoryGovernor governor;
  private final MemoryScope scope;
  private int parentDomain;
  private final ScanMetrics metrics = new ScanMetrics();

  private final SelectionCursor boundCursor = new SelectionCursor();
  private final int[] boundPositions = new int[BATCH_CAPACITY];
  private final long[] boundOffsets = new long[BATCH_CAPACITY];
  private int boundCount;
  private int parentCursor;
  private long resumeRow = -1;

  private final int[] servedParents = new int[BATCH_CAPACITY];
  private final long[] prefixOffsets = new long[BATCH_CAPACITY + 1];
  private int servedCount;
  private int childCount;
  private boolean initialized;
  private boolean closed;

  private final long[] rowScratch = new long[BATCH_CAPACITY];
  private final long[] headerScratch = new long[2];
  private final long[] neighborScratch = new long[BATCH_CAPACITY];

  private CsrGroup openGroup;
  private int headerCount;
  private Column offsetColumn;
  private Column lengthColumn;
  private final Column[] columns;

  // Reused header-window result; readHeaderWindow fills these instead of allocating per parent.
  private long windowStart;
  private long windowEnd;
  private long windowLength;

  RelTableScanState(
      RelTable table,
      RelTableData data,
      int[] projection,
      SemiMask mask,
      PageFile file,
      long boundRowCount,
      long neighborRowCount,
      long nextRelOffset,
      MemoryGovernor governor,
      MemoryScope scope) {
    this.table = table;
    this.data = data;
    this.projection = projection.clone();
    this.mask = mask;
    this.file = file;
    this.boundRowCount = boundRowCount;
    this.neighborRowCount = neighborRowCount;
    this.nextRelOffset = nextRelOffset;
    this.governor = governor;
    this.scope = scope;
    this.columns = new Column[projection.length];
    int slot = -1;
    for (int i = 0; i < projection.length; i++) {
      if (projection[i] == 0) {
        slot = i;
      }
    }
    this.neighborSlot = slot;
  }

  /** The relationship table name. */
  public String tableName() {
    return table.tableName();
  }

  /** The stored direction of this scan. */
  public RelDirection direction() {
    return data.direction();
  }

  /** The decode accounting of this scan. */
  public ScanMetrics metrics() {
    return metrics;
  }

  /** The number of parent slices in the last published batch. */
  public int servedParentCount() {
    return servedCount;
  }

  /** The ordered bound-domain positions of the parents served by the last batch. */
  public int[] servedParentPositions() {
    int[] copy = new int[servedCount];
    System.arraycopy(servedParents, 0, copy, 0, servedCount);
    return copy;
  }

  /** The monotonic prefix offsets of the last batch, terminal entry included. */
  public long[] prefixOffsets() {
    long[] copy = new long[servedCount + 1];
    System.arraycopy(prefixOffsets, 0, copy, 0, servedCount + 1);
    return copy;
  }

  /**
   * Captures one bound batch (a Vector of internal IDs plus its shared selection). The bound table
   * must be this direction's bound node table, every offset must be in range, and duplicate bound
   * positions are preserved.
   */
  public void init(ValueVector bound) {
    requireOpen();
    if (bound.layout().form()
        != io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout.Form.INTERNAL_ID) {
      throw new FormatException(table.tableName() + ": bound vector is not an internal-ID column");
    }
    SelectionVector selection = bound.state().selection();
    parentDomain = selection.domainCount();
    int selected = (int) selection.selectedCount();
    if (selected > BATCH_CAPACITY) {
      throw new FormatException(
          table.tableName() + ": bound selection of " + selected + " exceeds the batch capacity");
    }
    long boundTableId = data.boundTableId();
    VectorView ids = bound.view();
    // A flat bound chunk may select a position past the vector's published row count, so the
    // bound is the vector's buffer rather than its window.
    int positionLimit = bound.capacity() - ids.base();
    int captured = 0;
    boundCursor.reset(selection);
    for (int position = boundCursor.next(); position >= 0; position = boundCursor.next()) {
      if (position >= positionLimit) {
        throw new IndexOutOfBoundsException(
            table.tableName()
                + ": bound selection position "
                + position
                + " is outside the bound vector's "
                + positionLimit
                + " rows");
      }
      long tableId = ids.tableIdAt(position);
      long offset = ids.offsetAt(position);
      if (tableId != boundTableId) {
        throw new FormatException(
            table.tableName()
                + ": bound node "
                + tableId
                + ":"
                + offset
                + " is not in the bound table "
                + boundTableId);
      }
      if (offset < 0 || offset >= boundRowCount) {
        throw new FormatException(
            table.tableName()
                + " "
                + data.direction().lowerName()
                + ": bound node offset "
                + offset
                + " leaves the bound table's "
                + boundRowCount
                + " rows");
      }
      boundPositions[captured] = position;
      boundOffsets[captured] = offset;
      captured++;
    }
    sortByOffset(captured);
    boundCount = captured;
    parentCursor = 0;
    resumeRow = -1;
    initialized = true;
  }

  private void sortByOffset(int count) {
    for (int i = 1; i < count; i++) {
      long offset = boundOffsets[i];
      int position = boundPositions[i];
      int j = i - 1;
      while (j >= 0 && boundOffsets[j] > offset) {
        boundOffsets[j + 1] = boundOffsets[j];
        boundPositions[j + 1] = boundPositions[j];
        j--;
      }
      boundOffsets[j + 1] = offset;
      boundPositions[j + 1] = position;
    }
  }

  /**
   * Expands the next packed batch into {@code output}, returning the child count or {@code -1} when
   * the bound batch is exhausted. Output vectors are dense {@code [0, childCount)} child rows.
   */
  public int next(DataChunk output) {
    requireOpen();
    if (!initialized) {
      throw new IllegalStateException("call init(bound) before next(output)");
    }
    requireOpenScope();
    if (output.isClosed()) {
      throw new IllegalStateException(table.tableName() + ": output chunk is closed");
    }
    if (Thread.currentThread().isInterrupted()) {
      throw new IllegalStateException(table.tableName() + ": CSR scan interrupted before a batch");
    }
    if (output.capacity() < BATCH_CAPACITY) {
      throw new FormatException(
          table.tableName() + ": output capacity must be at least " + BATCH_CAPACITY);
    }
    if (output.vectorSlots() < projection.length) {
      throw new FormatException(
          table.tableName() + ": output carries fewer vectors than the projection");
    }
    if (mask != null && mask.isEnabled() && mask.getNumMaskedNodes() == 0) {
      // One batch-level skip: an enabled empty mask proves this scan emits nothing. Clear any
      // previous batch so a stale descriptor is never observable through this call.
      childCount = 0;
      servedCount = 0;
      prefixOffsets[0] = 0;
      output.reset(0);
      metrics.recordPagesSkipped(ScanMetrics.SkipReason.SEMI_MASK_EMPTY, 1);
      return -1;
    }
    childCount = 0;
    servedCount = 0;
    prefixOffsets[0] = 0;
    CsrGroup batchGroup = null;
    while (parentCursor < boundCount && childCount < BATCH_CAPACITY) {
      long boundOffset = boundOffsets[parentCursor];
      CsrGroup group = data.groupFor(boundOffset);
      int nodeInGroup = (int) (boundOffset & (SystemConfig.NODE_GROUP_SIZE - 1));
      if (group == null || group.isEmpty()) {
        parentCursor++;
        resumeRow = -1;
        continue;
      }
      // Native scans one CSR node group at a time: a batch never mixes rows decoded through two
      // different groups' column sets. The cursor stays on the first parent of the next group.
      if (batchGroup == null) {
        batchGroup = group;
      } else if (group != batchGroup && childCount > 0) {
        break;
      }
      openGroup(group);
      readHeaderWindow(nodeInGroup);
      long start = windowStart;
      long end = windowEnd;
      long length = windowLength;
      if (resumeRow < 0) {
        if (length == 0) {
          parentCursor++;
          resumeRow = -1;
          continue;
        }
        if (start + length > end || end > group.numRows()) {
          throw new FormatException(
              group.offsetSourceLocation()
                  + ": "
                  + table.tableName()
                  + " "
                  + data.direction().lowerName()
                  + " group "
                  + group.groupIndex()
                  + " node "
                  + nodeInGroup
                  + ": list ["
                  + start
                  + ", "
                  + (start + length)
                  + ") leaves region end "
                  + end
                  + " of "
                  + group.numRows()
                  + " rows");
        }
        resumeRow = start;
      }
      int before = childCount;
      long listEnd = start + length;
      while (resumeRow < listEnd && childCount < BATCH_CAPACITY) {
        int take = (int) Math.min(listEnd - resumeRow, BATCH_CAPACITY - childCount);
        decodeNeighborRun(group, resumeRow, take);
        for (int i = 0; i < take; i++) {
          long row = resumeRow + i;
          if (!group.visibility().isVisible(row)) {
            metrics.recordRowsDroppedByVisibility(1);
            continue;
          }
          if (mask != null && mask.isEnabled() && !mask.isMasked(neighborScratch[i])) {
            metrics.recordRowsDroppedByNeighborMask(1);
            continue;
          }
          rowScratch[childCount++] = row;
        }
        resumeRow += take;
      }
      if (childCount > before) {
        metrics.recordParentsServed(1);
        servedParents[servedCount++] = boundPositions[parentCursor];
        prefixOffsets[servedCount] = childCount;
      }
      if (resumeRow < listEnd) {
        break;
      }
      parentCursor++;
      resumeRow = -1;
    }
    if (childCount == 0 && parentCursor >= boundCount) {
      return -1;
    }
    requireOpenScope();
    if (Thread.currentThread().isInterrupted()) {
      throw new IllegalStateException(
          table.tableName() + ": CSR scan interrupted before publishing " + childCount + " rows");
    }
    output.reset(childCount);
    try {
      decodeBatch(output);
      PackedSliceWriter packed = output.packedSliceWriter();
      packed.begin(servedCount, parentDomain);
      for (int i = 0; i < servedCount; i++) {
        packed.setParentPosition(i, servedParents[i]);
      }
      for (int i = 0; i <= servedCount; i++) {
        packed.setPrefixOffset(i, prefixOffsets[i]);
      }
      packed.publish(childCount);
      output.validateForPublication();
    } catch (RuntimeException | Error failure) {
      // No partial batch is observable: the child rows were only written after reset, so a failed
      // decode or descriptor publication returns the chunk to an empty published state.
      output.reset(0);
      throw failure;
    }
    metrics.recordChildrenEmitted(childCount);
    metrics.recordMorselEmitted();
    return childCount;
  }

  /**
   * Closes this scan state. The state owns no page leases or off-heap buffers; closing is an
   * idempotent lifecycle marker that prevents later batches from being published.
   */
  @Override
  public void close() {
    closed = true;
  }

  private void requireOpen() {
    if (closed) {
      throw new IllegalStateException(table.tableName() + ": CSR scan state is closed");
    }
  }

  private void requireOpenScope() {
    if (scope != null && scope.isClosed()) {
      throw new IllegalStateException(
          table.tableName() + ": CSR scan scope is closed; no batch is published");
    }
  }

  private void decodeBatch(DataChunk output) {
    for (int slot = 0; slot < projection.length; slot++) {
      ValueVector vector = output.vector(slot);
      Column column = columns[slot];
      if (column == null) {
        continue;
      }
      if (column.form() == Column.ValueForm.STRING) {
        column.scanStringLongPositions(rowScratch, childCount, vector, 0);
      } else {
        column.scanLongPositions(rowScratch, childCount, vector, 0);
      }
      if (projection[slot] == 1) {
        validateRelationshipIds(vector);
      }
    }
  }

  private void validateRelationshipIds(ValueVector ids) {
    for (int i = 0; i < childCount; i++) {
      long offset = ids.offsetAt(i);
      if (offset < 0 || offset >= nextRelOffset) {
        throw new FormatException(
            openGroup.columnSourceLocation(1)
                + ": "
                + table.tableName()
                + " "
                + data.direction().lowerName()
                + " group "
                + openGroup.groupIndex()
                + " data row "
                + rowScratch[i]
                + ": relationship ID offset "
                + offset
                + " leaves the inner table's next relationship offset "
                + nextRelOffset);
      }
    }
  }

  private void decodeNeighborRun(CsrGroup group, long start, int take) {
    Column neighbor = columns[neighborSlot];
    if (neighbor == null) {
      throw new FormatException(table.tableName() + ": neighbor-ID column was not opened");
    }
    neighbor.decodeContiguous(start, take, neighborScratch, 0);
    for (int i = 0; i < take; i++) {
      long neighborOffset = neighborScratch[i];
      if (neighborOffset < 0 || neighborOffset >= neighborRowCount) {
        throw new FormatException(
            openGroup.columnSourceLocation(0)
                + ": "
                + table.tableName()
                + " "
                + data.direction().lowerName()
                + " group "
                + openGroup.groupIndex()
                + " data row "
                + (start + i)
                + ": neighbor offset "
                + neighborOffset
                + " leaves the neighbor table's "
                + neighborRowCount
                + " rows");
      }
    }
  }

  /** Decodes the addressed node's offset/length window into the reused fields. */
  private void readHeaderWindow(int nodeInGroup) {
    if (nodeInGroup >= headerCount) {
      windowStart = 0;
      windowEnd = 0;
      windowLength = 0;
      return;
    }
    long start;
    long end;
    if (nodeInGroup == 0) {
      offsetColumn.decodeContiguous(0, 1, headerScratch, 0);
      start = 0;
      end = headerScratch[0];
    } else {
      offsetColumn.decodeContiguous(nodeInGroup - 1L, 2, headerScratch, 0);
      start = headerScratch[0];
      end = headerScratch[1];
    }
    lengthColumn.decodeContiguous(nodeInGroup, 1, headerScratch, 0);
    long length = headerScratch[0];
    if (start < 0 || end < 0 || length < 0 || end < start || length > end - start) {
      throw new FormatException(
          openGroup.offsetSourceLocation()
              + ": "
              + table.tableName()
              + " "
              + data.direction().lowerName()
              + " group "
              + openGroup.groupIndex()
              + " node "
              + nodeInGroup
              + ": corrupt CSR window start "
              + start
              + ", end "
              + end
              + ", length "
              + length);
    }
    windowStart = start;
    windowEnd = end;
    windowLength = length;
  }

  private void openGroup(CsrGroup group) {
    if (group == openGroup) {
      return;
    }
    openGroup = group;
    offsetColumn = group.openOffsetColumn(metrics);
    lengthColumn = group.openLengthColumn(metrics);
    headerCount = offsetColumn == null ? 0 : (int) offsetColumn.numRows();
    if (offsetColumn == null || offsetColumn.numRows() != lengthColumn.numRows()) {
      throw new FormatException(
          group.offsetSourceLocation()
              + ": "
              + table.tableName()
              + " "
              + data.direction().lowerName()
              + " group "
              + group.groupIndex()
              + ": CSR offset/length header counts disagree");
    }
    for (int slot = 0; slot < projection.length; slot++) {
      int columnId = projection[slot];
      StorageMetadata.ColumnChunk chunk = group.chunks().get(columnId);
      StorageMetadata.ColumnChunkData first = chunk.segments().get(0);
      Column column;
      if (columnId == 0) {
        column =
            Column.openInternalId(
                table.tableName(),
                0,
                table.columnName(0),
                first.dataType(),
                chunk,
                file,
                group.numRows(),
                metrics,
                data.neighborTableId(),
                StorageContracts.REL_TABLE);
      } else if (columnId == 1) {
        column =
            Column.openInternalId(
                table.tableName(),
                1,
                table.columnName(1),
                first.dataType(),
                chunk,
                file,
                group.numRows(),
                metrics,
                data.relTableId(),
                StorageContracts.REL_TABLE);
      } else {
        column =
            Column.open(
                table.tableName(),
                columnId,
                table.columnName(columnId),
                table.columnType(columnId),
                chunk,
                file,
                group.numRows(),
                metrics,
                StorageContracts.REL_TABLE);
      }
      columns[slot] = column;
    }
  }

  /**
   * Counts the visible (and optionally masked) rows of the declared lists for {@code [fromNode,
   * toNodeExclusive)} within one CSR group without publishing a batch. Header values are decoded in
   * reusable windows; the exact-degree helper calls this for one node and {@code RelTable.count}
   * calls it for a whole group interval.
   */
  static long countRange(
      CsrGroup group,
      RelDirection direction,
      int fromNode,
      int toNodeExclusive,
      SemiMask mask,
      long neighborTableId,
      long neighborRowCount,
      PageFile file,
      ScanMetrics metrics) {
    if (metrics == null) {
      throw new IllegalArgumentException("metrics");
    }
    if (fromNode >= toNodeExclusive) {
      return 0;
    }
    if (mask != null && mask.isEnabled() && mask.getNumMaskedNodes() == 0) {
      metrics.recordPagesSkipped(ScanMetrics.SkipReason.SEMI_MASK_EMPTY, 1);
      return 0;
    }
    Column offsets = group.openOffsetColumn(metrics);
    Column lengths = group.openLengthColumn(metrics);
    if (offsets == null) {
      return 0;
    }
    if (offsets.numRows() != lengths.numRows()) {
      throw new FormatException(
          group.offsetSourceLocation()
              + ": "
              + group.tableName()
              + " "
              + direction.lowerName()
              + " group "
              + group.groupIndex()
              + ": CSR offset/length header counts disagree");
    }
    int headerCount = (int) offsets.numRows();
    int to = Math.min(toNodeExclusive, headerCount);
    if (fromNode >= to) {
      return 0;
    }
    boolean needsVisibility = group.visibility().tracksAnyRow();
    boolean needsMask = mask != null && mask.isEnabled();
    Column neighbor = null;
    if (needsMask) {
      StorageMetadata.ColumnChunk chunk = group.chunks().get(0);
      neighbor =
          Column.openInternalId(
              group.tableName(),
              0,
              "NBR_ID",
              chunk.segments().get(0).dataType(),
              chunk,
              file,
              group.numRows(),
              metrics,
              neighborTableId);
    }
    long visible = 0;
    long[] offsetWindow = new long[BATCH_CAPACITY + 1];
    long[] lengthWindow = new long[BATCH_CAPACITY];
    long[] neighbors = needsMask ? new long[BATCH_CAPACITY] : null;
    for (int base = fromNode; base < to; base += BATCH_CAPACITY) {
      int count = Math.min(BATCH_CAPACITY, to - base);
      int offsetBase = base == 0 ? 0 : base - 1;
      int offsetCount = count + (base == 0 ? 0 : 1);
      offsets.decodeContiguous(offsetBase, offsetCount, offsetWindow, 0);
      lengths.decodeContiguous(base, count, lengthWindow, 0);
      int shift = base == 0 ? 0 : 1;
      for (int i = 0; i < count; i++) {
        int node = base + i;
        long start = node == 0 ? 0 : offsetWindow[base == 0 ? i - 1 : i];
        long end = offsetWindow[i + shift];
        long length = lengthWindow[i];
        if (start < 0
            || end < 0
            || length < 0
            || end < start
            || length > end - start
            || end > group.numRows()) {
          throw new FormatException(
              group.offsetSourceLocation()
                  + ": "
                  + group.tableName()
                  + " "
                  + direction.lowerName()
                  + " group "
                  + group.groupIndex()
                  + " node "
                  + node
                  + ": corrupt CSR list window start "
                  + start
                  + ", end "
                  + end
                  + ", length "
                  + length);
        }
        if (length == 0) {
          continue;
        }
        if (!needsVisibility && !needsMask) {
          visible += length;
          continue;
        }
        long listEnd = start + length;
        long row = start;
        while (row < listEnd) {
          int take = (int) Math.min(listEnd - row, BATCH_CAPACITY);
          if (neighbor != null) {
            neighbor.decodeContiguous(row, take, neighbors, 0);
            for (int j = 0; j < take; j++) {
              if (neighbors[j] < 0 || neighbors[j] >= neighborRowCount) {
                throw new FormatException(
                    group.columnSourceLocation(0)
                        + ": "
                        + group.tableName()
                        + " "
                        + direction.lowerName()
                        + " group "
                        + group.groupIndex()
                        + " data row "
                        + (row + j)
                        + ": neighbor offset "
                        + neighbors[j]
                        + " leaves the neighbor table's "
                        + neighborRowCount
                        + " rows");
              }
            }
          }
          for (int j = 0; j < take; j++) {
            if (needsVisibility && !group.visibility().isVisible(row + j)) {
              continue;
            }
            if (needsMask && !mask.isMasked(neighbors[j])) {
              continue;
            }
            visible++;
          }
          row += take;
        }
      }
    }
    return visible;
  }
}
