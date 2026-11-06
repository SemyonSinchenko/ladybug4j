package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.PackedSliceWriter;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionCursor;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import java.util.List;

/**
 * The extend scan of an {@link InMemoryRelTable} in one direction, batching exactly as {@link
 * RelTableScanState} does: bound parents in {@link RelTableScanState#sortByOffset} order, at most
 * {@value Limits#DEFAULT_VECTOR_CAPACITY} visible, neighbor-masked children per batch, no batch
 * mixing bound nodes of two non-empty node groups, a list longer than the remaining batch room
 * resumed in the next batch, and the packed-child-slice descriptor installed on every published
 * batch. The serving loop mirrors {@code RelTableScanState.expand}; the storage conformance test
 * compares the two batch by batch.
 *
 * <p>Lifetime: one worker; cursors and scratch arrays are sized at construction, so steady-state
 * batches allocate nothing per row or edge.
 */
final class InMemoryRelTableScan implements RelTableScan {

  private static final int BATCH_CAPACITY = Limits.DEFAULT_VECTOR_CAPACITY;

  private final InMemoryRelTable table;
  private final InMemoryRelTable.Adjacency adjacency;
  private final int[] projection;
  private final List<VectorLayout> layouts;
  private final SemiMask mask;
  private final int neighborSlot;
  private final ScanMetrics metrics = new ScanMetrics();

  private final SelectionCursor boundCursor = new SelectionCursor();
  private final int[] boundPositions = new int[BATCH_CAPACITY];
  private final long[] boundOffsets = new long[BATCH_CAPACITY];
  private int boundCount;
  private int parentDomain;
  private int parentCursor;
  private long resumeRow = -1;

  private final int[] servedParents = new int[BATCH_CAPACITY];
  private final long[] prefixOffsets = new long[BATCH_CAPACITY + 1];
  private final int[] edgeScratch = new int[BATCH_CAPACITY];
  private int servedCount;
  private int childCount;
  private boolean initialized;
  private boolean closed;

  InMemoryRelTableScan(
      InMemoryRelTable table,
      InMemoryRelTable.Adjacency adjacency,
      int[] projection,
      List<VectorLayout> layouts,
      SemiMask mask) {
    this.table = table;
    this.adjacency = adjacency;
    this.projection = projection;
    this.layouts = layouts;
    this.mask = mask;
    int slot = -1;
    for (int i = 0; i < projection.length; i++) {
      if (projection[i] == 0) {
        slot = i;
      }
    }
    this.neighborSlot = slot;
  }

  @Override
  public List<VectorLayout> vectorLayouts() {
    return layouts;
  }

  @Override
  public ScanMetrics metrics() {
    return metrics;
  }

  @Override
  public int servedParentCount() {
    return servedCount;
  }

  @Override
  public int[] servedParentPositions() {
    int[] copy = new int[servedCount];
    System.arraycopy(servedParents, 0, copy, 0, servedCount);
    return copy;
  }

  @Override
  public long[] prefixOffsets() {
    long[] copy = new long[servedCount + 1];
    System.arraycopy(prefixOffsets, 0, copy, 0, servedCount + 1);
    return copy;
  }

  /** The bound-batch checks and messages of {@link RelTableScanState#init}. */
  @Override
  public void init(ValueVector bound) {
    requireOpen();
    if (bound.layout().form() != VectorLayout.Form.INTERNAL_ID) {
      throw new FormatException(table.tableName() + ": bound vector is not an internal-ID column");
    }
    SelectionVector selection = bound.state().selection();
    parentDomain = selection.domainCount();
    int selected = (int) selection.selectedCount();
    if (selected > BATCH_CAPACITY) {
      throw new FormatException(
          table.tableName() + ": bound selection of " + selected + " exceeds the batch capacity");
    }
    VectorView ids = bound.view();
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
      if (tableId != adjacency.boundTableId) {
        throw new FormatException(
            table.tableName()
                + ": bound node "
                + tableId
                + ":"
                + offset
                + " is not in the bound table "
                + adjacency.boundTableId);
      }
      if (offset < 0 || offset >= adjacency.boundRows) {
        throw new FormatException(
            table.tableName()
                + " "
                + adjacency.direction.lowerName()
                + ": bound node offset "
                + offset
                + " leaves the bound table's "
                + adjacency.boundRows
                + " rows");
      }
      boundPositions[captured] = position;
      boundOffsets[captured] = offset;
      captured++;
    }
    RelTableScanState.sortByOffset(boundOffsets, boundPositions, captured);
    boundCount = captured;
    parentCursor = 0;
    resumeRow = -1;
    initialized = true;
  }

  @Override
  public int next(DataChunk output) {
    requireOpen();
    if (!initialized) {
      throw new IllegalStateException("call init(bound) before next(output)");
    }
    if (output.isClosed()) {
      throw new IllegalStateException(table.tableName() + ": output chunk is closed");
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
      childCount = 0;
      servedCount = 0;
      prefixOffsets[0] = 0;
      output.reset(0);
      return -1;
    }
    if (parentCursor >= boundCount) {
      return -1;
    }
    childCount = 0;
    servedCount = 0;
    prefixOffsets[0] = 0;
    output.reset(0);
    expand(output);
    if (childCount == 0 && parentCursor >= boundCount) {
      return -1;
    }
    decodeBatch(output);
    output.selectAll(childCount);
    for (int slot = 0; slot < output.vectorSlots(); slot++) {
      output.vector(slot).setBaseAndCount(0, childCount);
    }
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
    metrics.recordChildrenEmitted(childCount);
    metrics.recordMorselEmitted();
    return childCount;
  }

  /** The serving loop of {@code RelTableScanState.expand} over the heap CSR. */
  private void expand(DataChunk output) {
    VectorView neighbors = output.vector(neighborSlot).openWriteView(0, BATCH_CAPACITY);
    long batchGroup = -1;
    while (parentCursor < boundCount && childCount < BATCH_CAPACITY) {
      long boundOffset = boundOffsets[parentCursor];
      long group = boundOffset / NativeFormat.NODE_GROUP_SIZE;
      if (!adjacency.groupHasRows(group)) {
        parentCursor++;
        resumeRow = -1;
        continue;
      }
      if (childCount == 0) {
        batchGroup = group;
      } else if (group != batchGroup) {
        break;
      }
      long start = adjacency.listStart[(int) boundOffset];
      long length = adjacency.listStart[(int) boundOffset + 1] - start;
      if (resumeRow < 0) {
        if (length == 0) {
          parentCursor++;
          continue;
        }
        resumeRow = start;
      }
      int before = childCount;
      long listEnd = start + length;
      while (resumeRow < listEnd && childCount < BATCH_CAPACITY) {
        int take = (int) Math.min(listEnd - resumeRow, BATCH_CAPACITY - childCount);
        expandRun(neighbors, resumeRow, take);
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
  }

  /** Keeps the visible, masked rows of CSR rows {@code [row0, row0 + take)} at the child cursor. */
  private void expandRun(VectorView neighbors, long row0, int take) {
    boolean masked = mask != null && mask.isEnabled();
    long neighborTableId = adjacency.neighborTableId;
    int kept = childCount;
    for (int i = 0; i < take; i++) {
      int row = (int) (row0 + i);
      int edge = adjacency.edges[row];
      if (table.isDeleted(edge)) {
        metrics.recordRowsDroppedByVisibility(1);
        continue;
      }
      long neighborOffset = adjacency.neighbors[row];
      if (masked && !mask.isMasked(neighborOffset)) {
        metrics.recordRowsDroppedByNeighborMask(1);
        continue;
      }
      neighbors.setId(kept, neighborTableId, neighborOffset);
      edgeScratch[kept++] = edge;
    }
    childCount = kept;
  }

  private void decodeBatch(DataChunk output) {
    for (int slot = 0; slot < projection.length; slot++) {
      if (slot == neighborSlot) {
        continue;
      }
      ValueVector vector = output.vector(slot);
      if (projection[slot] == 1) {
        VectorView ids = vector.openWriteView(0, childCount);
        long relTableId = table.relTableId();
        for (int i = 0; i < childCount; i++) {
          ids.setId(i, relTableId, edgeScratch[i]);
        }
      } else if (projection[slot] == RelTableSource.ABSENT_COLUMN_ID) {
        StructColumn.nullRows(vector, 0, childCount);
      } else {
        table.column(projection[slot]).write(vector, edgeScratch, childCount);
      }
    }
  }

  private void requireOpen() {
    if (closed) {
      throw new IllegalStateException(table.tableName() + ": CSR scan state is closed");
    }
  }

  @Override
  public void close() {
    closed = true;
  }
}
