package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.catalog.LogicalTypeFrame;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.CopyReason;
import io.github.semyonsinchenko.ladybug4j.common.memory.accounting.MemorySizes;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.NestedVectors;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.Validity;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanMetrics;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The reader of one native {@code LIST} or {@code ARRAY} column chunk at {@code v0.22.1} ({@code
 * src/storage/table/list_column.cpp}): per segment, a value-less parent row domain with an optional
 * null chunk, a {@code UINT32} size chunk, a {@code UINT64} end-offset chunk, and a child chunk of
 * the element type, which is itself a scalar, string, list, or array column. A row's elements are
 * the child positions {@code [end - size, end)} of its own segment's child chunk; native ranges
 * need not be consecutive or monotonic across rows, as checkpointed updates append rewritten lists.
 *
 * <p>A scan validates the whole morsel before writing any element: every selected non-null row's
 * unsigned size and end offset, {@code size <= end}, the end inside the segment's child values, an
 * array row's size against the declared size, and the total element count. A table column's scan
 * then preflights every referenced descendant range the same way, recursively, together with the
 * dictionary indexes and offsets of string elements and each nesting level's element total, so a
 * corrupt descendant fails the morsel before any payload is copied. It then decodes the element
 * ranges in row order into the output's child domain, merging each range that continues the
 * previous one into one decode (native's consecutive path) and decoding the others one by one
 * (native's gather path), and writes canonical base-zero monotonic int32 offsets. A null list
 * contributes no elements; a null array's fixed slots become masked null placeholders without a
 * native read. Preflight and decode walk element ranges in child batches of at most {@link
 * #CHILD_BATCH} elements and check cancellation before each.
 *
 * <p>Memory: sizes and end offsets go to the scan's governed decode scratch, one slot pair per
 * nesting depth; elements go to the output's governed child domain, grown geometrically and reused
 * across morsels. Nothing is allocated per row or per element.
 *
 * <p>Lifetime: one open scan ({@code WORKER_LOCAL}), like {@link Column}.
 */
final class ListColumn {

  /**
   * The most elements one preflight or decode call covers, so a range of any length observes
   * cancellation at bounded intervals, constant-codec fills included. A decode window of the
   * element column, independent of the vector capacity of the list's own batch.
   */
  static final int CHILD_BATCH = 2048;

  /** One segment: its rows, size and end-offset chunks, and element column. */
  private record Part(
      Column.Segment rows, Column sizes, Column ends, Column elements, long childRows) {}

  private final String location;
  private final VectorLayout layout;
  private final int arraySize;
  private final int depth;
  private final Part[] parts;
  private final DecodeScratch scratch;
  private final ScanMetrics metrics;
  // The scan's page pins, which the shared row segments read through.
  private final PagePins frames;
  private final Range run = new Range();
  // A table column's per-level descendant element totals of one morsel's preflight; else null.
  private final long[] descendants;

  /**
   * The preflight totals slot after the per-level element counts: the UTF-8 bytes of the morsel's
   * string elements. List and array nesting is linear, so a schema has at most one string domain.
   */
  static final int STRING_BYTES = Limits.MAX_NESTING_DEPTH + 2;

  private int lastPart;

  private ListColumn(
      String location,
      VectorLayout layout,
      int arraySize,
      int depth,
      Part[] parts,
      DecodeScratch scratch,
      ScanMetrics metrics,
      PagePins frames) {
    this.location = location;
    this.layout = layout;
    this.arraySize = arraySize;
    this.depth = depth;
    this.parts = parts;
    this.scratch = scratch;
    this.metrics = metrics;
    this.frames = frames;
    this.descendants = depth == 0 ? new long[STRING_BYTES + 1] : null;
    run.parts0InPlace = parts.length > 0 && parts[0].elements().decodesInPlace();
  }

  /**
   * Opens every segment's child chunks, recursively, before any page is read.
   *
   * @throws FormatException for a segment without list children, a nesting deeper than the contract
   *     limit, or segments that do not cover {@code expectedRows}
   */
  static ListColumn open(
      String tableName,
      int columnId,
      String columnName,
      LogicalTypeFrame type,
      StorageMetadata.ColumnChunk chunk,
      PagePins frames,
      DecodeScratch scratch,
      long expectedRows,
      ScanMetrics metrics,
      SupportEntry support,
      int depth) {
    String location = tableName + " column " + columnName;
    if (depth > Limits.MAX_NESTING_DEPTH) {
      throw new FormatException(location + ": list nesting deeper than the contract limit");
    }
    LogicalType full = type.type();
    int arraySize =
        full.extraTypeInfo() instanceof LogicalType.ArrayTypeInfo array
            ? (int) array.numElements()
            : -1;
    List<Part> parts = new ArrayList<>(chunk.segments().size());
    long start = 0;
    for (StorageMetadata.ColumnChunkData data : chunk.segments()) {
      StorageMetadata.ListChunkData children = data.listData();
      if (children == null) {
        throw new FormatException(data.sourceLocation() + ": list chunk carries no child chunks");
      }
      long rows = data.numValues();
      Column.Segment segment = Column.parentSegment(data, start, frames, metrics);
      Column sizes =
          Column.open(
              tableName,
              columnId,
              columnName + " size",
              children.sizeChunk().dataType(),
              single(chunk, children.sizeChunk()),
              frames,
              scratch,
              rows,
              metrics,
              StorageContracts.NODE_TABLE,
              depth);
      Column ends =
          Column.open(
              tableName,
              columnId,
              columnName + " offset",
              children.offsetChunk().dataType(),
              single(chunk, children.offsetChunk()),
              frames,
              scratch,
              rows,
              metrics,
              StorageContracts.NODE_TABLE,
              depth);
      StorageMetadata.ColumnChunkData elementData = children.dataChunk();
      Column elements =
          Column.open(
              tableName,
              columnId,
              columnName + "[]",
              elementData.dataType(),
              single(chunk, elementData),
              frames,
              scratch,
              elementData.numValues(),
              metrics,
              support,
              depth + 1);
      parts.add(new Part(segment, sizes, ends, elements, elementData.numValues()));
      start += rows;
    }
    if (start != expectedRows) {
      throw new FormatException(
          location + ": segments cover " + start + " rows but the chunk declares " + expectedRows);
    }
    return new ListColumn(
        location,
        NestedVectors.layoutOf(full),
        arraySize,
        depth,
        parts.toArray(new Part[0]),
        scratch,
        metrics,
        frames);
  }

  private static StorageMetadata.ColumnChunk single(
      StorageMetadata.ColumnChunk parent, StorageMetadata.ColumnChunkData data) {
    return new StorageMetadata.ColumnChunk(
        parent.enableCompression(), List.of(data), data.sourceLocation());
  }

  /** The execution layout: a list or fixed-size list of the element layout. */
  VectorLayout layout() {
    return layout;
  }

  /** Scans the ascending selected positions into output rows {@code [0, count)}. */
  void scan(int[] positions, int count, ValueVector output) {
    scan(positions, 0, count, output, 0);
  }

  /** Scans ascending selected positions into output rows from {@code outRow}. */
  void scanAt(int[] positions, int count, ValueVector output, int outRow) {
    scan(positions, 0, count, output, outRow);
  }

  /**
   * Scans the contiguous positions {@code [first, first + count)} into rows from {@code outRow}.
   */
  void scanRange(long first, int count, ValueVector output, int outRow) {
    scan(null, first, count, output, outRow);
  }

  /**
   * Writes {@code count} null placeholder rows from {@code outRow}; see {@link Column#writeNulls}.
   */
  void writeNulls(ValueVector output, int outRow, int count) {
    if (arraySize < 0) {
      int at = output.child(0).count();
      VectorView out = output.openWriteView(outRow, outRow + count);
      for (int i = 0; i <= count; i++) {
        out.setListOffset(i, at);
      }
      return;
    }
    ValueVector slots = output.child(0);
    requireSlotWindow(slots, outRow + count);
    parts[0].elements().writeNulls(slots, outRow * arraySize, count * arraySize);
  }

  private void scan(int[] positions, long rangeFirst, int count, ValueVector output, int outRow) {
    if (count == 0) {
      return;
    }
    VectorView out = output.openWriteView(outRow, outRow + count);
    if (out.layout().nullable()) {
      out.fillAllValid();
    }
    MemorySegment sizes = scratch.segment(DecodeScratch.listSizes(depth), (long) count * 4);
    MemorySegment ends = scratch.segment(DecodeScratch.listEnds(depth), (long) count * 8);
    MemorySegment validity = out.layout().nullable() ? out.validity() : null;
    long validityBase = out.base();
    if (decodeRows(positions, rangeFirst, count, validity, validityBase, sizes, ends)) {
      out.declareMayHaveNulls();
    }
    long total = validate(positions, rangeFirst, count, validity, validityBase, sizes, ends);
    // Nested columns scan only from their table column's write phase, which preflighted them.
    if (depth == 0 && parts[0].elements().preflights()) {
      Arrays.fill(descendants, 0);
      descendants[1] = total;
      preflightElements(
          positions, rangeFirst, count, validity, validityBase, sizes, ends, descendants);
      requireUtf8Representable(output, descendants[STRING_BYTES]);
    }
    if (arraySize < 0) {
      writeLists(positions, rangeFirst, count, out, sizes, ends, output, total);
    } else {
      writeArrays(positions, rangeFirst, count, out, sizes, ends, output, outRow);
    }
    metrics.recordBytesCopied(CopyReason.DECODE, (long) count * 4);
  }

  private static long position(int[] positions, long rangeFirst, int row) {
    return positions != null ? positions[row] : rangeFirst + row;
  }

  /**
   * Decodes the rows' sizes and end offsets and, into {@code validity} from bit {@code
   * validityBase}, their native nulls, segment run by contiguous run; returns whether any row is
   * null. Rows of segments without a null chunk keep their bits, which the caller filled valid.
   */
  private boolean decodeRows(
      int[] positions,
      long rangeFirst,
      int count,
      MemorySegment validity,
      long validityBase,
      MemorySegment sizes,
      MemorySegment ends) {
    boolean anyNull = false;
    int row = 0;
    while (row < count) {
      long first = position(positions, rangeFirst, row);
      Part part = part(first);
      long partEnd = part.rows().startValue() + part.rows().numValues();
      int runEnd = row + 1;
      while (runEnd < count
          && position(positions, rangeFirst, runEnd) == first + (runEnd - row)
          && first + (runEnd - row) < partEnd) {
        runEnd++;
      }
      int run = runEnd - row;
      long local = first - part.rows().startValue();
      part.sizes().decodeTo(local, run, sizes, (long) row * 4, 4);
      part.ends().decodeTo(local, run, ends, (long) row * 8, 8);
      if (part.rows().hasNulls()) {
        anyNull |=
            part.rows().decodeNulls(frames, metrics, local, run, validity, validityBase + row);
      }
      row = runEnd;
    }
    return anyNull;
  }

  private static boolean isValid(MemorySegment validity, long bit) {
    return validity == null || Validity.isValid(validity, bit);
  }

  /**
   * Validates every non-null row's range against its own segment's children and returns the
   * morsel's element count, counting a null array's masked slots.
   *
   * @throws FormatException naming the column, child path, segment source, and row of the first
   *     invalid range, before any element is written
   */
  private long validate(
      int[] positions,
      long rangeFirst,
      int count,
      MemorySegment validity,
      long validityBase,
      MemorySegment sizes,
      MemorySegment ends) {
    long total = 0;
    for (int row = 0; row < count; row++) {
      if (!isValid(validity, validityBase + row)) {
        total += Math.max(arraySize, 0);
        continue;
      }
      long position = position(positions, rangeFirst, row);
      Part part = part(position);
      long size = Integer.toUnsignedLong(sizes.get(NativeLayouts.LE_INT, (long) row * 4));
      long end = ends.get(NativeLayouts.LE_LONG, (long) row * 8);
      if (Long.compareUnsigned(end, part.childRows()) > 0) {
        throw invalid(
            part,
            position,
            "end offset "
                + Long.toUnsignedString(end)
                + " lies beyond the segment's "
                + part.childRows()
                + " child values");
      }
      if (size > end) {
        throw invalid(part, position, "size " + size + " exceeds its end offset " + end);
      }
      if (arraySize >= 0 && size != arraySize) {
        throw invalid(
            part, position, "array of " + size + " elements in a column of size " + arraySize);
      }
      total += size;
    }
    requireWithinVector(total);
    return total;
  }

  private void requireWithinVector(long total) {
    if (total > Limits.MAX_VECTOR_CAPACITY) {
      throw new UnsupportedFeatureException(
          StorageContracts.NODE_TABLE,
          location
              + ": one morsel holds "
              + total
              + " list elements, more than the vector limit "
              + Limits.MAX_VECTOR_CAPACITY);
    }
  }

  /**
   * Rejects a morsel whose string elements, appended after the output string domain's current
   * bytes, would pass the UTF-8 offset limit, before any payload is written. Every string leaf of
   * the output tree is checked against its own current domain, so a non-first leaf near the int32
   * limit fails deterministically. The preflight total is combined across leaves (a conservative
   * upper bound: a leaf can only hold fewer of those bytes than the whole morsel).
   */
  private void requireUtf8Representable(ValueVector output, long bytes) {
    verifyUtf8Domains(output, bytes, metrics.utf8OffsetLimit(), location);
  }

  /** {@link #requireUtf8Representable} over every {@code UTF8} node of {@code output}. */
  static void verifyUtf8Domains(ValueVector output, long bytes, long limit, String location) {
    if (bytes == 0) {
      return;
    }
    requireUtf8Domain(output, bytes, limit, location);
  }

  private static void requireUtf8Domain(ValueVector node, long bytes, long limit, String location) {
    if (node.layout().form() == VectorLayout.Form.UTF8) {
      long existing = node.count() == 0 ? 0 : node.utf8Offset(node.count());
      if (MemorySizes.checkedAdd(existing, bytes) > limit) {
        throw new UnsupportedFeatureException(
            StorageContracts.NODE_TABLE,
            location
                + ": one morsel holds "
                + bytes
                + " string element bytes after "
                + existing
                + " already in a leaf's output, more than the UTF-8 offset limit "
                + limit);
      }
    }
    for (int child = 0; child < node.childCount(); child++) {
      requireUtf8Domain(node.child(child), bytes, limit, location);
    }
  }

  private FormatException invalid(Part part, long position, String detail) {
    return new FormatException(
        location
            + " ("
            + part.rows().sourceLocation()
            + ") row "
            + (position - part.rows().startValue())
            + " of the segment: "
            + detail);
  }

  /**
   * Preflights the element ranges of the valid rows {@code [0, count)}, whose sizes and end offsets
   * sit in {@code sizes} and {@code ends} and are already validated: consecutive ranges of one
   * segment merge, and each merged range is checked by its element column in child batches, adding
   * to the per-level element totals of {@code levelTotals}.
   */
  private void preflightElements(
      int[] positions,
      long rangeFirst,
      int count,
      MemorySegment validity,
      long validityBase,
      MemorySegment sizes,
      MemorySegment ends,
      long[] levelTotals) {
    Part pending = null;
    long from = 0;
    long to = 0;
    for (int row = 0; row < count; row++) {
      if (!isValid(validity, validityBase + row)) {
        continue;
      }
      long size = Integer.toUnsignedLong(sizes.get(NativeLayouts.LE_INT, (long) row * 4));
      if (size == 0) {
        continue;
      }
      Part part = part(position(positions, rangeFirst, row));
      long stop = ends.get(NativeLayouts.LE_LONG, (long) row * 8);
      if (part == pending && stop - size == to) {
        to = stop;
        continue;
      }
      if (pending != null) {
        preflightRange(pending, from, (int) (to - from), levelTotals);
      }
      pending = part;
      from = stop - size;
      to = stop;
    }
    if (pending != null) {
      preflightRange(pending, from, (int) (to - from), levelTotals);
    }
  }

  private void preflightRange(Part part, long first, int count, long[] levelTotals) {
    Column elements = part.elements();
    for (int done = 0; done < count; done += CHILD_BATCH) {
      checkCancellation();
      elements.preflightRange(first + done, Math.min(CHILD_BATCH, count - done), levelTotals);
    }
  }

  /**
   * Validates the rows {@code [first, first + count)} of this nested column as its scan would,
   * without writing any output: their ranges, the running element total of their nesting level in
   * {@code levelTotals}, and recursively their own elements. Scratch is this depth's size, end and
   * preflight validity slots; the caller bounds {@code count} by {@link #CHILD_BATCH}.
   */
  void preflightRange(long first, int count, long[] levelTotals) {
    MemorySegment sizes = scratch.segment(DecodeScratch.listSizes(depth), (long) count * 4);
    MemorySegment ends = scratch.segment(DecodeScratch.listEnds(depth), (long) count * 8);
    MemorySegment validity =
        scratch.segment(DecodeScratch.listValidity(depth), ((long) count + 63) / 64 * 8);
    Validity.fillRange(validity, 0, count, true);
    decodeRows(null, first, count, validity, 0, sizes, ends);
    levelTotals[depth + 1] += validate(null, first, count, validity, 0, sizes, ends);
    requireWithinVector(levelTotals[depth + 1]);
    if (parts[0].elements().preflights()) {
      preflightElements(null, first, count, validity, 0, sizes, ends, levelTotals);
    }
  }

  /** Lists: elements appended after the child domain's current rows, then the offsets. */
  private void writeLists(
      int[] positions,
      long rangeFirst,
      int count,
      VectorView out,
      MemorySegment sizes,
      MemorySegment ends,
      ValueVector output,
      long total) {
    ValueVector values = output.child(0);
    int base = values.count();
    int end = Math.toIntExact(base + total);
    output.ensureChildCapacity(0, end);
    values.setBaseAndCount(0, end);
    run.reset(values);
    int cursor = base;
    out.setListOffset(0, cursor);
    for (int row = 0; row < count; row++) {
      if (out.isValid(row)) {
        int size = sizes.get(NativeLayouts.LE_INT, (long) row * 4);
        if (size != 0) {
          Part part = part(position(positions, rangeFirst, row));
          long stop = ends.get(NativeLayouts.LE_LONG, (long) row * 8);
          run.extend(this, part, stop - size, stop, values, cursor);
          cursor += size;
        }
      }
      out.setListOffset(row + 1, cursor);
    }
    run.flush(this, values);
  }

  /** Arrays: each row's fixed slots in row order, null rows as masked placeholders. */
  private void writeArrays(
      int[] positions,
      long rangeFirst,
      int count,
      VectorView out,
      MemorySegment sizes,
      MemorySegment ends,
      ValueVector output,
      int outRow) {
    ValueVector slots = output.child(0);
    requireSlotWindow(slots, outRow + count);
    VectorLayout.Form elementForm = slots.layout().form();
    if (elementForm == VectorLayout.Form.UTF8 || elementForm == VectorLayout.Form.LIST) {
      writePackedArrays(positions, rangeFirst, count, out, ends, slots, outRow);
      return;
    }
    run.reset(slots);
    for (int row = 0; row < count; row++) {
      int slot = (outRow + row) * arraySize;
      if (out.isValid(row)) {
        Part part = part(position(positions, rangeFirst, row));
        long stop = ends.get(NativeLayouts.LE_LONG, (long) row * 8);
        run.extend(this, part, stop - arraySize, stop, slots, slot);
      } else {
        run.extendNulls(this, slot, arraySize, slots);
      }
    }
    run.flush(this, slots);
  }

  /**
   * Arrays of offset-addressed elements, strings or lists: native stores no elements for a null
   * array, so the valid rows' elements decode packed in merged native runs from the batch's first
   * slot, and one backward pass then spreads their int32 offsets and validity to each row's fixed
   * slots, giving every null row's slots empty null values. Element bytes and descendants stay in
   * place; nothing is allocated per row.
   */
  private void writePackedArrays(
      int[] positions,
      long rangeFirst,
      int count,
      VectorView out,
      MemorySegment ends,
      ValueVector slots,
      int outRow) {
    int base = outRow * arraySize;
    run.reset(slots);
    int packed = base;
    int validRows = 0;
    for (int row = 0; row < count; row++) {
      if (out.isValid(row)) {
        Part part = part(position(positions, rangeFirst, row));
        long stop = ends.get(NativeLayouts.LE_LONG, (long) row * 8);
        run.extend(this, part, stop - arraySize, stop, slots, packed);
        packed += arraySize;
        validRows++;
      }
    }
    run.flush(this, slots);
    if (validRows == count) {
      return;
    }
    MemorySegment offsets = slots.offsetData();
    MemorySegment validity = slots.validityForCopy();
    int before = validRows;
    for (int row = count - 1; row >= 0; row--) {
      int target = base + row * arraySize;
      if (out.isValid(row)) {
        before--;
        int source = base + before * arraySize;
        for (int k = arraySize - 1; k >= 0; k--) {
          offsets.set(
              NativeLayouts.LE_INT,
              ((long) target + k + 1) << 2,
              offsets.get(NativeLayouts.LE_INT, ((long) source + k + 1) << 2));
          if (Validity.isValid(validity, (long) source + k)) {
            Validity.setValid(validity, (long) target + k);
          } else {
            Validity.setNull(validity, (long) target + k);
          }
        }
      } else {
        int empty = offsets.get(NativeLayouts.LE_INT, ((long) base + before * arraySize) << 2);
        for (int k = 0; k < arraySize; k++) {
          offsets.set(NativeLayouts.LE_INT, ((long) target + k + 1) << 2, empty);
          Validity.setNull(validity, (long) target + k);
        }
      }
    }
    slots.declareMayHaveNulls();
  }

  /**
   * Widens a fixed list's slot window to cover {@code rows} parent rows before slots are written.
   */
  private void requireSlotWindow(ValueVector slots, int rows) {
    int needed = Math.multiplyExact(rows, arraySize);
    if (slots.count() < needed) {
      slots.setBaseAndCount(0, needed);
    }
  }

  /**
   * One pending element range: consecutive ranges of one segment merge, and a range that does not
   * continue the pending one decodes the pending one first, so elements land in row order. Each
   * list column owns one, reused by every scan; a scan never reenters its own column.
   */
  private static final class Range {
    private Part part;
    private long first;
    private long end;
    private int outRow;
    private int nullRow;
    private int nullCount;
    // One write view of the elements per batch, for element columns that decode in place.
    private VectorView view;

    void reset(ValueVector values) {
      part = null;
      nullCount = 0;
      view = parts0InPlace && values.count() > 0 ? values.openWriteView(0, values.count()) : null;
    }

    private boolean parts0InPlace;

    void extend(ListColumn column, Part next, long from, long to, ValueVector values, int at) {
      flushNulls(column, values);
      if (part == next && from == end && at == outRow + (int) (end - first)) {
        end = to;
        return;
      }
      flush(column, values);
      part = next;
      first = from;
      end = to;
      outRow = at;
    }

    /** Pends {@code count} null placeholder slots from {@code at}, merging adjacent runs. */
    void extendNulls(ListColumn column, int at, int count, ValueVector values) {
      flushValues(column, values);
      if (nullCount > 0 && at == nullRow + nullCount) {
        nullCount += count;
        return;
      }
      flushNulls(column, values);
      nullRow = at;
      nullCount = count;
    }

    void flush(ListColumn column, ValueVector values) {
      flushValues(column, values);
      flushNulls(column, values);
    }

    private void flushValues(ListColumn column, ValueVector values) {
      if (part == null) {
        return;
      }
      column.decodeElements(part, first, (int) (end - first), values, outRow, view);
      part = null;
    }

    private void flushNulls(ListColumn column, ValueVector values) {
      if (nullCount == 0) {
        return;
      }
      Column elements = column.parts[0].elements();
      if (view != null) {
        elements.nullsInto(view, nullRow, nullCount);
      } else {
        elements.writeNulls(values, nullRow, nullCount);
      }
      nullCount = 0;
    }
  }

  private void decodeElements(
      Part part, long first, int count, ValueVector values, int outRow, VectorView view) {
    Column elements = part.elements();
    for (int done = 0; done < count; done += CHILD_BATCH) {
      checkCancellation();
      int step = Math.min(CHILD_BATCH, count - done);
      if (view != null) {
        elements.decodeRangeInto(view, outRow + done, first + done, step);
      } else {
        elements.scanRange(first + done, step, values, outRow + done);
      }
    }
  }

  /** Once per child batch, never per element. */
  private void checkCancellation() {
    metrics.recordChildBatch();
    if (Thread.currentThread().isInterrupted()) {
      throw ScanCancellation.interrupted(
          location + ": list scan interrupted between child batches");
    }
  }

  /**
   * Writes the validity of the rows at ascending chunk positions {@code positions[0, count)} into
   * bits {@code [0, count)} of {@code validity}, reading only the row segments' null chunks.
   */
  void validityAt(int[] positions, int count, MemorySegment validity) {
    int row = 0;
    while (row < count) {
      long first = positions[row];
      Part part = part(first);
      long partEnd = part.rows().startValue() + part.rows().numValues();
      int runEnd = row + 1;
      while (runEnd < count
          && positions[runEnd] == first + (runEnd - row)
          && first + (runEnd - row) < partEnd) {
        runEnd++;
      }
      Column.rowValidity(
          part.rows(),
          frames,
          metrics,
          first - part.rows().startValue(),
          runEnd - row,
          validity,
          row);
      row = runEnd;
    }
  }

  /** The part holding chunk position {@code position}; positions mostly ascend. */
  private Part part(long position) {
    Part cached = parts[lastPart];
    if (position >= cached.rows().startValue()
        && position < cached.rows().startValue() + cached.rows().numValues()) {
      return cached;
    }
    for (int i = 0; i < parts.length; i++) {
      Column.Segment rows = parts[i].rows();
      if (position >= rows.startValue() && position < rows.startValue() + rows.numValues()) {
        lastPart = i;
        return parts[i];
      }
    }
    throw new IndexOutOfBoundsException(location + ": position " + position + " outside the chunk");
  }
}
