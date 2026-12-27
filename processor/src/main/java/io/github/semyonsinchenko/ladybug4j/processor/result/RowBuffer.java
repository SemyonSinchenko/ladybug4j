package io.github.semyonsinchenko.ladybug4j.processor.result;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.memory.BufferLease;
import io.github.semyonsinchenko.ladybug4j.common.memory.CopyReason;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryOwner;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.PublicationRetain;
import io.github.semyonsinchenko.ladybug4j.common.memory.accounting.MemorySizes;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillBatch;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillException;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillSchema;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillVectors;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.ScratchBuffers;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.Validity;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.ElementStore;
import io.github.semyonsinchenko.ladybug4j.function.row.BooleanValues;
import io.github.semyonsinchenko.ladybug4j.function.row.FixedWidthValues;
import io.github.semyonsinchenko.ladybug4j.function.row.InternalIdValues;
import io.github.semyonsinchenko.ladybug4j.function.row.NestedValues;
import io.github.semyonsinchenko.ladybug4j.function.row.Utf8Values;
import io.github.semyonsinchenko.ladybug4j.function.row.ValueForm;
import io.github.semyonsinchenko.ladybug4j.processor.Cleanup;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Arrays;
import java.util.List;

/**
 * One worker's materialized flat rows: native {@code FactorizedTable} with only flat columns, as
 * the result collector and a flat-column accumulate build it. Columns are off-heap struct-of-arrays
 * buffers: fixed-width values, one byte per Boolean, table-ID and offset arrays for internal IDs,
 * and Arrow-layout {@code int64} offsets plus bytes for strings, each with an Arrow-polarity
 * validity bitmap. Buffers grow geometrically under the governor inside the sink scope; every
 * appended byte is counted as a {@link CopyReason#RESULT} copy and every growth as {@link
 * CopyReason#GROW}.
 *
 * <p>The hash table stores its key, payload, and list columns in row buffers made by {@link
 * #forHashTable}: Booleans are bit-packed as in Arrow, and string bytes start proportional to the
 * row capacity. Its chunks start at their fixed row capacity, so their fixed-width, ID, and
 * string-offset columns never grow; string bytes and list stores grow geometrically like any row
 * buffer. The result collector keeps one byte per Boolean.
 *
 * <p>A hash-table chunk's buffer ({@link #forHashTableChunk}) borrows its fixed-size buffers
 * (validity, values, internal-ID arrays, and string offsets) as slices of the chunk's entry region,
 * one buffer group with the chunk's owner; only its string bytes have owners of their own. Its rows
 * never exceed the chunk's capacity.
 *
 * <p>A nested column (list, fixed-size list, struct, dense union) keeps its parent validity in the
 * column's validity buffer, like every column, and its whole value tree in one materialized nested
 * store ({@link NestedValues#newStore}): canonical, base-zero Arrow buffers in a parentless
 * child-domain {@link ValueVector} whose rows are this buffer's rows. Every nested append, range
 * copy, gather, and row move goes through the column's {@link NestedValues}, which counts the
 * descendant bytes it copies. The store's owners are its own, grow geometrically under the same
 * governor, and are released when the buffer closes. In a hash-table chunk the store is a chunk
 * tree ({@link ValueVector#allocateChunkTree}): its fixed-size buffers (list offsets, union type
 * IDs and offsets, validity, and every struct-field and fixed-list descendant) are members of the
 * chunk's single allocation, and only list children, union members and string data regions, which
 * grow with the stored data, have owners of their own. The column's {@link NestedValues} holds
 * governed traversal scratch and closes with the buffer.
 *
 * <p>Lifetime: written by one worker, then handed to the sink's shared state at combine and read by
 * any thread after the task joined, or, for a result batch, after the stream's hand-off published
 * it. Owners are registered in the worker's {@code SINK} scope, or in the result's {@code RESULT}
 * scope for a result batch; the buffer holds one lease per owner, and {@link #close()} closes the
 * leases and owners exactly once.
 *
 * <p>A one-column buffer is also an {@link ElementStore}: the element store of a nested {@code
 * COLLECT}, kept as one list group of the aggregate's hash table.
 */
public final class RowBuffer implements AutoCloseable, ElementStore {

  public static final long INITIAL_STRING_BYTES = 16 * 1024;

  /** Deferred appended bytes reach the shared memory metrics at least every this many bytes. */
  public static final long COPY_FLUSH_BYTES = 1L << 20;

  /** The first string-byte allocation of a hash-table buffer, per row of its first allocation. */
  static final long HASH_TABLE_STRING_BYTES_PER_ROW = 8;

  /**
   * One growable governed buffer and its lease, or a borrowed slice at {@code offset} of another
   * owner's allocation: then {@code owner} is {@code null}, {@code lease} is the lender's lease,
   * and this buffer never closes either.
   */
  private static final class Buffer {
    MemoryOwner owner;
    BufferLease lease;
    MemorySegment segment;
    long offset;
    boolean borrowed;
  }

  /** One column's buffers and the one value form every per-form dispatch uses. */
  private static final class Column {
    final ValueForm form;
    final VectorLayout layout;
    final Buffer values = new Buffer();
    final Buffer offsets = new Buffer();
    final Buffer bytes = new Buffer();
    final Buffer validity = new Buffer();
    // Nested columns only: the shared operations and the materialized value tree. A result batch
    // borrows its sink's worker-local operations until hand-off (lentNested), so their scratch is
    // reused across batches; it never closes or accounts borrowed ones.
    NestedValues nested;
    final boolean lentNested;
    ValueVector store;
    // The cached read view of the store; dropped whenever the store changes.
    VectorView storeView;
    long bytesUsed;

    Column(VectorLayout layout, MemoryGovernor governor, NestedValues lent) {
      this.form = ValueForm.of(layout);
      this.layout = layout;
      this.lentNested = lent != null;
      this.nested =
          !form.nested() ? null : lent != null ? lent : new NestedValues(layout, governor);
    }
  }

  private final MemoryGovernor governor;
  private final MemoryScope scope;
  private final MemoryMetrics metrics;
  private final Column[] columns;
  private final long initialRows;
  private final long initialStringBytes;
  private final boolean packedBooleans;
  private final boolean borrowedRegion;
  private long rows;
  private long capacity;
  private long copiedBytes;
  // Appended bytes not yet added to the shared memory metrics: an append records into this
  // writer-local counter, flushed at COPY_FLUSH_BYTES, by flushCopies() and at close, so a sink
  // that appends one tuple at a time does not update the shared counter per row. Result-batch
  // buffers record each append at once (deferCopies false), since they outlive the execution.
  private final boolean deferCopies;
  private long pendingCopies;

  // Single-row scratch of the element-store appends; created on the first one.
  private VectorView[] elementViews;
  private int[][] elementPositions;
  private long[] elementRows;
  private static final int[] FIRST_CHUNK = {0};
  // The bytes of the governed buffers of non-nested columns and of the first group, kept as a
  // running sum where a buffer is allocated, grown or released, so allocatedBytes() walks only
  // the nested columns, whose stores grow on their own.
  private long flatBytes;
  private final boolean hasNested;
  private boolean closed;
  // The buffer group of the first allocation: one owner whose slices are the first
  // buffers of every non-nested column; null until the first rows, with fewer than two such
  // buffers, or when the group would cost more bytes. A column buffer that grows leaves it; it
  // closes when its last member left it, or with this buffer.
  private MemoryOwner firstOwner;
  private BufferLease firstLease;
  private int firstMembers;

  /**
   * An accumulate buffer whose first allocation holds {@code initialRows} rows, the execution's
   * vector capacity, so its first batch never grows it.
   */
  public RowBuffer(
      List<VectorLayout> layouts, MemoryGovernor governor, MemoryScope scope, long initialRows) {
    this(
        layouts,
        governor,
        scope,
        governor.metrics(),
        initialRows,
        INITIAL_STRING_BYTES,
        false,
        false,
        null,
        false);
  }

  /**
   * A result-batch buffer: one byte per Boolean, a first allocation of {@code initialRows} rows,
   * and string bytes starting at {@code initialStringBytes}, so a batch sized from its predecessor
   * never grows its fixed-width columns. Its copies are counted in {@code copies}, the query's
   * metrics, while {@code governor} reserves its bytes. A nested column borrows {@code lent[c]}
   * when {@code lent} is not {@code null}: the producing worker's operations for that column,
   * returned by {@link #returnLentNested} before the batch leaves the worker.
   */
  static RowBuffer forResultBatch(
      List<VectorLayout> layouts,
      MemoryGovernor governor,
      MemoryScope scope,
      MemoryMetrics copies,
      long initialRows,
      long initialStringBytes,
      NestedValues[] lent) {
    return new RowBuffer(
        layouts,
        governor,
        scope,
        copies,
        initialRows,
        initialStringBytes,
        false,
        false,
        lent,
        true);
  }

  /**
   * Drops the borrowed nested operations, so the batch no longer reaches the worker's scratch once
   * another thread reads it; a published result batch is only read through its store.
   */
  void returnLentNested() {
    for (Column column : columns) {
      if (column.lentNested) {
        column.nested = null;
      }
    }
  }

  /**
   * A hash-table buffer: bit-packed Booleans, a first allocation of {@code initialRows} rows, and
   * string bytes starting at {@link #HASH_TABLE_STRING_BYTES_PER_ROW} per row.
   */
  public static RowBuffer forHashTable(
      List<VectorLayout> layouts, MemoryGovernor governor, MemoryScope scope, long initialRows) {
    return new RowBuffer(
        layouts,
        governor,
        scope,
        governor.metrics(),
        initialRows,
        MemorySizes.checkedMultiply(initialRows, HASH_TABLE_STRING_BYTES_PER_ROW),
        true,
        false,
        null,
        false);
  }

  /**
   * A spillable accumulate buffer: bit-packed Booleans, so {@link #describe} can write it, and a
   * first allocation of {@code initialRows} rows, as {@link #RowBuffer(List, MemoryGovernor,
   * MemoryScope, long)}.
   */
  public static RowBuffer forSpillableAccumulate(
      List<VectorLayout> layouts, MemoryGovernor governor, MemoryScope scope, long initialRows) {
    return new RowBuffer(
        layouts,
        governor,
        scope,
        governor.metrics(),
        initialRows,
        INITIAL_STRING_BYTES,
        true,
        false,
        null,
        false);
  }

  /**
   * The fixed-size buffer sizes of a hash-table chunk buffer of {@code rows} rows over {@code
   * layouts}, in the member order {@link #forHashTableChunk} consumes: per column its validity,
   * then its values unless it is a string column, then its offsets for an internal-ID or string
   * column; for a nested column, after its validity, the {@link ValueVector#chunkTreeBytes} of its
   * store.
   */
  public static long[] chunkBufferBytes(List<VectorLayout> layouts, long rows) {
    long[] sizes = new long[3 * layouts.size()];
    while (true) {
      int n = chunkBufferBytes(layouts, rows, sizes);
      if (n >= 0) {
        return Arrays.copyOf(sizes, n);
      }
      // A nested column's tree needs more members than three per column.
      sizes = new long[2 * sizes.length];
    }
  }

  /**
   * {@link #chunkBufferBytes(List, long)} into {@code sizes}: returns the member count, or -1 when
   * {@code sizes} is too short. Allocates nothing for columns that are not nested, so a caller
   * sizing many candidate chunks reuses one array.
   */
  public static int chunkBufferBytes(List<VectorLayout> layouts, long rows, long[] sizes) {
    long validityBytes =
        MemorySizes.checkedMultiply(MemorySizes.checkedAdd(rows, 63) / 64, Long.BYTES);
    long eightByteValues = MemorySizes.checkedMultiply(rows, Long.BYTES);
    int n = 0;
    for (int c = 0; c < layouts.size(); c++) {
      VectorLayout layout = layouts.get(c);
      if (n + 3 > sizes.length) {
        return -1;
      }
      sizes[n++] = validityBytes;
      switch (ValueForm.of(layout)) {
        case FIXED_1, FIXED_2, FIXED_4, FIXED_8, FIXED_16 ->
            sizes[n++] = MemorySizes.checkedMultiply(rows, layout.byteWidth());
        case BOOLEAN -> sizes[n++] = validityBytes;
        case INTERNAL_ID -> {
          sizes[n++] = eightByteValues;
          sizes[n++] = eightByteValues;
        }
        case UTF8 ->
            sizes[n++] = MemorySizes.checkedMultiply(MemorySizes.checkedAdd(rows, 1), Long.BYTES);
        case LIST, FIXED_LIST, STRUCT, DENSE_UNION -> {
          long[] tree = ValueVector.chunkTreeBytes(layout, Math.toIntExact(rows));
          if (n + tree.length > sizes.length) {
            return -1;
          }
          System.arraycopy(tree, 0, sizes, n, tree.length);
          n += tree.length;
        }
      }
    }
    return n;
  }

  /**
   * A hash-table chunk buffer of exactly {@code rows} rows whose fixed-size buffers are slices of
   * {@code region}, a zeroed lease the caller keeps open until this buffer closes: member {@code
   * firstMember + i} of {@code offsets}, laid out by {@link MemorySizes#groupOffsets} over {@link
   * #chunkBufferBytes}, backs this buffer's {@code i}-th fixed-size buffer; {@code regionOwner}
   * owns {@code region} and lends nested stores their members. String bytes, list children and
   * union members are owned and grow under {@code governor} in {@code scope}.
   */
  public static RowBuffer forHashTableChunk(
      List<VectorLayout> layouts,
      MemoryGovernor governor,
      MemoryScope scope,
      long rows,
      MemoryOwner regionOwner,
      BufferLease region,
      long[] offsets,
      int firstMember) {
    RowBuffer buffer =
        new RowBuffer(
            layouts,
            governor,
            scope,
            governor.metrics(),
            rows,
            MemorySizes.checkedMultiply(rows, HASH_TABLE_STRING_BYTES_PER_ROW),
            true,
            true,
            null,
            false);
    long[] sizes = chunkBufferBytes(layouts, rows);
    int member = firstMember;
    int n = 0;
    try {
      for (Column column : buffer.columns) {
        borrow(column.validity, region, offsets[member++], sizes[n++]);
        if (column.form.nested()) {
          int treeMembers = ValueVector.chunkTreeBytes(column.layout, (int) rows).length;
          MemoryOwner.Member[] members = new MemoryOwner.Member[treeMembers];
          for (int i = 0; i < treeMembers; i++) {
            members[i] = new MemoryOwner.Member(regionOwner, offsets[member++], sizes[n++]);
          }
          column.store =
              ValueVector.allocateChunkTree(
                  column.layout, (int) rows, members, 0, governor, scope, (int) rows);
          continue;
        }
        borrowFixed(column, region, offsets, sizes, member, n);
        member += fixedMembers(column.form);
        n += fixedMembers(column.form);
      }
    } catch (RuntimeException | Error failure) {
      RuntimeException cleanup = Cleanup.close(buffer, null);
      if (cleanup != null) {
        failure.addSuppressed(cleanup);
      }
      throw failure;
    }
    buffer.capacity = rows;
    return buffer;
  }

  /**
   * Zeroes the members of a hash-table chunk laid out as {@link #forHashTableChunk} lays them out
   * that an append reads before it writes: validity (appends OR their bits in), packed booleans,
   * string offsets and nested trees. Fixed-width and internal-ID values are left as they are, since
   * every append writes each appended row's value, null or not, and no reader looks past the
   * appended rows.
   */
  public static void zeroReadBeforeWritten(
      List<VectorLayout> layouts,
      long rows,
      MemorySegment region,
      long[] offsets,
      int firstMember) {
    long[] sizes = chunkBufferBytes(layouts, rows);
    int member = firstMember;
    int n = 0;
    for (VectorLayout layout : layouts) {
      ValueForm form = ValueForm.of(layout);
      int members =
          form.nested()
              ? 1 + ValueVector.chunkTreeBytes(layout, Math.toIntExact(rows)).length
              : 1 + fixedMembers(form);
      // Fixed-width and internal-ID values: written for every appended row.
      boolean valuesWritten = !form.nested() && form != ValueForm.BOOLEAN && form != ValueForm.UTF8;
      int zeroed = valuesWritten ? 1 : members;
      for (int i = 0; i < zeroed; i++) {
        region.asSlice(offsets[member + i], sizes[n + i]).fill((byte) 0);
      }
      member += members;
      n += members;
    }
  }

  /** The fixed-size buffers after validity of a scalar chunk column: values and/or offsets. */
  private static int fixedMembers(ValueForm form) {
    return (form != ValueForm.UTF8 ? 1 : 0)
        + (form == ValueForm.INTERNAL_ID || form == ValueForm.UTF8 ? 1 : 0);
  }

  private static void borrowFixed(
      Column column, BufferLease region, long[] offsets, long[] sizes, int member, int n) {
    if (column.form != ValueForm.UTF8) {
      borrow(column.values, region, offsets[member++], sizes[n++]);
    }
    if (column.form == ValueForm.INTERNAL_ID || column.form == ValueForm.UTF8) {
      borrow(column.offsets, region, offsets[member], sizes[n]);
    }
  }

  private static void borrow(Buffer buffer, BufferLease region, long offset, long bytes) {
    buffer.lease = region;
    buffer.segment = region.slice(offset, bytes);
    buffer.offset = offset;
    buffer.borrowed = true;
  }

  private RowBuffer(
      List<VectorLayout> layouts,
      MemoryGovernor governor,
      MemoryScope scope,
      MemoryMetrics copies,
      long initialRows,
      long initialStringBytes,
      boolean packedBooleans,
      boolean borrowedRegion,
      NestedValues[] lent,
      boolean resultBatch) {
    if (initialRows < 1) {
      throw new IllegalArgumentException("initialRows must be positive: " + initialRows);
    }
    this.initialRows = initialRows;
    this.initialStringBytes = initialStringBytes;
    this.packedBooleans = packedBooleans;
    this.borrowedRegion = borrowedRegion;
    this.governor = governor;
    this.scope = scope;
    this.metrics = copies;
    this.deferCopies = !resultBatch;
    this.columns = new Column[layouts.size()];
    boolean nested = false;
    for (int c = 0; c < columns.length; c++) {
      columns[c] = new Column(layouts.get(c), governor, lent == null ? null : lent[c]);
      nested |= columns[c].form.nested();
    }
    this.hasNested = nested;
  }

  public long rows() {
    return rows;
  }

  /** The rows the column buffers can hold without growing. */
  public long capacity() {
    return capacity;
  }

  /** The largest string-byte buffer of any string column, or 0 when none is allocated. */
  long stringCapacity() {
    long largest = 0;
    for (Column column : columns) {
      if (column.form == ValueForm.UTF8 && column.bytes.segment != null) {
        largest = Math.max(largest, column.bytes.segment.byteSize());
      }
    }
    return largest;
  }

  /** The bytes used by the fullest string column, or 0 when there is none. */
  long maxStringBytes() {
    long largest = 0;
    for (Column column : columns) {
      largest = Math.max(largest, column.bytesUsed);
    }
    return largest;
  }

  public int columnCount() {
    return columns.length;
  }

  public MemoryScope scope() {
    return scope;
  }

  /** Bytes appended or read back, counted as {@link CopyReason#RESULT}, since creation. */
  public long copiedBytes() {
    return copiedBytes;
  }

  /**
   * Appends {@code count} rows: column {@code c} reads view {@code views[c]} at the positions
   * {@code positions[chunkOf[c]][0..count)}.
   */
  public void append(VectorView[] views, int[] chunkOf, int[][] positions, int count) {
    ensureRows(count);
    long before = copiedBytes;
    for (int c = 0; c < columns.length; c++) {
      Column column = columns[c];
      VectorView view = views[c];
      int[] rowsOf = positions[chunkOf[c]];
      appendValidity(column, view, rowsOf, count);
      switch (column.form) {
        case FIXED_1, FIXED_2, FIXED_4, FIXED_8, FIXED_16 -> {
          FixedWidthValues.append(column.form, view, rowsOf, count, column.values.segment, rows);
          copiedBytes += (long) column.form.byteWidth() * count;
        }
        case BOOLEAN -> {
          BooleanValues.append(packedBooleans, view, rowsOf, count, column.values.segment, rows);
          copiedBytes += packedBooleans ? (count + 7) / 8 : count;
        }
        case INTERNAL_ID -> {
          InternalIdValues.append(
              view, rowsOf, count, column.values.segment, column.offsets.segment, rows);
          copiedBytes += 16L * count;
        }
        case UTF8 -> appendStrings(column, view, rowsOf, count);
        case LIST, FIXED_LIST, STRUCT, DENSE_UNION ->
            copiedBytes +=
                column.nested.append(view, rowsOf, 0, count, store(column), Math.toIntExact(rows));
      }
    }
    rows += count;
    dropStoreViews();
    recordAppended(copiedBytes - before);
  }

  @Override
  public long appendElement(VectorView values, int position) {
    if (elementViews == null) {
      elementViews = new VectorView[1];
      elementPositions = new int[][] {new int[1]};
      elementRows = new long[1];
    }
    elementViews[0] = values;
    elementPositions[0][0] = position;
    append(elementViews, FIRST_CHUNK, elementPositions, 1);
    elementViews[0] = null;
    return rows - 1;
  }

  @Override
  public long copyElement(ElementStore source, long row) {
    if (elementRows == null) {
      elementViews = new VectorView[1];
      elementPositions = new int[][] {new int[1]};
      elementRows = new long[1];
    }
    elementRows[0] = row;
    appendRows((RowBuffer) source, elementRows, 1);
    return rows - 1;
  }

  @Override
  public VectorView elementView() {
    return nestedView(0);
  }

  private void recordAppended(long bytes) {
    if (!deferCopies) {
      metrics.recordCopy(CopyReason.RESULT, bytes);
      return;
    }
    pendingCopies += bytes;
    if (pendingCopies >= COPY_FLUSH_BYTES) {
      flushCopies();
    }
  }

  /**
   * Adds the appended bytes not yet recorded to the shared memory metrics; called by the writer
   * when it hands the buffer on, and by {@link #close()}.
   */
  public void flushCopies() {
    if (pendingCopies > 0) {
      metrics.recordCopy(CopyReason.RESULT, pendingCopies);
      pendingCopies = 0;
    }
  }

  /**
   * Sets the validity bits of the appended rows; the bits of rows not yet appended are zero. A view
   * without nulls fills the run at once, and a nullable view collects each target byte's bits in a
   * register and ORs it in once.
   */
  private void appendValidity(Column column, VectorView view, int[] rowsOf, int count) {
    MemorySegment validity = column.validity.segment;
    if (count == 0) {
      return;
    }
    if (!view.mayHaveNulls()) {
      Validity.fillRange(validity, rows, rows + count, true);
      return;
    }
    long target = rows;
    long pendingByte = target >>> 3;
    int pending = 0;
    for (int i = 0; i < count; i++, target++) {
      long at = target >>> 3;
      if (at != pendingByte) {
        orByte(validity, pendingByte, pending);
        pendingByte = at;
        pending = 0;
      }
      if (view.isValid(rowsOf[i])) {
        pending |= 1 << (int) (target & 7);
      }
    }
    orByte(validity, pendingByte, pending);
  }

  private static void orByte(MemorySegment bitmap, long at, int bits) {
    if (bits != 0) {
      bitmap.set(ValueLayout.JAVA_BYTE, at, (byte) (bitmap.get(ValueLayout.JAVA_BYTE, at) | bits));
    }
  }

  private void appendStrings(Column column, VectorView view, int[] rowsOf, int count) {
    long total = Utf8Values.byteCount(view, rowsOf, count);
    ensureBytes(column, MemorySizes.checkedAdd(column.bytesUsed, total));
    long cursor =
        Utf8Values.append(
            view,
            rowsOf,
            count,
            column.bytes.segment,
            column.offsets.segment,
            rows,
            column.bytesUsed);
    copiedBytes += total + 8L * count;
    column.bytesUsed = cursor;
  }

  /**
   * Copies rows {@code [start, start + count)} of every column into {@code vectors[c]} rows {@code
   * [0, count)}, nested columns through the buffer's own operations: for a single reader.
   */
  public long copyRows(long start, int count, ValueVector[] vectors) {
    return copyRows(start, count, vectors, null);
  }

  /**
   * The nested operations one reading worker passes to {@link #copyRows(long, int, ValueVector[],
   * NestedValues[])}: one per nested column of {@code layouts}, {@code null} for the others, owned
   * and closed by that worker. A finalized buffer is read by several workers at once, and nested
   * operations hold traversal scratch, so concurrent readers never share the buffer's own.
   */
  public static NestedValues[] readers(List<VectorLayout> layouts, MemoryGovernor governor) {
    NestedValues[] readers = new NestedValues[layouts.size()];
    try {
      for (int c = 0; c < readers.length; c++) {
        if (ValueForm.of(layouts.get(c)).nested()) {
          readers[c] = new NestedValues(layouts.get(c), governor);
        }
      }
    } catch (RuntimeException | Error failure) {
      RuntimeException closing = closeReaders(readers, null);
      if (closing != null) {
        failure.addSuppressed(closing);
      }
      throw failure;
    }
    return readers;
  }

  /** Closes {@link #readers}, recording a failure after {@code primary} instead of throwing it. */
  public static RuntimeException closeReaders(NestedValues[] readers, RuntimeException primary) {
    for (NestedValues reader : readers) {
      primary = Cleanup.close(reader, primary);
    }
    return primary;
  }

  /**
   * {@link #copyRows(long, int, ValueVector[])} with nested columns copied through the calling
   * worker's {@code readers} from {@link #readers}, or the buffer's own when {@code null}.
   */
  public long copyRows(long start, int count, ValueVector[] vectors, NestedValues[] readers) {
    long copied = copyRowsUnrecorded(start, count, vectors, readers);
    metrics.recordCopy(CopyReason.RESULT, copied);
    return copied;
  }

  /**
   * {@link #copyRows(long, int, ValueVector[], NestedValues[])} without adding the copied bytes to
   * the shared memory metrics: a reader that copies a few rows per call sums them worker-locally
   * and records the sum itself, so the shared counter is not updated per row.
   */
  public long copyRowsUnrecorded(
      long start, int count, ValueVector[] vectors, NestedValues[] readers) {
    long copied = 0;
    for (int c = 0; c < columns.length; c++) {
      // A scan of some columns only (an expressions scan) passes no vector for others.
      if (vectors[c] == null) {
        continue;
      }
      Column column = columns[c];
      switch (column.form) {
        case FIXED_1, FIXED_2, FIXED_4, FIXED_8, FIXED_16 -> {
          FixedWidthValues.copyRange(
              column.form,
              column.values.segment,
              column.validity.segment,
              start,
              count,
              vectors[c]);
          copied += (long) column.form.byteWidth() * count;
        }
        case BOOLEAN -> {
          BooleanValues.copyRange(
              packedBooleans,
              column.values.segment,
              column.validity.segment,
              start,
              count,
              vectors[c]);
          copied += packedBooleans ? (count + 7) / 8 : count;
        }
        case INTERNAL_ID -> {
          InternalIdValues.copyRange(
              column.values.segment,
              column.offsets.segment,
              column.validity.segment,
              start,
              count,
              vectors[c]);
          copied += 16L * count;
        }
        case UTF8 -> {
          Utf8Values.copyRange(
              column.bytes.segment,
              column.offsets.segment,
              column.validity.segment,
              start,
              count,
              vectors[c]);
          copied += Utf8Values.storedRangeByteCount(column.offsets.segment, start, count);
          copied += 4L * count;
        }
        case LIST, FIXED_LIST, STRUCT, DENSE_UNION ->
            copied +=
                (readers == null ? column.nested : readers[c])
                    .appendRange(
                        column.store.storeView(), Math.toIntExact(start), count, vectors[c], 0);
      }
    }
    copiedBytes += copied;
    return copied;
  }

  /**
   * Copies rows {@code rows[from..from + count)} of every column, in that order and repeats
   * allowed, into {@code vectors[c]} rows {@code [outRow, outRow + count)}; returns the bytes
   * copied. Successive calls for one batch append at ascending {@code outRow}, as the UTF-8 append
   * protocol requires.
   */
  public long copyRows(long[] rows, int from, int count, ValueVector[] vectors, int outRow) {
    return copyRows(rows, from, count, vectors, outRow, null);
  }

  /**
   * {@link #copyRows(long[], int, int, ValueVector[], int)} with nested columns gathered through
   * the calling worker's {@code readers} from {@link #readers}, or the buffer's own when {@code
   * null}; a column whose vector is {@code null} is skipped (an intersect build's ID column, which
   * another build writes).
   */
  public long copyRows(
      long[] rows, int from, int count, ValueVector[] vectors, int outRow, NestedValues[] readers) {
    long copied = 0;
    for (int c = 0; c < columns.length; c++) {
      if (vectors[c] == null) {
        continue;
      }
      Column column = columns[c];
      switch (column.form) {
        case FIXED_1, FIXED_2, FIXED_4, FIXED_8, FIXED_16 -> {
          FixedWidthValues.gather(
              column.form,
              column.values.segment,
              column.validity.segment,
              rows,
              from,
              count,
              vectors[c],
              outRow);
          copied += (long) column.form.byteWidth() * count;
        }
        case BOOLEAN -> {
          BooleanValues.gather(
              packedBooleans,
              column.values.segment,
              column.validity.segment,
              rows,
              from,
              count,
              vectors[c],
              outRow);
          copied += count;
        }
        case INTERNAL_ID -> {
          InternalIdValues.gather(
              column.values.segment,
              column.offsets.segment,
              column.validity.segment,
              rows,
              from,
              count,
              vectors[c],
              outRow);
          copied += 16L * count;
        }
        case UTF8 -> {
          Utf8Values.gather(
              column.bytes.segment,
              column.offsets.segment,
              column.validity.segment,
              rows,
              from,
              count,
              vectors[c],
              outRow);
          copied += Utf8Values.storedByteCount(column.offsets.segment, rows, from, count);
          copied += 4L * count;
        }
        case LIST, FIXED_LIST, STRUCT, DENSE_UNION ->
            copied +=
                (readers == null ? column.nested : readers[c])
                    .gather(column.store, rows, from, count, vectors[c], outRow);
      }
    }
    copiedBytes += copied;
    metrics.recordCopy(CopyReason.RESULT, copied);
    return copied;
  }

  /**
   * Appends rows {@code rows[0..count)} of {@code source}, a buffer of the same column kinds and
   * widths, in that order: the compaction of sort state, recorded as an explicit compaction.
   */
  public void appendRows(RowBuffer source, long[] rows, int count) {
    if (source.columns.length != columns.length) {
      throw new IllegalArgumentException("row buffers differ in column count");
    }
    ensureRows(count);
    long copied = 0;
    for (int c = 0; c < columns.length; c++) {
      Column column = columns[c];
      Column in = source.columns[c];
      if (in.form != column.form) {
        throw new IllegalArgumentException("row buffers differ in column " + c);
      }
      MemorySegment validityIn = in.validity.segment;
      MemorySegment validityOut = column.validity.segment;
      for (int i = 0; i < count; i++) {
        if (Validity.isValid(validityIn, rows[i])) {
          Validity.setValid(validityOut, this.rows + i);
        }
      }
      switch (column.form) {
        case FIXED_1, FIXED_2, FIXED_4, FIXED_8, FIXED_16 -> {
          FixedWidthValues.appendRows(
              column.form, in.values.segment, rows, count, column.values.segment, this.rows);
          copied += (long) column.form.byteWidth() * count;
        }
        case BOOLEAN -> {
          BooleanValues.appendRows(
              packedBooleans, in.values.segment, rows, count, column.values.segment, this.rows);
          copied += count;
        }
        case INTERNAL_ID -> {
          InternalIdValues.appendRows(
              in.values.segment,
              in.offsets.segment,
              rows,
              count,
              column.values.segment,
              column.offsets.segment,
              this.rows);
          copied += 16L * count;
        }
        case UTF8 -> {
          MemorySegment ends = in.offsets.segment;
          long total = 0;
          for (int i = 0; i < count; i++) {
            total += Utf8Values.end(ends, rows[i]) - Utf8Values.start(ends, rows[i]);
          }
          ensureBytes(column, MemorySizes.checkedAdd(column.bytesUsed, total));
          column.bytesUsed =
              Utf8Values.appendRows(
                  in.bytes.segment,
                  ends,
                  rows,
                  count,
                  column.bytes.segment,
                  column.offsets.segment,
                  this.rows,
                  column.bytesUsed);
          copied += total + 8L * count;
        }
        case LIST, FIXED_LIST, STRUCT, DENSE_UNION ->
            copied +=
                column.nested.gather(
                    in.store, rows, 0, count, store(column), Math.toIntExact(this.rows));
      }
    }
    this.rows += count;
    dropStoreViews();
    copiedBytes += copied;
    metrics.recordCompaction(count, copied);
  }

  /** The field metadata key of a spilled column's logical type, when the writer knows it. */
  static final String LOGICAL_TYPE_KEY = "ladybug4j.logicalType";

  private static final MemorySegment NO_BUFFER = MemorySegment.NULL;

  /**
   * Adds the fields of a hash-table buffer's columns in a spill file, named {@code prefix} plus the
   * column index: fixed widths as integers or fixed-size binaries, a bit-packed Boolean, a string
   * over the buffer's {@code int64} offsets, an internal ID as a struct of {@code table} and {@code
   * offset}, and a nested column holding the column's validity whose one child is its store's tree.
   * Each field records its layout, and its logical type when {@code types} is not {@code null}.
   */
  public static void addSpillFields(
      SpillSchema.Builder schema,
      String prefix,
      List<VectorLayout> layouts,
      List<LogicalType> types) {
    for (int c = 0; c < layouts.size(); c++) {
      VectorLayout layout = layouts.get(c);
      String name = prefix + c;
      switch (ValueForm.of(layout)) {
        case FIXED_1, FIXED_2, FIXED_4, FIXED_8, FIXED_16 ->
            schema.fixed(name, layout.byteWidth(), true);
        case BOOLEAN -> schema.bool(name);
        case UTF8 -> schema.largeUtf8(name);
        case INTERNAL_ID -> schema.internalId(name);
        case LIST, FIXED_LIST, STRUCT, DENSE_UNION -> schema.nested(name, layout);
      }
      schema.metadata(SpillVectors.LAYOUT_KEY, layout.toString());
      if (types != null) {
        schema.metadata(LOGICAL_TYPE_KEY, types.get(c).toString());
      }
    }
  }

  /**
   * Appends the field nodes and buffers of every row of this bit-packed buffer (a hash table's or a
   * spillable accumulate's) in the form of {@link #spillFields}; the buffers are slices of this
   * buffer's own segments. Clears validity bits past the last row in place.
   */
  public void describe(List<SpillBatch.FieldNode> nodes, List<MemorySegment> buffers) {
    if (!packedBooleans) {
      throw new IllegalStateException("only a buffer of bit-packed Booleans is spilled");
    }
    long bitmap = (rows + 7) >>> 3;
    for (Column column : columns) {
      MemorySegment validity = column.validity.segment.asSlice(0, bitmap);
      nodes.add(
          new SpillBatch.FieldNode(rows, SpillVectors.clearTailAndCountNulls(validity, rows)));
      buffers.add(validity);
      switch (column.form) {
        case FIXED_1, FIXED_2, FIXED_4, FIXED_8, FIXED_16 ->
            buffers.add(column.values.segment.asSlice(0, rows * column.form.byteWidth()));
        case BOOLEAN -> buffers.add(column.values.segment.asSlice(0, bitmap));
        case UTF8 -> {
          MemorySegment offsets = column.offsets.segment.asSlice(0, (rows + 1) << 3);
          buffers.add(offsets);
          long end = offsets.get(NativeLayouts.LE_LONG, rows << 3);
          buffers.add(end == 0 ? NO_BUFFER : column.bytes.segment.asSlice(0, end));
        }
        case INTERNAL_ID -> {
          nodes.add(new SpillBatch.FieldNode(rows, 0));
          buffers.add(NO_BUFFER);
          buffers.add(column.values.segment.asSlice(0, rows << 3));
          nodes.add(new SpillBatch.FieldNode(rows, 0));
          buffers.add(NO_BUFFER);
          buffers.add(column.offsets.segment.asSlice(0, rows << 3));
        }
        case LIST, FIXED_LIST, STRUCT, DENSE_UNION ->
            SpillVectors.describe(
                column.store, column.layout, Math.toIntExact(rows), nodes, buffers);
      }
    }
  }

  /**
   * A hash-table buffer of {@code rows} rows restored from the next nodes and buffers of {@code
   * cursor}, written by {@link #describe}: every buffer is copied into a spillable owner of its own
   * leased from {@code governor} in {@code scope}, and nested stores are adopted, which validates
   * them. The buffer is read only; it never grows.
   *
   * @throws SpillException if the batch does not hold the columns' nodes and buffers
   */
  public static RowBuffer restore(
      List<VectorLayout> layouts,
      long rows,
      SpillVectors.BatchCursor cursor,
      MemoryGovernor governor,
      MemoryScope scope) {
    RowBuffer buffer =
        new RowBuffer(
            layouts,
            governor,
            scope,
            governor.metrics(),
            Math.max(1, rows),
            INITIAL_STRING_BYTES,
            true,
            false,
            null,
            false);
    try {
      int count = Math.toIntExact(rows);
      for (Column column : buffer.columns) {
        cursor.node(rows);
        own(column.validity, SpillVectors.copyValidity(cursor.buffer(), count, governor, scope));
        switch (column.form) {
          case FIXED_1, FIXED_2, FIXED_4, FIXED_8, FIXED_16, BOOLEAN ->
              own(column.values, SpillVectors.copy(cursor.buffer(), governor, scope));
          case UTF8 -> {
            MemorySegment offsets = cursor.buffer();
            own(column.offsets, SpillVectors.copy(offsets, governor, scope));
            own(column.bytes, SpillVectors.copy(cursor.buffer(), governor, scope));
            column.bytesUsed = offsets.get(NativeLayouts.LE_LONG, rows << 3);
          }
          case INTERNAL_ID -> {
            cursor.node(rows);
            cursor.buffer();
            own(column.values, SpillVectors.copy(cursor.buffer(), governor, scope));
            cursor.node(rows);
            cursor.buffer();
            own(column.offsets, SpillVectors.copy(cursor.buffer(), governor, scope));
          }
          case LIST, FIXED_LIST, STRUCT, DENSE_UNION ->
              column.store = SpillVectors.restore(column.layout, count, cursor, governor, scope);
        }
      }
      buffer.rows = rows;
      buffer.capacity = rows;
      buffer.flatBytes = buffer.flatBytesByWalk();
      return buffer;
    } catch (IndexOutOfBoundsException malformed) {
      RuntimeException cleanup = Cleanup.close(buffer, null);
      SpillException failure =
          new SpillException("a spilled row buffer is malformed: " + malformed, malformed);
      if (cleanup != null) {
        failure.addSuppressed(cleanup);
      }
      throw failure;
    } catch (RuntimeException | Error failure) {
      RuntimeException cleanup = Cleanup.close(buffer, null);
      if (cleanup != null) {
        failure.addSuppressed(cleanup);
      }
      throw failure;
    }
  }

  private static void own(Buffer buffer, MemoryOwner owner) {
    BufferLease lease;
    try {
      lease = owner.lease();
    } catch (RuntimeException | Error failure) {
      owner.close();
      throw failure;
    }
    buffer.owner = owner;
    buffer.lease = lease;
    buffer.segment = lease.segment();
    buffer.offset = 0;
    buffer.borrowed = false;
  }

  /** The value form of column {@code column}. */
  public ValueForm form(int column) {
    return columns[column].form;
  }

  /** The storage width in bytes of a column; see {@link ValueForm#byteWidth()}. */
  int width(int column) {
    return columns[column].form.byteWidth();
  }

  /**
   * The materialized value tree of nested column {@code column}: a canonical, base-zero store whose
   * rows are this buffer's rows, or {@code null} before the first row. Borrowed: the buffer owns
   * and closes it.
   */
  public ValueVector nestedStore(int column) {
    Column c = columns[column];
    if (!c.form.nested()) {
      throw new IllegalStateException("column " + column + " is " + c.form + ", not nested");
    }
    return c.store;
  }

  /** The shared nested operations of nested column {@code column}. */
  public NestedValues nestedValues(int column) {
    Column c = columns[column];
    if (!c.form.nested()) {
      throw new IllegalStateException("column " + column + " is " + c.form + ", not nested");
    }
    return c.nested;
  }

  /**
   * The read view of nested column {@code column}'s store over this buffer's rows, created once
   * after each change and reused, so stored-side hashing and key comparison allocate no view per
   * value. Valid until the next append, row move, or growth. Borrowed: never retain it.
   *
   * @throws IllegalStateException for a scalar column, or before the column's first row
   */
  public VectorView nestedView(int column) {
    Column c = columns[column];
    ValueVector store = nestedStore(column);
    if (store == null) {
      throw new IllegalStateException("nested column " + column + " holds no rows");
    }
    VectorView view = c.storeView;
    if (view == null) {
      view = store.storeView();
      c.storeView = view;
    }
    return view;
  }

  /**
   * Creates every nested store view now, so readers on other threads find them prepared. Called
   * once a buffer stops changing, before it is shared.
   */
  public void prepareNestedViews() {
    for (int c = 0; c < columns.length; c++) {
      if (columns[c].store != null) {
        nestedView(c);
      }
    }
  }

  private void dropStoreViews() {
    for (Column column : columns) {
      column.storeView = null;
    }
  }

  /**
   * The values segment of a column: fixed-width values, one byte or, in a hash-table buffer, one
   * bit per Boolean, or the table IDs of an internal-ID column. Valid until the next append that
   * grows the buffer.
   */
  public MemorySegment values(int column) {
    return columns[column].values.segment;
  }

  /** The node offsets of an internal-ID column, or the int64 end offsets of a string column. */
  public MemorySegment offsets(int column) {
    return columns[column].offsets.segment;
  }

  /** The UTF-8 bytes of a string column. */
  public MemorySegment bytes(int column) {
    return columns[column].bytes.segment;
  }

  /** The Arrow-polarity validity bitmap of a column. */
  public MemorySegment validity(int column) {
    return columns[column].validity.segment;
  }

  /** The bytes used by a string column. */
  public long stringBytes(int column) {
    return columns[column].bytesUsed;
  }

  /**
   * One publication retain of {@code column}'s buffer of {@code part}, taken from the buffer's
   * lease, or {@code null} when the column has no such buffer. The buffer starts at the returned
   * offset of the retained allocation: zero for an owned buffer, the slice offset for a borrowed
   * one.
   */
  public Published retainForPublication(int column, Part part) {
    Buffer buffer = buffer(columns[column], part);
    return buffer.lease == null
        ? null
        : new Published(buffer.lease.retainForPublication(), buffer.offset);
  }

  /**
   * A publication retain of one column buffer and the buffer's offset in the retained allocation.
   * The receiver exports ranges starting at {@code offset} and closes the retain exactly once.
   */
  public record Published(PublicationRetain retain, long offset) {}

  /** The current segment of {@code column}'s buffer of {@code part}, or {@code null}. */
  public MemorySegment segment(int column, Part part) {
    return buffer(columns[column], part).segment;
  }

  private static Buffer buffer(Column column, Part part) {
    return switch (part) {
      case VALIDITY -> column.validity;
      case VALUES -> column.values;
      case OFFSETS -> column.offsets;
      case BYTES -> column.bytes;
    };
  }

  /** The buffers of a column; which of them a kind allocates is listed on {@link #values}. */
  public enum Part {
    VALIDITY,
    VALUES,
    OFFSETS,
    BYTES
  }

  /**
   * The governed bytes this buffer owns, over every column buffer, nested store, and nested
   * traversal scratch; borrowed slices count with their lender.
   */
  public long allocatedBytes() {
    if (!hasNested) {
      return flatBytes;
    }
    long total = flatBytes;
    for (Column column : columns) {
      if (column.store != null) {
        // A chunk tree's borrowed members are the chunk's bytes, counted with its owner.
        total += column.store.ownedTreeBytes();
      }
      if (column.nested != null && !column.lentNested) {
        total += column.nested.accountedScratchBytes();
      }
    }
    return total;
  }

  /** {@link #allocatedBytes()} recomputed from every buffer; a check of the running sum. */
  public long allocatedBytesByWalk() {
    long total = flatBytesByWalk();
    for (Column column : columns) {
      if (column.store != null) {
        total += column.store.ownedTreeBytes();
      }
      if (column.nested != null && !column.lentNested) {
        total += column.nested.accountedScratchBytes();
      }
    }
    return total;
  }

  private long flatBytesByWalk() {
    long total = firstLease == null ? 0 : firstLease.segment().byteSize();
    for (Column column : columns) {
      total += size(column.values) + size(column.offsets) + size(column.bytes);
      total += size(column.validity);
    }
    return total;
  }

  private static long size(Buffer buffer) {
    return buffer.segment == null || buffer.borrowed ? 0 : buffer.segment.byteSize();
  }

  /** The Boolean value of a Boolean column's row, one byte or one bit per row. */
  public boolean booleanAt(long row, int column) {
    return BooleanValues.at(packedBooleans, columns[column].values.segment, row);
  }

  public boolean isNull(long row, int column) {
    return !Validity.isValid(columns[column].validity.segment, row);
  }

  public long getFixed(long row, int column) {
    Column c = columns[column];
    return switch (c.form) {
      case FIXED_1, FIXED_2, FIXED_4, FIXED_8 ->
          FixedWidthValues.longAt(c.form, c.values.segment, row);
      case BOOLEAN -> booleanAt(row, column) ? 1 : 0;
      case FIXED_16, UTF8, INTERNAL_ID, LIST, FIXED_LIST, STRUCT, DENSE_UNION ->
          throw new IllegalStateException("column " + column + " is " + c.form);
    };
  }

  /** The low 64 bits of a 16-byte {@code INT128} value. */
  long int128LowAt(long row, int column) {
    return FixedWidthValues.int128LowAt(int128Values(column), row);
  }

  /** The high 64 bits, sign included, of a 16-byte {@code INT128} value. */
  long int128HighAt(long row, int column) {
    return FixedWidthValues.int128HighAt(int128Values(column), row);
  }

  private MemorySegment int128Values(int column) {
    Column c = columns[column];
    if (c.form != ValueForm.FIXED_16) {
      throw new IllegalStateException("column " + column + " has no 16-byte values");
    }
    return c.values.segment;
  }

  public long tableIdAt(long row, int column) {
    return InternalIdValues.tableIdAt(columns[column].values.segment, row);
  }

  public long offsetAt(long row, int column) {
    return InternalIdValues.offsetAt(columns[column].offsets.segment, row);
  }

  public byte[] bytesAt(long row, int column) {
    Column c = columns[column];
    long start = Utf8Values.start(c.offsets.segment, row);
    long end = Utf8Values.end(c.offsets.segment, row);
    return c.bytes.segment.asSlice(start, end - start).toArray(ValueLayout.JAVA_BYTE);
  }

  private void ensureRows(long more) {
    long needed = MemorySizes.checkedAdd(rows, more);
    if (needed <= capacity) {
      return;
    }
    if (borrowedRegion) {
      throw new IllegalStateException(
          needed + " rows exceed the fixed capacity " + capacity + " of a hash-table chunk");
    }
    long next = Math.max(initialRows, capacity);
    while (next < needed) {
      next = MemorySizes.checkedMultiply(next, 2);
    }
    // Every new size is checked; sizes derived from the old capacity are smaller, hence in range.
    long validityBytes =
        MemorySizes.checkedMultiply(MemorySizes.checkedAdd(next, 63) / 64, Long.BYTES);
    long eightByteValues = MemorySizes.checkedMultiply(next, Long.BYTES);
    long stringOffsets = MemorySizes.checkedMultiply(MemorySizes.checkedAdd(next, 1), Long.BYTES);
    if (capacity == 0) {
      allocateFirstGroup(next, validityBytes, eightByteValues, stringOffsets);
    }
    for (Column column : columns) {
      grow(column.validity, validityBytes, (capacity + 63) / 64 * 8);
      switch (column.form) {
        case FIXED_1, FIXED_2, FIXED_4, FIXED_8, FIXED_16 -> {
          int width = column.form.byteWidth();
          grow(column.values, MemorySizes.checkedMultiply(next, width), capacity * width);
        }
        case BOOLEAN ->
            grow(
                column.values,
                packedBooleans ? validityBytes : next,
                packedBooleans ? (capacity + 63) / 64 * 8 : capacity);
        case INTERNAL_ID -> {
          grow(column.values, eightByteValues, capacity * 8);
          grow(column.offsets, eightByteValues, capacity * 8);
        }
        case UTF8 -> {
          grow(column.offsets, stringOffsets, capacity == 0 ? 0 : (capacity + 1) * 8);
          if (column.bytes.segment == null) {
            grow(column.bytes, Math.max(initialStringBytes, 64), 0);
          }
        }
        case LIST, FIXED_LIST, STRUCT, DENSE_UNION -> {
          if (column.store != null) {
            column.store.ensureDomainCapacity(Math.toIntExact(next));
          }
        }
      }
    }
    capacity = next;
    dropStoreViews();
  }

  /**
   * The nested store of {@code column}, created on the first rows with this buffer's row capacity
   * and child domains of the same initial size; later growth follows {@link #ensureRows}.
   */
  private ValueVector store(Column column) {
    if (column.store == null) {
      int rowsCapacity = Math.toIntExact(capacity);
      column.store =
          NestedValues.newStore(column.layout, rowsCapacity, rowsCapacity, governor, scope);
    }
    return column.store;
  }

  private void ensureBytes(Column column, long needed) {
    if (column.bytes.segment == null) {
      // A chunk buffer's string bytes start on the first append that needs them.
      long first = Math.max(initialStringBytes, 64);
      while (first < needed) {
        first = MemorySizes.checkedMultiply(first, 2);
      }
      grow(column.bytes, first, 0);
      return;
    }
    long size = column.bytes.segment.byteSize();
    if (needed <= size) {
      return;
    }
    long next = size;
    while (next < needed) {
      next = MemorySizes.checkedMultiply(next, 2);
    }
    grow(column.bytes, next, column.bytesUsed);
  }

  /**
   * Replaces {@code buffer} with a zeroed one of at least {@code bytes}, carrying {@code used}
   * bytes over. The request is rounded to the capacity the allocator hands out, which the governor
   * reserves anyway, so the buffer uses the whole reservation.
   */
  private void grow(Buffer buffer, long bytes, long used) {
    if (buffer.borrowed && buffer.segment != null && buffer.segment.byteSize() >= bytes) {
      // A slice of the first group that already holds the request.
      return;
    }
    long rounded = MemorySizes.roundedAllocationBytes(bytes);
    ScratchBuffers.Allocation allocation =
        buffer.segment == null
            ? ScratchBuffers.allocate(rounded, governor, scope)
            : ScratchBuffers.allocateGrown(rounded, governor, scope);
    MemoryOwner owner = allocation.owner();
    BufferLease lease = allocation.lease();
    MemorySegment segment = lease.segment();
    if (buffer.segment != null && used > 0) {
      MemorySegment.copy(buffer.segment, 0, segment, 0, used);
      metrics.recordCopy(CopyReason.GROW, used);
    }
    boolean leftFirstGroup = buffer.borrowed && buffer.lease == firstLease;
    flatBytes -= size(buffer);
    release(buffer);
    buffer.owner = owner;
    buffer.lease = lease;
    buffer.segment = segment;
    buffer.offset = 0;
    buffer.borrowed = false;
    flatBytes += segment.byteSize();
    if (leftFirstGroup && --firstMembers == 0) {
      closeFirstGroup();
    }
  }

  private void closeFirstGroup() {
    if (firstLease != null) {
      flatBytes -= firstLease.segment().byteSize();
      firstLease.close();
      firstOwner.close();
      firstLease = null;
      firstOwner = null;
    }
  }

  /**
   * Allocates the first buffers of every non-nested column, for {@code rows} rows, as one buffer
   * group, so a buffer that never grows costs no owner of its own; a result batch then publishes
   * one owner arena instead of one per column buffer. Keeps separate buffers when the group's
   * rounding would cost more bytes than the separate buffers' ({@link MemorySizes#groupFits}): a
   * group rounds up once where separate buffers round up each, so string columns, whose 2049
   * offsets alone round 16 KiB up to 32 KiB, group; a fixed-width column of 2048 rows, whose values
   * fill a power of two exactly, does not.
   */
  private void allocateFirstGroup(
      long rows, long validityBytes, long eightByteValues, long stringOffsets) {
    long[] sizes = new long[4 * columns.length];
    Buffer[] buffers = new Buffer[sizes.length];
    int n = 0;
    for (Column column : columns) {
      if (column.form.nested()) {
        continue;
      }
      buffers[n] = column.validity;
      sizes[n++] = validityBytes;
      switch (column.form) {
        case FIXED_1, FIXED_2, FIXED_4, FIXED_8, FIXED_16 -> {
          buffers[n] = column.values;
          sizes[n++] = MemorySizes.checkedMultiply(rows, column.form.byteWidth());
        }
        case BOOLEAN -> {
          buffers[n] = column.values;
          sizes[n++] = packedBooleans ? validityBytes : rows;
        }
        case INTERNAL_ID -> {
          buffers[n] = column.values;
          sizes[n++] = eightByteValues;
          buffers[n] = column.offsets;
          sizes[n++] = eightByteValues;
        }
        case UTF8 -> {
          buffers[n] = column.offsets;
          sizes[n++] = stringOffsets;
          buffers[n] = column.bytes;
          sizes[n++] = Math.max(initialStringBytes, 64);
        }
        case LIST, FIXED_LIST, STRUCT, DENSE_UNION ->
            throw new AssertionError("nested columns are skipped above");
      }
    }
    if (n < 2) {
      return;
    }
    long[] members = Arrays.copyOf(sizes, n);
    if (!MemorySizes.groupFits(members)) {
      return;
    }
    long[] offsets = MemorySizes.groupOffsets(members);
    ScratchBuffers.Allocation allocation =
        ScratchBuffers.allocate(MemorySizes.roundedAllocationBytes(offsets[n]), governor, scope);
    firstOwner = allocation.owner();
    firstLease = allocation.lease();
    flatBytes += firstLease.segment().byteSize();
    for (int i = 0; i < n; i++) {
      borrow(buffers[i], firstLease, offsets[i], members[i]);
    }
    firstMembers = n;
  }

  private static void release(Buffer buffer) {
    if (buffer.borrowed) {
      buffer.lease = null;
      buffer.segment = null;
      return;
    }
    if (buffer.lease != null) {
      buffer.lease.close();
    }
    if (buffer.owner != null) {
      buffer.owner.close();
    }
    buffer.lease = null;
    buffer.owner = null;
    buffer.segment = null;
  }

  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    flushCopies();
    for (Column column : columns) {
      release(column.values);
      release(column.offsets);
      release(column.bytes);
      release(column.validity);
      if (column.store != null) {
        column.store.closeAndReleaseStorage();
        column.store = null;
        column.storeView = null;
      }
      if (column.nested != null && !column.lentNested) {
        column.nested.close();
      }
    }
    closeFirstGroup();
    flatBytes = 0;
  }
}
