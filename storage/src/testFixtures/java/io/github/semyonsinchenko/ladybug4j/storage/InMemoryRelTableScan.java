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
import io.github.semyonsinchenko.ladybug4j.storage.model.BoundCapture;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanMetrics;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanRowFilter;
import io.github.semyonsinchenko.ladybug4j.storage.model.ServedParentRuns;
import io.github.semyonsinchenko.ladybug4j.storage.spi.RelTableScan;
import io.github.semyonsinchenko.ladybug4j.storage.spi.RelTableSource;
import java.util.List;

/**
 * The extend scan of an {@link InMemoryRelTable} in one direction, batching exactly as {@link
 * RelTableScanState} does: bound parents in {@link BoundOffsetOrder} order, at most the output
 * chunk's capacity of visible, neighbor-masked children per batch, no batch mixing bound nodes of
 * two non-empty node groups, a list longer than the remaining batch room resumed in the next batch,
 * and the packed-child-slice descriptor installed on every published batch. The serving loop
 * mirrors {@code RelTableScanState.expand}; the storage conformance test compares the two batch by
 * batch. A row filter (scan predicates) is applied as the native scan applies it: stage by stage
 * over the batch, dropping failing rows with their neighbor IDs and parents left without rows,
 * expanding again while a batch empties and parents remain. A temporal adjacency window narrows
 * each bound node to its in-range CSR rows in ascending order, as the native scan does.
 *
 * <p>Lifetime: one worker; scratch arrays are sized for the default vector capacity at construction
 * and grow once to a larger bound vector's or output chunk's capacity, so steady-state batches
 * allocate nothing per row or edge.
 */
final class InMemoryRelTableScan implements RelTableScan {

  private final InMemoryRelTable table;
  private final InMemoryRelTable.Adjacency adjacency;
  private final int[] projection;
  private final List<VectorLayout> layouts;
  private final SemiMask mask;
  private final ScanRowFilter rowFilter;
  private final TemporalAdjacencyWindow window;
  private boolean rangedParent;
  private int rangeCursor;
  private int rangeCount;
  private int[] keptScratch = new int[Limits.DEFAULT_VECTOR_CAPACITY];
  private final int neighborSlot;
  private final ScanMetrics metrics = new ScanMetrics();

  private final SelectionCursor boundCursor = new SelectionCursor();
  private int[] boundPositions = new int[Limits.DEFAULT_VECTOR_CAPACITY];
  private long[] boundOffsets = new long[Limits.DEFAULT_VECTOR_CAPACITY];
  private final BoundOffsetOrder boundOrder = new BoundOffsetOrder();
  private int boundCount;
  private int parentDomain;
  private int parentCursor;
  private long resumeRow = -1;
  private int listSlice;
  private int listSlices = 1;
  private long listSliceRows = Long.MAX_VALUE;

  private int[] servedParents = new int[Limits.DEFAULT_VECTOR_CAPACITY];
  private long[] prefixOffsets = new long[Limits.DEFAULT_VECTOR_CAPACITY + 1];
  private final ServedParentRuns stageParents = new ServedParentRuns();
  private int[] edgeScratch = new int[Limits.DEFAULT_VECTOR_CAPACITY];
  // The CSR row of every child of the batch in flight, its native position.
  private long[] rowScratch = new long[Limits.DEFAULT_VECTOR_CAPACITY];
  private int batchCapacity;
  private int servedCount;
  private int childCount;
  private boolean initialized;
  private boolean closed;

  InMemoryRelTableScan(
      InMemoryRelTable table,
      InMemoryRelTable.Adjacency adjacency,
      int[] projection,
      List<VectorLayout> layouts,
      SemiMask mask,
      ScanRowFilter rowFilter,
      TemporalAdjacencyWindow window) {
    this.table = table;
    this.rowFilter = rowFilter;
    this.window = window;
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

  @Override
  public long childPositionAt(int child) {
    if (child < 0 || child >= childCount) {
      throw new IndexOutOfBoundsException("child " + child + " outside [0, " + childCount + ")");
    }
    return rowScratch[child];
  }

  @Override
  public int servedParentAt(int index) {
    if (index < 0 || index >= servedCount) {
      throw new IndexOutOfBoundsException("parent " + index + " outside [0, " + servedCount + ")");
    }
    return servedParents[index];
  }

  @Override
  public long prefixOffsetAt(int index) {
    if (index < 0 || index > servedCount) {
      throw new IndexOutOfBoundsException("prefix " + index + " outside [0, " + servedCount + "]");
    }
    return prefixOffsets[index];
  }

  /** The bound-batch checks and messages of {@link RelTableScanState#init}. */
  @Override
  public void init(ValueVector bound) {
    init(bound, BoundCapture.STRICT);
  }

  @Override
  public void init(ValueVector bound, BoundCapture capture) {
    boolean skipUnmatched =
        switch (capture) {
          case STRICT -> false;
          case MATCHING_NON_NULL -> true;
        };
    requireOpen();
    if (bound.layout().form() != VectorLayout.Form.INTERNAL_ID) {
      throw new FormatException(table.tableName() + ": bound vector is not an internal-ID column");
    }
    SelectionVector selection = bound.state().selection();
    parentDomain = selection.domainCount();
    int selected = (int) selection.selectedCount();
    if (selected > bound.capacity()) {
      throw new FormatException(
          table.tableName() + ": bound selection of " + selected + " exceeds the batch capacity");
    }
    if (boundPositions.length < bound.capacity()) {
      boundPositions = new int[bound.capacity()];
      boundOffsets = new long[bound.capacity()];
      servedParents = new int[bound.capacity()];
      prefixOffsets = new long[bound.capacity() + 1];
    }
    VectorView ids = bound.view();
    int positionLimit = bound.capacity() - ids.base();
    int captured = 0;
    boundCursor.reset(selection);
    for (int position = boundCursor.next(); position >= 0; position = boundCursor.next()) {
      captured = capture(bound, ids, position, positionLimit, skipUnmatched, captured);
    }
    finishCapture(captured);
  }

  @Override
  public boolean capturesPositionRuns() {
    return true;
  }

  @Override
  public void init(ValueVector bound, int[] positions, int count) {
    requireOpen();
    if (bound.layout().form() != VectorLayout.Form.INTERNAL_ID) {
      throw new FormatException(table.tableName() + ": bound vector is not an internal-ID column");
    }
    if (count < 0 || count > bound.capacity()) {
      throw new FormatException(
          table.tableName() + ": bound run of " + count + " exceeds the batch capacity");
    }
    parentDomain = bound.state().selection().domainCount();
    if (boundPositions.length < bound.capacity()) {
      boundPositions = new int[bound.capacity()];
      boundOffsets = new long[bound.capacity()];
      servedParents = new int[bound.capacity()];
      prefixOffsets = new long[bound.capacity() + 1];
    }
    VectorView ids = bound.view();
    int positionLimit = bound.capacity() - ids.base();
    int captured = 0;
    for (int i = 0; i < count; i++) {
      captured = capture(bound, ids, positions[i], positionLimit, true, captured);
    }
    finishCapture(captured);
  }

  private int capture(
      ValueVector bound,
      VectorView ids,
      int position,
      int positionLimit,
      boolean skipUnmatched,
      int captured) {
    if (position >= positionLimit) {
      throw new IndexOutOfBoundsException(
          table.tableName()
              + ": bound selection position "
              + position
              + " is outside the bound vector's "
              + positionLimit
              + " rows");
    }
    if (skipUnmatched && bound.mayHaveNulls() && bound.isNull(position)) {
      return captured;
    }
    long tableId = ids.tableIdAt(position);
    long offset = ids.offsetAt(position);
    if (skipUnmatched && tableId != adjacency.boundTableId) {
      return captured;
    }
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
    return captured + 1;
  }

  private void finishCapture(int captured) {
    boundOrder.sort(boundOffsets, boundPositions, captured);
    boundCount = captured;
    parentCursor = 0;
    resumeRow = -1;
    rangedParent = false;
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
    batchCapacity = output.capacity();
    if (keptScratch.length < batchCapacity) {
      keptScratch = new int[batchCapacity];
      edgeScratch = new int[batchCapacity];
      rowScratch = new long[batchCapacity];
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
    while (rowFilter != null && childCount > 0 && rowFilter.active()) {
      applyRowFilter(output);
      if (childCount > 0 || parentCursor >= boundCount) {
        break;
      }
      servedCount = 0;
      prefixOffsets[0] = 0;
      output.reset(0);
      expand(output);
    }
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
    VectorView neighbors = output.vector(neighborSlot).openWriteView(0, batchCapacity);
    long batchGroup = -1;
    while (parentCursor < boundCount && childCount < batchCapacity) {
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
      if (listSlices > 1) {
        int slices = RelTableScan.listSlices(length, listSlices, listSliceRows);
        long from = listSlice >= slices ? length : length * listSlice / slices;
        long to = listSlice + 1 >= slices ? length : length * (listSlice + 1) / slices;
        start += from;
        length = to - from;
      }
      if (resumeRow < 0) {
        if (length == 0 || (window != null && beginRange(boundOffset, start, length) == 0)) {
          parentCursor++;
          continue;
        }
        resumeRow = start;
      }
      int before = childCount;
      boolean listDone;
      if (rangedParent) {
        listDone = expandRange(neighbors);
      } else {
        long listEnd = start + length;
        while (resumeRow < listEnd && childCount < batchCapacity) {
          int take = (int) Math.min(listEnd - resumeRow, batchCapacity - childCount);
          expandRun(neighbors, resumeRow, take);
          resumeRow += take;
        }
        listDone = resumeRow >= listEnd;
      }
      if (childCount > before) {
        metrics.recordParentsServed(1);
        servedParents[servedCount++] = boundPositions[parentCursor];
        prefixOffsets[servedCount] = childCount;
      }
      if (!listDone) {
        break;
      }
      parentCursor++;
      resumeRow = -1;
      rangedParent = false;
    }
  }

  /** {@code RelTableScanState.beginRange} over the heap CSR. */
  private int beginRange(long node, long start, long length) {
    int inRange = window.beginNode(node, metrics);
    if (inRange <= 0) {
      return inRange;
    }
    long[] positions = window.positions();
    if (positions[0] < start || positions[inRange - 1] >= start + length) {
      throw new FormatException(
          table.tableName()
              + ": temporal adjacency positions of bound node "
              + node
              + " leave its CSR list");
    }
    rangedParent = true;
    rangeCursor = 0;
    rangeCount = inRange;
    return inRange;
  }

  @Override
  public void sliceLists(int slice, int maxSlices, long sliceRows) {
    if (maxSlices < 1 || slice < 0 || slice >= maxSlices || sliceRows <= 0) {
      throw new IllegalArgumentException(
          "list slice " + slice + " of at most " + maxSlices + " by " + sliceRows + " rows");
    }
    if (window != null && maxSlices > 1) {
      throw new IllegalStateException(
          table.tableName() + ": a scan through a temporal adjacency window is never sliced");
    }
    listSlice = slice;
    listSlices = maxSlices;
    listSliceRows = sliceRows;
  }

  @Override
  public void degrees(long start, int count, java.lang.foreign.MemorySegment out) {
    if (count < 0 || start < 0 || start + count > adjacency.boundRows) {
      throw new FormatException(
          "degree range [" + start + ", " + (start + count) + ") leaves the bound table");
    }
    boolean masked = mask != null && mask.isEnabled();
    for (int i = 0; i < count; i++) {
      long node = start + i;
      long degree = 0;
      for (long row = adjacency.listStart[(int) node];
          row < adjacency.listStart[(int) node + 1];
          row++) {
        if (!table.isDeleted(adjacency.edges[(int) row])
            && (!masked || mask.isMasked(adjacency.neighbors[(int) row]))) {
          degree++;
        }
      }
      out.setAtIndex(
          io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts.LE_LONG, i, degree);
    }
  }

  @Override
  public long count(long start, long endExclusive) {
    if (start < 0 || endExclusive < start || endExclusive > adjacency.boundRows) {
      throw new FormatException(
          "count range [" + start + ", " + endExclusive + ") leaves the bound table");
    }
    boolean masked = mask != null && mask.isEnabled();
    long total = 0;
    for (long row = adjacency.listStart[(int) start];
        row < adjacency.listStart[(int) endExclusive];
        row++) {
      if (!table.isDeleted(adjacency.edges[(int) row])
          && (!masked || mask.isMasked(adjacency.neighbors[(int) row]))) {
        total++;
      }
    }
    return total;
  }

  /** {@code RelTableScanState.expandRange} over the heap CSR. */
  private boolean expandRange(VectorView neighbors) {
    long[] positions = window.positions();
    int cursor = rangeCursor;
    while (cursor < rangeCount && childCount < batchCapacity) {
      long first = positions[cursor];
      int room = Math.min(batchCapacity - childCount, rangeCount - cursor);
      int run = 1;
      while (run < room && positions[cursor + run] == first + run) {
        run++;
      }
      expandRun(neighbors, first, run);
      cursor += run;
    }
    rangeCursor = cursor;
    return cursor >= rangeCount;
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
      rowScratch[kept] = row;
      edgeScratch[kept++] = edge;
    }
    childCount = kept;
  }

  /**
   * The row filter's stages over the batch's children: each stage writes the slots it reads at the
   * current children, evaluates, and keeps the passing children with their neighbor IDs; parents
   * left without children are no longer served. {@link #decodeBatch} then writes every slot at the
   * survivors.
   */
  private void applyRowFilter(DataChunk output) {
    int count = childCount;
    for (int position = 0; position < rowFilter.stages() && count > 0; position++) {
      int stage = rowFilter.stageAt(position);
      for (int slot = 0; slot < projection.length; slot++) {
        if (slot != neighborSlot && rowFilter.reads(stage, slot)) {
          output.vector(slot).resetForBatch(0);
          writeSlot(output, slot, count);
          output.vector(slot).setBaseAndCount(0, count);
        }
      }
      output.selectAll(count);
      int passing;
      if (rowFilter.readsParents(stage)) {
        stageParents.fill(count, null, servedCount, servedParents, prefixOffsets);
        passing = rowFilter.filter(stage, output, count, keptScratch, stageParents);
      } else {
        passing = rowFilter.filter(stage, output, count, keptScratch);
      }
      if (passing < 0 || passing > count) {
        throw new IllegalStateException(
            "scan predicates kept " + passing + " of " + count + " rows");
      }
      if (passing == count) {
        continue;
      }
      VectorView neighbors = output.vector(neighborSlot).openWriteView(0, count);
      int next = 0;
      int served = 0;
      for (int parent = 0; parent < servedCount; parent++) {
        long end = prefixOffsets[parent + 1];
        int first = next;
        while (next < passing && keptScratch[next] < end) {
          int row = keptScratch[next];
          edgeScratch[next] = edgeScratch[row];
          rowScratch[next] = rowScratch[row];
          neighbors.setId(next, neighbors.tableIdAt(row), neighbors.offsetAt(row));
          next++;
        }
        if (next > first) {
          servedParents[served] = servedParents[parent];
          prefixOffsets[served + 1] = next;
          served++;
        }
      }
      servedCount = served;
      count = passing;
    }
    metrics.recordRowsDroppedByPredicates(childCount - count);
    childCount = count;
  }

  private void decodeBatch(DataChunk output) {
    for (int slot = 0; slot < projection.length; slot++) {
      if (slot == neighborSlot) {
        continue;
      }
      if (rowFilter != null && rowFilter.reads(slot)) {
        output.vector(slot).resetForBatch(0);
      }
      writeSlot(output, slot, childCount);
    }
  }

  /** Writes slot {@code slot} of children {@code [0, count)} from their edges. */
  private void writeSlot(DataChunk output, int slot, int count) {
    ValueVector vector = output.vector(slot);
    if (projection[slot] == 1) {
      VectorView ids = vector.openWriteView(0, count);
      long relTableId = table.relTableId();
      for (int i = 0; i < count; i++) {
        ids.setId(i, relTableId, edgeScratch[i]);
      }
    } else if (projection[slot] == RelTableSource.ABSENT_COLUMN_ID) {
      StructColumn.nullRows(vector, 0, count);
    } else {
      table.column(projection[slot]).write(vector, edgeScratch, count);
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
