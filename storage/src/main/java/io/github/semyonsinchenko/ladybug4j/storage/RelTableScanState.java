package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.memory.CopyReason;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.support.StateOwnership;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.PackedSliceWriter;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionCursor;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.HeapScratch;
import io.github.semyonsinchenko.ladybug4j.storage.model.BoundCapture;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanMetrics;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanRowFilter;
import io.github.semyonsinchenko.ladybug4j.storage.model.ServedParentRuns;
import io.github.semyonsinchenko.ladybug4j.storage.model.StringRangePredicate;
import io.github.semyonsinchenko.ladybug4j.storage.spi.RelTableScan;
import io.github.semyonsinchenko.ladybug4j.storage.spi.RelTableSource;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.List;

/**
 * The reusable worker-local scan state of one relationship table: a captured bound internal-ID
 * batch sorted by node offset, CSR headers decoded once per batch for the batch's bound parents,
 * packed one-hop expansion into at most the output chunk's capacity of children (the execution's
 * vector capacity, native {@code DEFAULT_VECTOR_CAPACITY}) whose neighbor IDs are decoded once
 * straight into the output, and exact degree and range-count helpers over the same page pins and
 * scratch.
 *
 * <p>The state publishes the served parent positions in serving (ascending node-offset) order and a
 * monotonic prefix-offset array whose terminal entry is the batch child count, then installs the
 * owned {@link PackedChildSlices} descriptor on the output chunk state. A single served parent is
 * reported as one {@code {0, childCount}} slice.
 *
 * <p>Lifetime: one scan, one worker ({@code WORKER_LOCAL}); the state borrows its database's {@link
 * BufferManager} and owns its page pins and decode scratch, released by {@link #close()}. Every
 * batch and helper call returns its shared page pins before it returns. Header columns and
 * projected columns are reopened per CSR group; degree and count helpers open only the header
 * columns (plus the neighbor column under a mask). A failed batch leaves the cursor unusable, so
 * {@link #next(DataChunk)} refuses until the next {@link #init(ValueVector)}. The packed descriptor
 * is batch-local and released by the output chunk reset.
 */
public final class RelTableScanState implements RelTableScan {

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
              + "neighbor semi mask, batch-decoded CSR headers (dense windows or sparse entries), "
              + "neighbor IDs decoded once into the output, shared page-cache pins, and "
              + "reusable exact degree/count helpers that read only header pages when no row is "
              + "hidden and no mask applies");

  /**
   * The nodes of one CSR header decode window and the rows of one count decode window, in decode
   * scratch: a storage decode window, independent of the vector capacity that bounds a batch.
   */
  private static final int DECODE_WINDOW = 2048;

  /**
   * Bound parents of one group are decoded as a contiguous header window when their node-offset
   * span is at most this many times their count; sparser batches decode each parent's entries.
   */
  private static final int DENSE_SPAN_FACTOR = 4;

  /**
   * The documented heap allowance of opening one column of a newly entered CSR group: the column,
   * segment, and codec shells resolved from metadata. A batch or helper call that enters a group
   * other than the cached one pays this once per opened column, independent of its row or child
   * count. Allocation-budget tests assert against it; it is not a runtime limit.
   */
  static final long COLUMN_OPEN_BUDGET_BYTES = 512;

  /** The group-switch allowance of opening {@code columns} columns of a new group. */
  static long groupOpenBudgetBytes(int columns) {
    return COLUMN_OPEN_BUDGET_BYTES * columns;
  }

  private final RelTable table;
  private final RelTableData data;
  private final int[] projection;
  private final SemiMask mask;
  private final long boundRowCount;
  private final long neighborRowCount;
  private final long nextRelOffset;
  private final int neighborSlot;
  private final MemoryScope scope;
  private final PagePins frames;
  private final DecodeScratch scratch;
  private int parentDomain;
  private final ScanMetrics metrics = new ScanMetrics();

  private final SelectionCursor boundCursor = new SelectionCursor();
  // Heap scratch starts empty and grows through HeapScratch: bound-indexed arrays at init, at most
  // to the bound vector's capacity (plus one for prefixOffsets), and rowScratch when a header
  // window is decoded, at most to the batch capacity.
  private int[] boundPositions = HeapScratch.emptyInts();
  private long[] boundOffsets = HeapScratch.emptyLongs();
  private final BoundOffsetOrder boundOrder = new BoundOffsetOrder();
  private int boundCount;
  private int parentCursor;
  private long resumeRow = -1;
  // The list slice of every bound node's list (RelTableScan.sliceLists): of a list of d rows cut
  // into n = listSlices(d, listSlices, listSliceRows) slices, positions [d * listSlice / n,
  // d * (listSlice + 1) / n), none when listSlice >= n; listSlices == 1 keeps whole lists.
  private int listSlice;
  private int listSlices = 1;
  private long listSliceRows = Long.MAX_VALUE;

  private int[] servedParents = HeapScratch.emptyInts();
  private long[] prefixOffsets = new long[1];
  private int servedCount;
  private int childCount;
  private boolean initialized;
  private boolean failed;
  private boolean closed;

  private long[] rowScratch = HeapScratch.emptyLongs();

  // Scan predicates over projected relationship properties, or null; the kept-row
  // scratch holds the indices of the batch rows that pass.
  private final ScanRowFilter rowFilter;
  // The optional temporal adjacency window, or null; while a ranged parent is served,
  // its in-range positions are the window's positions [rangeCursor, rangeCount).
  private final TemporalAdjacencyWindow window;
  private boolean rangedParent;
  // Whether scan predicates run before the neighbor IDs are decoded: a row filter none of whose
  // stages reads the neighbor slot. In a batch whose group keeps every row (no row versions, no
  // neighbor mask), the expansion then records only data rows, and the neighbor IDs of the rows
  // the predicates keep decode afterwards, so dropped rows never decode their neighbor.
  private final boolean defersNeighbors;
  private boolean batchDefersNeighbors;
  private int rangeCursor;
  private int rangeCount;
  private int[] keptScratch;
  // A staged pass's surviving data rows, their batch row indices, and the slots holding them.
  private long[] stageRows;
  private int[] stageOrigins;
  // The stage rows grouped by served parent, for a stage that reads the bound side.
  private final ServedParentRuns stageParents = new ServedParentRuns();
  // The children of one batch: the capacity of the output chunk of the batch in flight.
  private int batchCapacity;
  private final boolean[] currentSlots;
  // Whether the read slots already hold the batch's final rows (every row passed).

  // Decoded list windows of the bound parents [headerFrom, headerTo) of headerGroup.
  private long[] parentStart = HeapScratch.emptyLongs();
  private long[] parentLength = HeapScratch.emptyLongs();
  private CsrGroup headerGroup;

  /**
   * The bound batches one expansion window may span: the pins of a window stay held across
   * consecutive bound batches of one CSR node group, so consecutive bound nodes reuse their pages
   * without another shared pin.
   */
  static final int WINDOW_BATCHES = 64;

  // The CSR node group of the open expansion window, or -1, and its batches so far.
  private long windowNodeGroup = -1;
  private int windowBatches;
  private int headerFrom;
  private int headerTo;

  // Raw CSR headers of the nodes [nodeWindowFirst, nodeWindowFirst + nodeWindowCount) of
  // nodeWindowGroup, kept across bound batches: a flat extend serves
  // one bound node per batch, usually in ascending offset order, so one decoded window serves the
  // following nodes. nodeWindowEnds[k] is the end of node nodeWindowFirst + k - 1 (the start of
  // node nodeWindowFirst + k). Entries are validated when a node is served, as before, so a
  // corrupt header of a node the query never serves still fails nothing.
  static final int NODE_WINDOW_MIN = 2;
  private static final int NODE_WINDOW_MAX = 256;
  private final long[] nodeWindowEnds = new long[NODE_WINDOW_MAX + 1];
  private final long[] nodeWindowLengths = new long[NODE_WINDOW_MAX];
  private CsrGroup nodeWindowGroup;
  private int nodeWindowFirst;
  private int nodeWindowCount;
  private int nodeWindowSize = NODE_WINDOW_MIN;

  // Header columns of headerColumnsGroup and projected columns of columnsGroup. Each group field is
  // set only after its columns opened and validated, so a failed open is never treated as cached.
  private CsrGroup headerColumnsGroup;
  private int headerCount;
  private Column offsetColumn;
  private Column lengthColumn;
  private CsrGroup columnsGroup;
  private final Column[] columns;
  private CsrGroup countNeighborGroup;
  private Column countNeighborColumn;

  RelTableScanState(
      RelTable table,
      RelTableData data,
      int[] projection,
      SemiMask mask,
      ScanRowFilter rowFilter,
      TemporalAdjacencyWindow window,
      BufferManager cache,
      long boundRowCount,
      long neighborRowCount,
      long nextRelOffset,
      MemoryGovernor governor,
      MemoryScope scope) {
    if (governor == null || scope == null) {
      throw new IllegalArgumentException("governor and scope");
    }
    this.table = table;
    this.data = data;
    this.projection = projection.clone();
    this.mask = mask;
    this.rowFilter = rowFilter;
    this.window = window;
    this.keptScratch = HeapScratch.emptyInts();
    this.stageRows = HeapScratch.emptyLongs();
    this.stageOrigins = HeapScratch.emptyInts();
    this.currentSlots = new boolean[projection.length];
    this.boundRowCount = boundRowCount;
    this.neighborRowCount = neighborRowCount;
    this.nextRelOffset = nextRelOffset;
    this.scope = scope;
    this.columns = new Column[projection.length];
    int slot = -1;
    int streams = 2;
    List<VectorLayout> layouts = table.scanVectorLayouts(projection);
    for (int i = 0; i < projection.length; i++) {
      if (projection[i] == 0) {
        slot = i;
      }
      streams += layouts.get(i) == null ? 0 : NodeGroupScanState.streams(layouts.get(i));
    }
    this.neighborSlot = slot;
    this.defersNeighbors = slot >= 0 && rowFilter != null && readsNoSlot(rowFilter, slot);
    int capacity = Math.max(PagePins.DEFAULT_CAPACITY, 4 * streams);
    this.frames = new PagePins(cache, capacity, metrics);
    try {
      this.scratch = new DecodeScratch(governor, scope);
    } catch (RuntimeException | Error failure) {
      frames.close();
      throw failure;
    }
  }

  private static boolean readsNoSlot(ScanRowFilter rowFilter, int slot) {
    for (int stage = 0; stage < rowFilter.stages(); stage++) {
      if (rowFilter.reads(stage, slot)) {
        return false;
      }
    }
    return true;
  }

  /**
   * The execution vector layout per output slot, for building output chunks: internal IDs for the
   * neighbor ({@code NBR_ID}, column 0) and relationship ({@code _ID}, column 1) columns, and the
   * stored layout of each projected property.
   */
  public List<VectorLayout> vectorLayouts() {
    return table.scanVectorLayouts(projection);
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

  /** The monotonic prefix offsets of the last batch, terminal entry included. */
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

  /** The page pins of this scan, for accounting and tests. */
  PagePins frames() {
    return frames;
  }

  /**
   * The current lengths of the heap scratch arrays, for tests: bound positions, bound offsets,
   * served parents, prefix offsets, row scratch, parent starts, and parent lengths.
   */
  int[] scratchLengths() {
    return new int[] {
      boundPositions.length,
      boundOffsets.length,
      servedParents.length,
      prefixOffsets.length,
      rowScratch.length,
      parentStart.length,
      parentLength.length
    };
  }

  /**
   * Grows every bound-indexed scratch array to serve a bound batch of {@code selected} parents of a
   * bound vector of {@code capacity} rows.
   */
  private void ensureBoundScratch(int selected, int capacity) {
    boundPositions = HeapScratch.ensure(boundPositions, selected, capacity);
    boundOffsets = HeapScratch.ensure(boundOffsets, selected, capacity);
    servedParents = HeapScratch.ensure(servedParents, selected, capacity);
    prefixOffsets = HeapScratch.ensure(prefixOffsets, selected + 1, capacity + 1);
    parentStart = HeapScratch.ensure(parentStart, selected, capacity);
    parentLength = HeapScratch.ensure(parentLength, selected, capacity);
  }

  /**
   * Grows the row scratch to the children the decoded window {@code [0, parents)} can serve in one
   * batch: its summed list lengths, capped at the batch capacity. Every batch served from the
   * window stays within that bound, so expansion never grows scratch per parent or per child.
   */
  private void ensureRowScratch(int parents) {
    long children = 0;
    for (int i = 0; i < parents && children < batchCapacity; i++) {
      children += Math.min(parentLength[i], batchCapacity);
    }
    rowScratch =
        HeapScratch.ensure(rowScratch, (int) Math.min(children, batchCapacity), batchCapacity);
  }

  /**
   * Captures one bound batch (a Vector of internal IDs plus its shared selection). The bound table
   * must be this direction's bound node table, every offset must be in range, and duplicate bound
   * positions are preserved.
   */
  public void init(ValueVector bound) {
    init(bound, BoundCapture.STRICT);
  }

  /**
   * Captures one bound batch; with {@link BoundCapture#MATCHING_NON_NULL}, null bound IDs and IDs
   * of other node tables are skipped instead of rejected.
   */
  @Override
  public void init(ValueVector bound, BoundCapture capture) {
    boolean skipUnmatched =
        switch (capture) {
          case STRICT -> false;
          case MATCHING_NON_NULL -> true;
        };
    requireOpen();
    try {
      SelectionVector selection =
          beginCapture(bound, (int) bound.state().selection().selectedCount());
      long boundTableId = data.boundTableId();
      VectorView ids = bound.view();
      // A flat bound chunk may select a position past the vector's published row count, so the
      // bound is the vector's buffer rather than its window.
      int positionLimit = bound.capacity() - ids.base();
      int captured = 0;
      if (selection.selectedCount() == 1) {
        // A flat bound batch: its one position needs no cursor.
        captured =
            captureBound(
                bound,
                ids,
                selection.lastPosition(),
                positionLimit,
                skipUnmatched,
                boundTableId,
                0);
      } else {
        boundCursor.reset(selection);
        for (int position = boundCursor.next(); position >= 0; position = boundCursor.next()) {
          captured =
              captureBound(
                  bound, ids, position, positionLimit, skipUnmatched, boundTableId, captured);
        }
      }
      finishCapture(captured);
    } catch (RuntimeException | Error failure) {
      endExpansionWindow();
      throw failure;
    }
    continueOrEndWindow();
  }

  @Override
  public boolean capturesPositionRuns() {
    return true;
  }

  @Override
  public void init(ValueVector bound, int[] positions, int count) {
    requireOpen();
    try {
      beginCapture(bound, count);
      long boundTableId = data.boundTableId();
      VectorView ids = bound.view();
      int positionLimit = bound.capacity() - ids.base();
      int captured = 0;
      for (int i = 0; i < count; i++) {
        captured =
            captureBound(bound, ids, positions[i], positionLimit, true, boundTableId, captured);
      }
      finishCapture(captured);
    } catch (RuntimeException | Error failure) {
      endExpansionWindow();
      throw failure;
    }
    continueOrEndWindow();
  }

  /**
   * Checks the bound vector and a capture of {@code selected} parents, records the parent domain
   * and grows the bound scratch; returns the bound selection.
   */
  private SelectionVector beginCapture(ValueVector bound, int selected) {
    if (bound.layout().form()
        != io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout.Form.INTERNAL_ID) {
      throw new FormatException(table.tableName() + ": bound vector is not an internal-ID column");
    }
    SelectionVector selection = bound.state().selection();
    parentDomain = selection.domainCount();
    if (selected < 0 || selected > bound.capacity()) {
      throw new FormatException(
          table.tableName() + ": bound selection of " + selected + " exceeds the batch capacity");
    }
    ensureBoundScratch(selected, bound.capacity());
    return selection;
  }

  /** Orders the {@code captured} parents by offset and resets the expansion cursor. */
  private void finishCapture(int captured) {
    boundOrder.sort(boundOffsets, boundPositions, captured);
    boundCount = captured;
    parentCursor = 0;
    resumeRow = -1;
    rangedParent = false;
    headerGroup = null;
    failed = false;
    initialized = true;
  }

  /** A bound batch inside the open window's CSR node group continues the window. */
  private void continueOrEndWindow() {
    long group = boundCount == 0 ? -1 : boundOffsets[0] / NativeFormat.NODE_GROUP_SIZE;
    if (group < 0
        || group != boundOffsets[boundCount - 1] / NativeFormat.NODE_GROUP_SIZE
        || group != windowNodeGroup) {
      endExpansionWindow();
      windowNodeGroup = group;
    }
  }

  /**
   * Captures bound {@code position} into slot {@code captured} unless it is skipped; returns the
   * new captured count.
   */
  private int captureBound(
      ValueVector bound,
      VectorView ids,
      int position,
      int positionLimit,
      boolean skipUnmatched,
      long boundTableId,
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
    if (skipUnmatched && tableId != boundTableId) {
      return captured;
    }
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
    return captured + 1;
  }

  /** Returns every pin of the expansion window and closes it. */
  private void endExpansionWindow() {
    frames.endWindow();
    windowNodeGroup = -1;
    windowBatches = 0;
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
    if (failed) {
      throw new IllegalStateException(
          table.tableName() + ": a previous batch failed; call init(bound) before next(output)");
    }
    requireOpenScope();
    if (output.isClosed()) {
      throw new IllegalStateException(table.tableName() + ": output chunk is closed");
    }
    if (Thread.currentThread().isInterrupted()) {
      throw ScanCancellation.interrupted(
          table.tableName() + ": CSR scan interrupted before a batch");
    }
    batchCapacity = output.capacity();
    if (rowFilter != null && keptScratch.length < batchCapacity) {
      // Once per scan and capacity: a steady state reuses the filter scratch.
      keptScratch = new int[batchCapacity];
      stageRows = new long[batchCapacity];
      stageOrigins = new int[batchCapacity];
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
    if (parentCursor >= boundCount) {
      // Exhausted: the last published batch stays observable, as before this call.
      return -1;
    }
    childCount = 0;
    servedCount = 0;
    prefixOffsets[0] = 0;
    output.reset(0);
    java.util.Arrays.fill(currentSlots, false);
    try {
      expand(output);
      // Scan predicates may drop every row of a batch while parents remain; expand again then.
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
      if (batchDefersNeighbors) {
        decodeDeferredNeighbors(output);
      }
      if (childCount == 0 && parentCursor >= boundCount) {
        return -1;
      }
      requireOpenScope();
      if (Thread.currentThread().isInterrupted()) {
        throw ScanCancellation.interrupted(
            table.tableName() + ": CSR scan interrupted before publishing " + childCount + " rows");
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
    } catch (RuntimeException | Error failure) {
      // No partial batch is observable: rows were written only after the reset, so a failed
      // decode or descriptor publication returns the chunk to an empty published state. The
      // cursor may already have advanced past parents of the failed batch, so it is not resumable.
      failed = true;
      headerGroup = null;
      output.reset(0);
      endExpansionWindow();
      throw failure;
    }
    if (++windowBatches >= WINDOW_BATCHES) {
      endExpansionWindow();
    }
    metrics.recordChildrenEmitted(childCount);
    metrics.recordMorselEmitted();
    return childCount;
  }

  /**
   * Serves parents from the cursor until the batch is full, the bound batch is exhausted, or the
   * next parent belongs to another CSR group. Each served list run decodes its neighbor IDs once,
   * straight into the output neighbor vector, and keeps the visible (and masked) rows.
   */
  private void expand(DataChunk output) {
    VectorView neighbors = output.vector(neighborSlot).openWriteView(0, batchCapacity);
    CsrGroup batchGroup = null;
    while (parentCursor < boundCount && childCount < batchCapacity) {
      long boundOffset = boundOffsets[parentCursor];
      CsrGroup group = data.groupFor(boundOffset);
      if (group == null || group.isEmpty()) {
        parentCursor++;
        resumeRow = -1;
        continue;
      }
      // Native scans one CSR node group at a time: a batch never mixes rows decoded through two
      // different groups' column sets. The cursor stays on the first parent of the next group.
      if (childCount == 0) {
        batchGroup = group;
        batchDefersNeighbors = defersNeighbors && rowFilter.active() && keepsEveryRow(group);
      } else if (group != batchGroup) {
        break;
      }
      openHeaderColumns(group);
      openColumns(group);
      if (headerGroup != group || parentCursor < headerFrom || parentCursor >= headerTo) {
        decodeHeaders(group, parentCursor);
      }
      long start = parentStart[parentCursor - headerFrom];
      long length = parentLength[parentCursor - headerFrom];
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
        listDone = expandRange(group, neighbors);
      } else {
        long listEnd = start + length;
        if (resumeRow == start && listSlices == 1 && keepsEveryRow(group)) {
          int last = adjacentParents(start, listEnd);
          if (last > parentCursor) {
            expandAdjacent(group, neighbors, start, last);
            continue;
          }
        }
        while (resumeRow < listEnd && childCount < batchCapacity) {
          int take = (int) Math.min(listEnd - resumeRow, batchCapacity - childCount);
          expandRun(group, neighbors, resumeRow, take);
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

  /**
   * Begins bound node {@code node}, whose CSR list is {@code [start, start + length)}, through the
   * temporal adjacency window: {@code -1} when the node reads its whole list, {@code 0} when no
   * committed edge lies in the window, else the number of in-range positions, which the node then
   * serves in ascending order through {@link #expandRange}. Positions outside the node's list fail
   * as a native-format error before any is read: the structure does not match this file.
   */
  private int beginRange(long node, long start, long length) {
    int inRange = window.beginNode(node, metrics);
    if (inRange <= 0) {
      return inRange;
    }
    long[] positions = window.positions();
    if (positions[0] < start || positions[inRange - 1] >= start + length) {
      throw new FormatException(
          table.tableName()
              + " "
              + data.direction().lowerName()
              + ": temporal adjacency positions ["
              + positions[0]
              + ", "
              + positions[inRange - 1]
              + "] of bound node "
              + node
              + " leave its CSR list ["
              + start
              + ", "
              + (start + length)
              + ")");
    }
    rangedParent = true;
    rangeCursor = 0;
    rangeCount = inRange;
    return inRange;
  }

  /**
   * Serves the in-range positions of the current ranged parent from the cursor until the batch is
   * full: each maximal run of consecutive positions is one {@link #expandRun}, so visibility, the
   * neighbor mask and the neighbor decode are the plain expansion's. Returns whether the parent is
   * done.
   */
  private boolean expandRange(CsrGroup group, VectorView neighbors) {
    final long[] positions = window.positions();
    final int count = rangeCount;
    int cursor = rangeCursor;
    while (cursor < count && childCount < batchCapacity) {
      long first = positions[cursor];
      int room = Math.min(batchCapacity - childCount, count - cursor);
      int run = 1;
      while (run < room && positions[cursor + run] == first + run) {
        run++;
      }
      expandRun(group, neighbors, first, run);
      cursor += run;
    }
    rangeCursor = cursor;
    return cursor >= count;
  }

  /**
   * Whether every decoded row of {@code group} is emitted: no row versions and no neighbor mask.
   */
  private boolean keepsEveryRow(CsrGroup group) {
    return !group.visibility().tracksAnyRow() && (mask == null || !mask.isEnabled());
  }

  /**
   * The last parent from the cursor, whose list is {@code [start, listEnd)}, up to which the
   * following parents of the header window have lists that each start where the previous one ends
   * and that fit the batch together; the cursor itself when none does.
   */
  private int adjacentParents(long start, long listEnd) {
    long room = batchCapacity - childCount;
    long end = listEnd;
    int last = parentCursor;
    while (last + 1 < headerTo) {
      int next = last + 1 - headerFrom;
      if (parentStart[next] != end || end + parentLength[next] - start > room) {
        break;
      }
      end += parentLength[next];
      last++;
    }
    return end - start > room ? parentCursor : last;
  }

  /**
   * Serves the parents from the cursor through {@code last}, whose lists are adjacent from data row
   * {@code start} and all fit the batch, with one neighbor run: in CSR groups built by a bulk copy
   * consecutive lists have no gap, so a window of short lists decodes as one codec run instead of
   * one per list. Every row is kept, so each parent's prefix offset follows from its length.
   */
  private void expandAdjacent(CsrGroup group, VectorView neighbors, long start, int last) {
    long end = parentStart[last - headerFrom] + parentLength[last - headerFrom];
    int first = childCount;
    expandRun(group, neighbors, start, (int) (end - start));
    long child = first;
    for (int parent = parentCursor; parent <= last; parent++) {
      long length = parentLength[parent - headerFrom];
      if (length > 0) {
        child += length;
        metrics.recordParentsServed(1);
        servedParents[servedCount++] = boundPositions[parent];
        prefixOffsets[servedCount] = child;
      }
    }
    parentCursor = last + 1;
    resumeRow = -1;
  }

  /**
   * Decodes the neighbor offsets of data rows {@code [row0, row0 + take)} once, directly into the
   * output neighbor vector at the child cursor, validates them, and keeps the visible and masked
   * rows by in-place forward compaction of the just-written run (the defined packed-children
   * semantics of visibility and neighbor masks, not a selection compaction).
   */
  private void expandRun(CsrGroup group, VectorView neighbors, long row0, int take) {
    if (batchDefersNeighbors) {
      final long[] rows = rowScratch;
      final int first = childCount;
      for (int i = 0; i < take; i++) {
        rows[first + i] = row0 + i;
      }
      childCount = first + take;
      return;
    }
    Column neighbor = columns[neighborSlot];
    MemorySegment offsets = neighbors.idOffsets();
    MemorySegment tableIds = neighbors.tableIds();
    long base = neighbors.base();
    long runStart = (base + childCount) << 3;
    neighbor.decodeValuesInto(row0, take, offsets, runStart, 8);
    CommittedVisibility visibility = group.visibility();
    boolean tracksRows = visibility.tracksAnyRow();
    boolean masked = mask != null && mask.isEnabled();
    long neighborTableId = data.neighborTableId();
    if (!tracksRows && !masked) {
      // Every row is kept, so the decoded offsets already sit where they are published: one pass
      // validates them, writes the table IDs and records the rows.
      final long rowLimit = neighborRowCount;
      final long[] rows = rowScratch;
      final int first = childCount;
      for (int i = 0; i < take; i++) {
        long at = runStart + ((long) i << 3);
        long neighborOffset = offsets.get(NativeLayouts.LE_LONG, at);
        if (neighborOffset < 0 || neighborOffset >= rowLimit) {
          throw neighborOutOfRange(group, row0 + i, neighborOffset);
        }
        tableIds.set(NativeLayouts.LE_LONG, at, neighborTableId);
        rows[first + i] = row0 + i;
      }
      childCount = first + take;
      return;
    }
    for (int i = 0; i < take; i++) {
      long neighborOffset = offsets.get(NativeLayouts.LE_LONG, runStart + ((long) i << 3));
      if (neighborOffset < 0 || neighborOffset >= neighborRowCount) {
        throw neighborOutOfRange(group, row0 + i, neighborOffset);
      }
    }
    int kept = childCount;
    for (int i = 0; i < take; i++) {
      long row = row0 + i;
      if (tracksRows && !visibility.isVisible(row)) {
        metrics.recordRowsDroppedByVisibility(1);
        continue;
      }
      long neighborOffset = offsets.get(NativeLayouts.LE_LONG, runStart + ((long) i << 3));
      if (masked && !mask.isMasked(neighborOffset)) {
        metrics.recordRowsDroppedByNeighborMask(1);
        continue;
      }
      long at = (base + kept) << 3;
      offsets.set(NativeLayouts.LE_LONG, at, neighborOffset);
      tableIds.set(NativeLayouts.LE_LONG, at, neighborTableId);
      rowScratch[kept++] = row;
    }
    childCount = kept;
  }

  private FormatException neighborOutOfRange(CsrGroup group, long row, long neighborOffset) {
    return new FormatException(
        group.columnSourceLocation(0)
            + ": "
            + table.tableName()
            + " "
            + data.direction().lowerName()
            + " group "
            + group.groupIndex()
            + " data row "
            + row
            + ": neighbor offset "
            + neighborOffset
            + " leaves the neighbor table's "
            + neighborRowCount
            + " rows");
  }

  /**
   * Decodes the list windows of the bound parents from {@code from} that share {@code group}, at
   * most one batch of parents, and validates every window before any child of the batch is
   * published. A dense parent span decodes contiguous header windows; a sparse one decodes only the
   * parents' own entries, whose pages the shared page cache keeps resident.
   */
  private void decodeHeaders(CsrGroup group, int from) {
    long groupIndex = boundOffsets[from] / NativeFormat.NODE_GROUP_SIZE;
    int to = from + 1;
    while (to < boundCount
        && to - from < batchCapacity
        && boundOffsets[to] / NativeFormat.NODE_GROUP_SIZE == groupIndex) {
      to++;
    }
    // The cached window is published only after every entry validated.
    headerGroup = null;
    if (to - from == 1) {
      singleHeader(group, from);
      ensureRowScratch(1);
      headerGroup = group;
      headerFrom = from;
      headerTo = to;
      return;
    }
    int firstNode = nodeInGroup(from);
    int lastHeader = Math.min(nodeInGroup(to - 1), headerCount - 1);
    long span = (long) lastHeader - firstNode + 1;
    if (firstNode > lastHeader) {
      java.util.Arrays.fill(parentStart, 0, to - from, 0L);
      java.util.Arrays.fill(parentLength, 0, to - from, 0L);
    } else if (span <= (long) DENSE_SPAN_FACTOR * (to - from)) {
      decodeDenseHeaders(from, to, firstNode, lastHeader);
    } else {
      decodeSparseHeaders(from, to);
    }
    ensureRowScratch(to - from);
    headerGroup = group;
    headerFrom = from;
    headerTo = to;
  }

  /** The header of a one-parent bound batch, from the node window kept across batches. */
  private void singleHeader(CsrGroup group, int parent) {
    int node = nodeInGroup(parent);
    if (node >= headerCount) {
      parentStart[0] = 0;
      parentLength[0] = 0;
      return;
    }
    if (nodeWindowGroup != group
        || node < nodeWindowFirst
        || node >= nodeWindowFirst + nodeWindowCount) {
      decodeNodeWindow(group, node);
    }
    int k = node - nodeWindowFirst;
    publishHeader(0, node, nodeWindowEnds[k], nodeWindowEnds[k + 1], nodeWindowLengths[k]);
  }

  /**
   * Decodes the raw headers of a window of nodes from {@code node}. The window doubles, up to
   * {@link #NODE_WINDOW_MAX}, while each miss lands just past the previous window (a dense
   * ascending walk), and falls back to {@link #NODE_WINDOW_MIN} after a jump, so sparse bound nodes
   * do not decode headers they never use.
   */
  private void decodeNodeWindow(CsrGroup group, int node) {
    boolean ahead =
        nodeWindowGroup == group
            && node >= nodeWindowFirst + nodeWindowCount
            && node < nodeWindowFirst + 2L * nodeWindowCount;
    nodeWindowSize = ahead ? Math.min(NODE_WINDOW_MAX, nodeWindowSize * 2) : NODE_WINDOW_MIN;
    nodeWindowGroup = null;
    int nodes = Math.min(nodeWindowSize, headerCount - node);
    MemorySegment offsets =
        scratch.segment(DecodeScratch.HEADER_OFFSETS, (long) (DECODE_WINDOW + 1) * 8);
    MemorySegment lengths = scratch.segment(DecodeScratch.HEADER_LENGTHS, (long) DECODE_WINDOW * 8);
    if (node == 0) {
      offsets.set(NativeLayouts.LE_LONG, 0, 0L);
      offsetColumn.decodeTo(0, nodes, offsets, 8, 8);
    } else {
      offsetColumn.decodeTo(node - 1L, nodes + 1, offsets, 0, 8);
    }
    lengthColumn.decodeTo(node, nodes, lengths, 0, 8);
    for (int k = 0; k <= nodes; k++) {
      nodeWindowEnds[k] = offsets.get(NativeLayouts.LE_LONG, (long) k * 8);
    }
    for (int k = 0; k < nodes; k++) {
      nodeWindowLengths[k] = lengths.get(NativeLayouts.LE_LONG, (long) k * 8);
    }
    nodeWindowFirst = node;
    nodeWindowCount = nodes;
    nodeWindowGroup = group;
  }

  /**
   * Gathers the headers of sparse bound parents: the start and end offsets and the length of every
   * stored node, one page pin and one codec call per run of positions in one header page rather
   * than one per value. Nodes past the stored header count have empty lists.
   */
  private void decodeSparseHeaders(int from, int to) {
    int parents = to - from;
    // Per stored node: the previous node's end (its start; absent for node 0), then its own end.
    MemorySegment ends = scratch.segment(DecodeScratch.HEADER_OFFSETS, (long) parents * 16);
    MemorySegment lengths = scratch.segment(DecodeScratch.HEADER_LENGTHS, (long) parents * 8);
    int endSlots = 0;
    int stored = 0;
    for (int parent = from; parent < to; parent++) {
      int node = nodeInGroup(parent);
      if (node < headerCount) {
        if (node > 0) {
          ends.set(NativeLayouts.LE_LONG, (long) endSlots++ * 8, node - 1L);
        }
        ends.set(NativeLayouts.LE_LONG, (long) endSlots++ * 8, node);
        lengths.set(NativeLayouts.LE_LONG, (long) stored++ * 8, node);
      }
    }
    offsetColumn.gatherValues(ends, endSlots, ends);
    lengthColumn.gatherValues(lengths, stored, lengths);
    int endSlot = 0;
    int k = 0;
    for (int parent = from; parent < to; parent++) {
      int node = nodeInGroup(parent);
      if (node >= headerCount) {
        parentStart[parent - from] = 0;
        parentLength[parent - from] = 0;
        continue;
      }
      long start = node == 0 ? 0 : ends.get(NativeLayouts.LE_LONG, (long) endSlot++ * 8);
      long end = ends.get(NativeLayouts.LE_LONG, (long) endSlot++ * 8);
      long length = lengths.get(NativeLayouts.LE_LONG, (long) k++ * 8);
      publishHeader(parent - from, node, start, end, length);
    }
  }

  private void decodeDenseHeaders(int from, int to, int firstNode, int lastHeader) {
    MemorySegment offsets =
        scratch.segment(DecodeScratch.HEADER_OFFSETS, (long) (DECODE_WINDOW + 1) * 8);
    MemorySegment lengths = scratch.segment(DecodeScratch.HEADER_LENGTHS, (long) DECODE_WINDOW * 8);
    int parent = from;
    for (int window = firstNode; window <= lastHeader; window += DECODE_WINDOW) {
      int windowEnd = Math.min(lastHeader, window + DECODE_WINDOW - 1);
      int nodes = windowEnd - window + 1;
      // offsets[k] holds the end of node (window + k - 1); node 0 starts at zero.
      if (window == 0) {
        offsets.set(NativeLayouts.LE_LONG, 0, 0L);
        offsetColumn.decodeTo(0, nodes, offsets, 8, 8);
      } else {
        offsetColumn.decodeTo(window - 1L, nodes + 1, offsets, 0, 8);
      }
      lengthColumn.decodeTo(window, nodes, lengths, 0, 8);
      while (parent < to && nodeInGroup(parent) <= windowEnd) {
        int k = nodeInGroup(parent) - window;
        long start = offsets.get(NativeLayouts.LE_LONG, (long) k * 8);
        long end = offsets.get(NativeLayouts.LE_LONG, (long) (k + 1) * 8);
        long length = lengths.get(NativeLayouts.LE_LONG, (long) k * 8);
        publishHeader(parent - from, nodeInGroup(parent), start, end, length);
        parent++;
      }
    }
    for (; parent < to; parent++) {
      // Nodes past the stored header count have empty lists.
      parentStart[parent - from] = 0;
      parentLength[parent - from] = 0;
    }
  }

  private void publishHeader(int slot, int node, long start, long end, long length) {
    validateHeader(headerColumnsGroup, node, start, end, length);
    parentStart[slot] = start;
    parentLength[slot] = length;
  }

  /**
   * Rejects a corrupt CSR list window before any of its rows is used. Expansion and the count
   * helpers share this rule, so a degree and an expansion of one file never disagree on validity.
   */
  private void validateHeader(CsrGroup group, int node, long start, long end, long length) {
    if (start < 0 || end < 0 || length < 0 || end < start || length > end - start) {
      throw new FormatException(
          group.offsetSourceLocation()
              + ": "
              + table.tableName()
              + " "
              + data.direction().lowerName()
              + " group "
              + group.groupIndex()
              + " node "
              + node
              + ": corrupt CSR window start "
              + start
              + ", end "
              + end
              + ", length "
              + length);
    }
    if (end > group.numRows()) {
      throw new FormatException(
          group.offsetSourceLocation()
              + ": "
              + table.tableName()
              + " "
              + data.direction().lowerName()
              + " group "
              + group.groupIndex()
              + " node "
              + node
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
  }

  private int nodeInGroup(int parent) {
    return (int) (boundOffsets[parent] & (NativeFormat.NODE_GROUP_SIZE - 1));
  }

  /**
   * Closes this scan state, releasing its page pins and decode scratch; idempotent, and later
   * batches are never published.
   */
  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    try {
      scratch.close();
    } finally {
      frames.close();
    }
  }

  private void requireOpen() {
    if (closed) {
      throw new IllegalStateException(table.tableName() + ": CSR scan state is closed");
    }
  }

  private void requireOpenScope() {
    if (scope.isClosed()) {
      throw new IllegalStateException(
          table.tableName() + ": CSR scan scope is closed; no batch is published");
    }
  }

  /**
   * Late materialization of relationship properties in stages (ScanRowFilter): each stage decodes
   * the slots it reads at the rows that passed the earlier stages and evaluates; the survivors'
   * batch row indices then compact the row scratch, the written neighbor IDs, and the served
   * parents' prefix offsets in place (the packed-children semantics the visibility and
   * neighbor-mask drops already use). A parent left with no row is no longer served. Fixed-width
   * slots a stage already decoded are compacted to the survivors with the rows rather than decoded
   * again (counted as {@link CopyReason#COMPACT}); the remaining slots then decode at the survivors
   * in {@link #decodeBatch}.
   */
  private void applyRowFilter(DataChunk output) {
    int count = childCount;
    for (int i = 0; i < count; i++) {
      stageRows[i] = rowScratch[i];
      stageOrigins[i] = i;
    }
    java.util.Arrays.fill(currentSlots, false);
    for (int position = 0; position < rowFilter.stages() && count > 0; position++) {
      int stage = rowFilter.stageAt(position);
      int passing = filterInPlace(stage, count);
      if (passing >= 0) {
        if (passing < count) {
          for (int i = 0; i < passing; i++) {
            stageRows[i] = stageRows[keptScratch[i]];
            stageOrigins[i] = stageOrigins[keptScratch[i]];
          }
          DecodedSlotCompaction.compact(
              output, currentSlots, projection.length, keptScratch, count, passing, metrics);
          count = passing;
        }
        continue;
      }
      for (int slot = 0; slot < projection.length; slot++) {
        if (rowFilter.reads(stage, slot) && !currentSlots[slot]) {
          decodeSlot(output, slot, stageRows, count);
          currentSlots[slot] = true;
        }
      }
      output.selectAll(count);
      for (int slot = 0; slot < projection.length; slot++) {
        if (currentSlots[slot]) {
          output.vector(slot).setBaseAndCount(0, count);
        }
      }
      if (rowFilter.readsParents(stage)) {
        stageParents.fill(count, stageOrigins, servedCount, servedParents, prefixOffsets);
        passing = rowFilter.filter(stage, output, count, keptScratch, stageParents);
      } else {
        passing = rowFilter.filter(stage, output, count, keptScratch);
      }
      if (passing < 0 || passing > count) {
        throw new IllegalStateException(
            "scan predicates kept " + passing + " of " + count + " rows");
      }
      if (passing < count) {
        for (int i = 0; i < passing; i++) {
          stageRows[i] = stageRows[keptScratch[i]];
          stageOrigins[i] = stageOrigins[keptScratch[i]];
        }
        DecodedSlotCompaction.compact(
            output, currentSlots, projection.length, keptScratch, count, passing, metrics);
        count = passing;
      }
    }
    int passing = count;
    metrics.recordRowsDroppedByPredicates(childCount - passing);
    if (passing == childCount) {
      return;
    }
    System.arraycopy(stageOrigins, 0, keptScratch, 0, passing);
    if (batchDefersNeighbors) {
      compactDeferredRows(passing);
      return;
    }
    VectorView neighbors = output.vector(neighborSlot).openWriteView(0, childCount);
    MemorySegment offsets = neighbors.idOffsets();
    MemorySegment tableIds = neighbors.tableIds();
    long base = neighbors.base();
    int next = 0;
    int written = 0;
    int served = 0;
    for (int parent = 0; parent < servedCount; parent++) {
      long end = prefixOffsets[parent + 1];
      int first = written;
      // keptScratch is ascending and never behind the write cursor, so the compaction is in place.
      while (next < passing && keptScratch[next] < end) {
        int row = keptScratch[next++];
        rowScratch[written] = rowScratch[row];
        long from = (base + row) << 3;
        long to = (base + written) << 3;
        offsets.set(NativeLayouts.LE_LONG, to, offsets.get(NativeLayouts.LE_LONG, from));
        tableIds.set(NativeLayouts.LE_LONG, to, tableIds.get(NativeLayouts.LE_LONG, from));
        written++;
      }
      if (written > first) {
        servedParents[served] = servedParents[parent];
        prefixOffsets[served + 1] = written;
        served++;
      }
    }
    servedCount = served;
    childCount = written;
  }

  /**
   * The final compaction of {@link #applyRowFilter} while the neighbor IDs are deferred: only the
   * data rows and the served parents' prefix offsets move.
   */
  private void compactDeferredRows(int passing) {
    int next = 0;
    int written = 0;
    int served = 0;
    for (int parent = 0; parent < servedCount; parent++) {
      long end = prefixOffsets[parent + 1];
      int first = written;
      while (next < passing && keptScratch[next] < end) {
        rowScratch[written++] = rowScratch[keptScratch[next++]];
      }
      if (written > first) {
        servedParents[served] = servedParents[parent];
        prefixOffsets[served + 1] = written;
        served++;
      }
    }
    servedCount = served;
    childCount = written;
  }

  /**
   * Decodes the neighbor IDs of the batch's kept data rows {@code rowScratch[0, childCount)} into
   * the neighbor vector and validates them, as the expansion does for rows it decodes directly.
   */
  private void decodeDeferredNeighbors(DataChunk output) {
    batchDefersNeighbors = false;
    if (childCount == 0) {
      return;
    }
    ValueVector vector = output.vector(neighborSlot);
    columns[neighborSlot].scan(rowScratch, childCount, vector);
    VectorView neighbors = vector.openWriteView(0, childCount);
    MemorySegment offsets = neighbors.idOffsets();
    long base = neighbors.base();
    final long rowLimit = neighborRowCount;
    for (int i = 0; i < childCount; i++) {
      long neighborOffset = offsets.get(NativeLayouts.LE_LONG, (base + i) << 3);
      if (neighborOffset < 0 || neighborOffset >= rowLimit) {
        throw neighborOutOfRange(columnsGroup, rowScratch[i], neighborOffset);
      }
    }
  }

  /**
   * Stage {@code stage} on the stored bytes of its string slot's values at data rows {@code
   * stageRows[0, count)} when it has a {@link ScanRowFilter#rangePredicate byte-range form} and the
   * slot does not hold the current rows: the values are not copied, the passing indices land in
   * {@code keptScratch}, and the slot stays stale, so {@link #decodeBatch} decodes it at the
   * survivors if it is projected. Returns -1 when the stage takes the decode path.
   */
  private int filterInPlace(int stage, int count) {
    if (rowFilter.readsParents(stage)) {
      return -1;
    }
    int slot = rowFilter.dictionarySlot(stage);
    if (slot < 0 || slot >= projection.length || currentSlots[slot]) {
      return -1;
    }
    StringRangePredicate predicate = rowFilter.rangePredicate(stage);
    if (predicate == null
        || projection[slot] == RelTableSource.ABSENT_COLUMN_ID
        || columns[slot] == null
        || !columns[slot].dictionaryStrings()) {
      return -1;
    }
    int passing = columns[slot].filterByRanges(stageRows, count, keptScratch, predicate);
    rowFilter.countRows(stage, count, passing);
    return passing;
  }

  /**
   * Decodes every projected column except the already written neighbor IDs from rowScratch, and
   * except slots the row filter does not emit ({@link ScanRowFilter#emits}).
   */
  private void decodeBatch(DataChunk output) {
    for (int slot = 0; slot < projection.length; slot++) {
      if (slot == neighborSlot
          || currentSlots[slot]
          || (rowFilter != null && !rowFilter.emits(slot))) {
        continue;
      }
      decodeSlot(output, slot, rowScratch, childCount);
    }
  }

  /**
   * Decodes slot {@code slot} at data rows {@code rows[0, count)} into output rows {@code [0,
   * count)}.
   */
  private void decodeSlot(DataChunk output, int slot, long[] rows, int count) {
    ValueVector vector = output.vector(slot);
    if (rowFilter != null && rowFilter.reads(slot)) {
      // A UTF-8 vector appends only from its cursor, so a read slot restarts empty each time.
      vector.resetForBatch(0);
    }
    if (projection[slot] == RelTableSource.ABSENT_COLUMN_ID) {
      StructColumn.nullRows(vector, 0, count);
      return;
    }
    columns[slot].scan(rows, count, vector);
    if (projection[slot] == 1) {
      validateRelationshipIds(vector);
    }
  }

  private void validateRelationshipIds(ValueVector ids) {
    VectorView view = ids.openWriteView(0, childCount);
    for (int i = 0; i < childCount; i++) {
      long offset = view.offsetAt(i);
      if (offset < 0 || offset >= nextRelOffset) {
        throw new FormatException(
            columnsGroup.columnSourceLocation(1)
                + ": "
                + table.tableName()
                + " "
                + data.direction().lowerName()
                + " group "
                + columnsGroup.groupIndex()
                + " data row "
                + rowScratch[i]
                + ": relationship ID offset "
                + offset
                + " leaves the inner table's next relationship offset "
                + nextRelOffset);
      }
    }
  }

  private void openHeaderColumns(CsrGroup group) {
    if (group == headerColumnsGroup) {
      return;
    }
    headerColumnsGroup = null;
    Column offsets = group.openOffsetColumn(frames, metrics);
    Column lengths = group.openLengthColumn(frames, metrics);
    if (offsets == null || offsets.numRows() != lengths.numRows()) {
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
    offsetColumn = offsets;
    lengthColumn = lengths;
    headerCount = (int) offsets.numRows();
    headerColumnsGroup = group;
  }

  private void openColumns(CsrGroup group) {
    if (group == columnsGroup) {
      return;
    }
    columnsGroup = null;
    for (int slot = 0; slot < projection.length; slot++) {
      columns[slot] =
          projection[slot] == RelTableSource.ABSENT_COLUMN_ID
              ? null
              : openColumn(group, projection[slot]);
    }
    columnsGroup = group;
  }

  /** The neighbor-ID column of {@code group} for masked counts, without the other projections. */
  private Column neighborColumnForCount(CsrGroup group) {
    if (group == columnsGroup) {
      return columns[neighborSlot];
    }
    if (group != countNeighborGroup) {
      countNeighborGroup = null;
      countNeighborColumn = openColumn(group, 0);
      countNeighborGroup = group;
    }
    return countNeighborColumn;
  }

  private Column openColumn(CsrGroup group, int columnId) {
    StorageMetadata.ColumnChunk chunk = group.chunks().get(columnId);
    if (columnId == 0 || columnId == 1) {
      return Column.openInternalId(
          table.tableName(),
          columnId,
          table.columnName(columnId),
          chunk.segments().get(0).dataType(),
          chunk,
          frames,
          scratch,
          group.numRows(),
          metrics,
          columnId == 0 ? data.neighborTableId() : data.relTableId(),
          StorageContracts.REL_TABLE,
          group.segmentCache());
    }
    return Column.open(
        table.tableName(),
        columnId,
        table.columnName(columnId),
        table.columnType(columnId),
        chunk,
        frames,
        scratch,
        group.numRows(),
        metrics,
        StorageContracts.REL_TABLE,
        0,
        group.segmentCache(),
        columnId);
  }

  /**
   * The exact visible degree of bound node {@code nodeOffset}; see {@link #count(long, long)}.
   *
   * @throws FormatException if the offset leaves the bound table
   */
  public long degree(long nodeOffset) {
    requireOpen();
    if (nodeOffset < 0 || nodeOffset >= boundRowCount) {
      throw new FormatException(
          table.tableName()
              + " "
              + data.direction().lowerName()
              + ": degree node offset "
              + nodeOffset
              + " leaves the bound table's "
              + boundRowCount
              + " rows");
    }
    try {
      return countRange(nodeOffset, nodeOffset + 1);
    } finally {
      frames.endWindow();
    }
  }

  /**
   * The stored list rows of bound nodes {@code [start, endExclusive)} of one node group: the span
   * of their list offsets, gap rows and hidden rows included. Reads two offsets.
   *
   * @throws IllegalArgumentException if the range is reversed or spans node groups
   */
  long storedRows(long start, long endExclusive) {
    requireOpen();
    if (endExclusive < start
        || (endExclusive > start
            && start / NativeFormat.NODE_GROUP_SIZE
                != (endExclusive - 1) / NativeFormat.NODE_GROUP_SIZE)) {
      throw new IllegalArgumentException(
          "stored rows of [" + start + ", " + endExclusive + ") need one node group");
    }
    if (start < 0 || endExclusive > boundRowCount) {
      throw new FormatException(
          table.tableName()
              + " "
              + data.direction().lowerName()
              + ": range ["
              + start
              + ", "
              + endExclusive
              + ") leaves the bound table's "
              + boundRowCount
              + " rows");
    }
    CsrGroup group = data.groupFor(start);
    if (start == endExclusive || group == null || group.isEmpty()) {
      return 0;
    }
    try {
      openHeaderColumns(group);
      int from = (int) (start % NativeFormat.NODE_GROUP_SIZE);
      int to = Math.min((int) ((endExclusive - 1) % NativeFormat.NODE_GROUP_SIZE) + 1, headerCount);
      if (from >= to) {
        return 0;
      }
      long first = from == 0 ? 0 : offsetColumn.valueAt(from - 1L);
      long last = offsetColumn.valueAt(to - 1L);
      return Math.max(0, last - first);
    } finally {
      frames.endWindow();
    }
  }

  /**
   * The bound nodes of {@code [start, endExclusive)}, which lie in one node group, whose stored
   * list length exceeds {@code minLength}, as {@code (offset, length)} pairs in offset order. Reads
   * the length column only; a length is validated against its offsets when the list is expanded.
   */
  long[] longLists(long start, long endExclusive, long minLength) {
    requireOpen();
    if (endExclusive < start
        || (endExclusive > start
            && start / NativeFormat.NODE_GROUP_SIZE
                != (endExclusive - 1) / NativeFormat.NODE_GROUP_SIZE)) {
      throw new IllegalArgumentException(
          "long lists of [" + start + ", " + endExclusive + ") need one node group");
    }
    if (start < 0 || endExclusive > boundRowCount) {
      throw new FormatException(
          table.tableName()
              + " "
              + data.direction().lowerName()
              + ": range ["
              + start
              + ", "
              + endExclusive
              + ") leaves the bound table's "
              + boundRowCount
              + " rows");
    }
    CsrGroup group = data.groupFor(start);
    if (start == endExclusive || group == null || group.isEmpty()) {
      return new long[0];
    }
    try {
      openHeaderColumns(group);
      int from = (int) (start % NativeFormat.NODE_GROUP_SIZE);
      int to = Math.min((int) ((endExclusive - 1) % NativeFormat.NODE_GROUP_SIZE) + 1, headerCount);
      long groupBase = start - from;
      MemorySegment lengths =
          scratch.segment(DecodeScratch.HEADER_LENGTHS, (long) DECODE_WINDOW * 8);
      long[] pairs = new long[16];
      int count = 0;
      for (int window = from; window < to; window += DECODE_WINDOW) {
        int nodes = Math.min(DECODE_WINDOW, to - window);
        lengthColumn.decodeTo(window, nodes, lengths, 0, 8);
        for (int k = 0; k < nodes; k++) {
          long length = lengths.get(NativeLayouts.LE_LONG, (long) k * 8);
          if (length > minLength) {
            if (count == pairs.length) {
              pairs = Arrays.copyOf(pairs, count * 2);
            }
            pairs[count++] = groupBase + window + k;
            pairs[count++] = length;
          }
        }
      }
      return Arrays.copyOf(pairs, count);
    } finally {
      frames.endWindow();
    }
  }

  /**
   * The exact visible degree summed over bound nodes {@code [start, endExclusive)}, honoring this
   * scan's neighbor mask. Header lengths are summed directly, reading only header pages, when a
   * group's visibility tracks no hidden row and no mask is enabled; otherwise each list is walked
   * against visibility and the mask. Reuses the scan's page pins and scratch, so repeated calls
   * allocate nothing.
   *
   * @throws FormatException if the range leaves the bound table or a header is corrupt
   */
  @Override
  public long count(long start, long endExclusive) {
    requireOpen();
    checkCountRange(start, endExclusive);
    try {
      return countRange(start, endExclusive);
    } finally {
      frames.endWindow();
    }
  }

  /**
   * Adds the native planner degree facts of every bound node of this direction to {@code totals}:
   * {@code [0]} visible relationship rows, {@code [1]} bound nodes with at least one visible row,
   * {@code [2]} the maximum visible degree. Header lengths are used directly unless a group's
   * visibility tracks a hidden row, so a clean direction reads header pages only. {@code
   * cancellation} runs once per node group; nothing is allocated per node.
   */
  void accumulateDegreeStatistics(long[] totals, Runnable cancellation) {
    if (degreeScratch == null) {
      degreeScratch = new long[DEGREE_WINDOW];
    }
    long[] degrees = degreeScratch;
    long rows = totals[0];
    long active = totals[1];
    long maxDegree = totals[2];
    for (CsrGroup group : degreeGroups()) {
      cancellation.run();
      if (group == null || group.isEmpty()) {
        continue;
      }
      for (int window = 0; ; window += DEGREE_WINDOW) {
        int nodes = degreeWindow(group, window, degrees);
        if (nodes == 0) {
          break;
        }
        for (int k = 0; k < nodes; k++) {
          long degree = degrees[k];
          if (degree > 0) {
            rows = Math.addExact(rows, degree);
            active++;
            maxDegree = Math.max(maxDegree, degree);
          }
        }
      }
    }
    totals[0] = rows;
    totals[1] = active;
    totals[2] = maxDegree;
  }

  /** Header nodes per {@link #degreeWindow} call. */
  static final int DEGREE_WINDOW = DECODE_WINDOW;

  /** Degrees of one window for {@link #accumulateDegreeStatistics}, allocated on first use. */
  private long[] degreeScratch;

  /**
   * The CSR groups of this direction in node-group order: entry {@code g} holds the headers of
   * bound node offsets {@code [g * NODE_GROUP_SIZE, (g + 1) * NODE_GROUP_SIZE)}; null or empty
   * entries have none.
   */
  List<CsrGroup> degreeGroups() {
    requireOpen();
    if (mask != null) {
      throw new IllegalStateException(table.tableName() + ": degree statistics ignore masks");
    }
    return data.groups();
  }

  /**
   * Writes the visible degrees of the header nodes {@code [window, window + DEGREE_WINDOW)} of
   * {@code group} into {@code degrees} from index 0 and returns how many there are, 0 past the
   * group's headers. Header lengths are used directly unless the group's visibility tracks a hidden
   * row. Every pin is returned before the call returns.
   */
  int degreeWindow(CsrGroup group, int window, long[] degrees) {
    requireOpen();
    openHeaderColumns(group);
    if (window >= headerCount) {
      return 0;
    }
    MemorySegment offsets =
        scratch.segment(DecodeScratch.HEADER_OFFSETS, (long) (DECODE_WINDOW + 1) * 8);
    MemorySegment lengths = scratch.segment(DecodeScratch.HEADER_LENGTHS, (long) DECODE_WINDOW * 8);
    int nodes = Math.min(DECODE_WINDOW, headerCount - window);
    try {
      if (window == 0) {
        offsets.set(NativeLayouts.LE_LONG, 0, 0L);
        offsetColumn.decodeTo(0, nodes, offsets, 8, 8);
      } else {
        offsetColumn.decodeTo(window - 1L, nodes + 1, offsets, 0, 8);
      }
      lengthColumn.decodeTo(window, nodes, lengths, 0, 8);
      boolean needsVisibility = group.visibility().tracksAnyRow();
      for (int k = 0; k < nodes; k++) {
        long start = offsets.get(NativeLayouts.LE_LONG, (long) k * 8);
        long end = offsets.get(NativeLayouts.LE_LONG, (long) (k + 1) * 8);
        long length = lengths.get(NativeLayouts.LE_LONG, (long) k * 8);
        validateHeader(group, window + k, start, end, length);
        degrees[k] =
            needsVisibility && length > 0
                ? countVisible(group, start, start + length, true, false)
                : length;
      }
    } finally {
      frames.endWindow();
    }
    return nodes;
  }

  private void checkCountRange(long start, long endExclusive) {
    if (endExclusive < start) {
      throw new IllegalArgumentException(
          "count range [" + start + ", " + endExclusive + ") is reversed");
    }
    if (start < 0 || endExclusive > boundRowCount) {
      throw new FormatException(
          table.tableName()
              + " "
              + data.direction().lowerName()
              + ": count range ["
              + start
              + ", "
              + endExclusive
              + ") leaves the bound "
              + "table's "
              + boundRowCount
              + " rows");
    }
  }

  private long countRange(long start, long endExclusive) {
    if (mask != null && mask.isEnabled() && mask.getNumMaskedNodes() == 0) {
      metrics.recordPagesSkipped(ScanMetrics.SkipReason.SEMI_MASK_EMPTY, 1);
      return 0;
    }
    long total = 0;
    long node = start;
    while (node < endExclusive) {
      long groupBase = node / NativeFormat.NODE_GROUP_SIZE * NativeFormat.NODE_GROUP_SIZE;
      long groupEnd = Math.min(endExclusive, groupBase + NativeFormat.NODE_GROUP_SIZE);
      CsrGroup group = data.groupFor(node);
      if (group != null && !group.isEmpty()) {
        total =
            Math.addExact(
                total, countInGroup(group, (int) (node - groupBase), (int) (groupEnd - groupBase)));
      }
      node = groupEnd;
    }
    return total;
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
  public void degrees(long start, int count, MemorySegment out) {
    requireOpen();
    long endExclusive = start + count;
    if (count < 0 || start < 0 || endExclusive > boundRowCount) {
      throw new FormatException(
          table.tableName()
              + " "
              + data.direction().lowerName()
              + ": degree range ["
              + start
              + ", "
              + endExclusive
              + ") leaves the bound table's "
              + boundRowCount
              + " rows");
    }
    if (out.byteSize() < (long) count * 8) {
      throw new IllegalArgumentException("degree output holds fewer than " + count + " longs");
    }
    out.asSlice(0, (long) count * 8).fill((byte) 0);
    if (mask != null && mask.isEnabled() && mask.getNumMaskedNodes() == 0) {
      metrics.recordPagesSkipped(ScanMetrics.SkipReason.SEMI_MASK_EMPTY, 1);
      return;
    }
    try {
      long node = start;
      while (node < endExclusive) {
        long groupBase = node / NativeFormat.NODE_GROUP_SIZE * NativeFormat.NODE_GROUP_SIZE;
        long groupEnd = Math.min(endExclusive, groupBase + NativeFormat.NODE_GROUP_SIZE);
        CsrGroup group = data.groupFor(node);
        if (group != null && !group.isEmpty()) {
          degreesInGroup(
              group, (int) (node - groupBase), (int) (groupEnd - groupBase), out, node - start);
        }
        node = groupEnd;
      }
    } finally {
      frames.endWindow();
    }
  }

  /**
   * {@link #countInGroup} per node: writes each node's visible degree at {@code out[at + k]} for
   * the group's nodes {@code [fromNode, toNodeExclusive)}; nodes past the group's headers keep 0.
   */
  private void degreesInGroup(
      CsrGroup group, int fromNode, int toNodeExclusive, MemorySegment out, long at) {
    openHeaderColumns(group);
    int to = Math.min(toNodeExclusive, headerCount);
    boolean needsVisibility = group.visibility().tracksAnyRow();
    boolean needsMask = mask != null && mask.isEnabled();
    MemorySegment offsets =
        scratch.segment(DecodeScratch.HEADER_OFFSETS, (long) (DECODE_WINDOW + 1) * 8);
    MemorySegment lengths = scratch.segment(DecodeScratch.HEADER_LENGTHS, (long) DECODE_WINDOW * 8);
    for (int window = fromNode; window < to; window += DECODE_WINDOW) {
      int nodes = Math.min(DECODE_WINDOW, to - window);
      if (window == 0) {
        offsets.set(NativeLayouts.LE_LONG, 0, 0L);
        offsetColumn.decodeTo(0, nodes, offsets, 8, 8);
      } else {
        offsetColumn.decodeTo(window - 1L, nodes + 1, offsets, 0, 8);
      }
      lengthColumn.decodeTo(window, nodes, lengths, 0, 8);
      long base = at + (window - fromNode);
      for (int k = 0; k < nodes; k++) {
        long listStart = offsets.get(NativeLayouts.LE_LONG, (long) k * 8);
        long listEnd = offsets.get(NativeLayouts.LE_LONG, (long) (k + 1) * 8);
        long length = lengths.get(NativeLayouts.LE_LONG, (long) k * 8);
        validateHeader(group, window + k, listStart, listEnd, length);
        long degree =
            length == 0 || (!needsVisibility && !needsMask)
                ? length
                : countVisible(group, listStart, listStart + length, needsVisibility, needsMask);
        out.setAtIndex(NativeLayouts.LE_LONG, base + k, degree);
      }
    }
  }

  private long countInGroup(CsrGroup group, int fromNode, int toNodeExclusive) {
    openHeaderColumns(group);
    int to = Math.min(toNodeExclusive, headerCount);
    if (fromNode >= to) {
      return 0;
    }
    boolean needsVisibility = group.visibility().tracksAnyRow();
    boolean needsMask = mask != null && mask.isEnabled();
    if (!needsVisibility && !needsMask) {
      return sumLengthsInGroup(group, fromNode, to);
    }
    MemorySegment offsets =
        scratch.segment(DecodeScratch.HEADER_OFFSETS, (long) (DECODE_WINDOW + 1) * 8);
    MemorySegment lengths = scratch.segment(DecodeScratch.HEADER_LENGTHS, (long) DECODE_WINDOW * 8);
    long visible = 0;
    for (int window = fromNode; window < to; window += DECODE_WINDOW) {
      int nodes = Math.min(DECODE_WINDOW, to - window);
      if (window == 0) {
        offsets.set(NativeLayouts.LE_LONG, 0, 0L);
        offsetColumn.decodeTo(0, nodes, offsets, 8, 8);
      } else {
        offsetColumn.decodeTo(window - 1L, nodes + 1, offsets, 0, 8);
      }
      lengthColumn.decodeTo(window, nodes, lengths, 0, 8);
      for (int k = 0; k < nodes; k++) {
        long start = offsets.get(NativeLayouts.LE_LONG, (long) k * 8);
        long end = offsets.get(NativeLayouts.LE_LONG, (long) (k + 1) * 8);
        long length = lengths.get(NativeLayouts.LE_LONG, (long) k * 8);
        validateHeader(group, window + k, start, end, length);
        if (length == 0) {
          continue;
        }
        if (!needsVisibility && !needsMask) {
          visible += length;
          continue;
        }
        visible += countVisible(group, start, start + length, needsVisibility, needsMask);
      }
    }
    return visible;
  }

  /**
   * Sums the list lengths of nodes {@code [fromNode, to)} of {@code group}, where no row is hidden
   * and no mask applies. A window not yet validated decodes offsets too and is checked with {@link
   * #validateHeader}'s rule in one branch-free pass: every term below is non-negative exactly when
   * that rule holds, and none can overflow once the earlier terms are non-negative. A window that
   * fails is checked again node by node for the shared diagnostic; a whole window that passes is
   * recorded in the group, and later sums over it decode lengths only, as native {@code
   * countVisiblePersistentRels} does, still bounding each length and the sum by the group's rows.
   * Validated lists are disjoint ranges of the group's rows, so the sum cannot overflow.
   */
  private long sumLengthsInGroup(CsrGroup group, int fromNode, int to) {
    MemorySegment offsets =
        scratch.segment(DecodeScratch.HEADER_OFFSETS, (long) (DECODE_WINDOW + 1) * 8);
    MemorySegment lengths = scratch.segment(DecodeScratch.HEADER_LENGTHS, (long) DECODE_WINDOW * 8);
    long sum = 0;
    for (int window = fromNode; window < to; window += DECODE_WINDOW) {
      int nodes = Math.min(DECODE_WINDOW, to - window);
      lengthColumn.decodeTo(window, nodes, lengths, 0, 8);
      if (group.headerWindowsValidated(window, window + nodes)) {
        sum += sumValidatedLengths(group, window, nodes, lengths);
        continue;
      }
      if (window == 0) {
        offsets.set(NativeLayouts.LE_LONG, 0, 0L);
        offsetColumn.decodeTo(0, nodes, offsets, 8, 8);
      } else {
        offsetColumn.decodeTo(window - 1L, nodes + 1, offsets, 0, 8);
      }
      sum += validateAndSumLengths(group, window, nodes, offsets, lengths);
      if (window % CsrGroup.HEADER_WINDOW == 0
          && (nodes == CsrGroup.HEADER_WINDOW || window + nodes == headerCount)) {
        group.markHeaderWindowValidated(window);
      }
    }
    return sum;
  }

  private long validateAndSumLengths(
      CsrGroup group, int window, int nodes, MemorySegment offsets, MemorySegment lengths) {
    long rows = group.numRows();
    long bad = 0;
    long sum = 0;
    for (int k = 0; k < nodes; k++) {
      long start = offsets.getAtIndex(NativeLayouts.LE_LONG, k);
      long end = offsets.getAtIndex(NativeLayouts.LE_LONG, k + 1);
      long length = lengths.getAtIndex(NativeLayouts.LE_LONG, k);
      bad |= start | end | length | (end - start) | (end - start - length) | (rows - end);
      sum += length;
    }
    if (bad < 0) {
      rejectWindow(group, window, nodes, offsets, lengths);
    }
    return sum;
  }

  private long sumValidatedLengths(CsrGroup group, int window, int nodes, MemorySegment lengths) {
    long rows = group.numRows();
    long bad = 0;
    long sum = 0;
    for (int k = 0; k < nodes; k++) {
      long length = lengths.getAtIndex(NativeLayouts.LE_LONG, k);
      bad |= length | (rows - length);
      sum += length;
    }
    if (bad < 0 || sum > rows) {
      throw new FormatException(
          group.lengthSourceLocation()
              + ": "
              + table.tableName()
              + " "
              + data.direction().lowerName()
              + " group "
              + group.groupIndex()
              + " nodes ["
              + window
              + ", "
              + (window + nodes)
              + "): list lengths leave the group's "
              + rows
              + " rows after their headers validated");
    }
    return sum;
  }

  private void rejectWindow(
      CsrGroup group, int window, int nodes, MemorySegment offsets, MemorySegment lengths) {
    for (int k = 0; k < nodes; k++) {
      validateHeader(
          group,
          window + k,
          offsets.getAtIndex(NativeLayouts.LE_LONG, k),
          offsets.getAtIndex(NativeLayouts.LE_LONG, k + 1),
          lengths.getAtIndex(NativeLayouts.LE_LONG, k));
    }
    throw new IllegalStateException("a rejected CSR window passed validation");
  }

  private long countVisible(
      CsrGroup group, long row, long listEnd, boolean needsVisibility, boolean needsMask) {
    long visible = 0;
    MemorySegment neighbors =
        needsMask
            ? scratch.segment(DecodeScratch.NEIGHBOR_OFFSETS, (long) DECODE_WINDOW * 8)
            : null;
    Column neighbor = needsMask ? neighborColumnForCount(group) : null;
    while (row < listEnd) {
      int take = (int) Math.min(listEnd - row, DECODE_WINDOW);
      if (needsMask) {
        neighbor.decodeTo(row, take, neighbors, 0, 8);
        for (int j = 0; j < take; j++) {
          long neighborOffset = neighbors.get(NativeLayouts.LE_LONG, (long) j * 8);
          if (neighborOffset < 0 || neighborOffset >= neighborRowCount) {
            throw neighborOutOfRange(group, row + j, neighborOffset);
          }
        }
      }
      for (int j = 0; j < take; j++) {
        if (needsVisibility && !group.visibility().isVisible(row + j)) {
          continue;
        }
        if (needsMask && !mask.isMasked(neighbors.get(NativeLayouts.LE_LONG, (long) j * 8))) {
          continue;
        }
        visible++;
      }
      row += take;
    }
    return visible;
  }
}
