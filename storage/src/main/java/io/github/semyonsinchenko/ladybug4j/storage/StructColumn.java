package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.catalog.LogicalTypeFrame;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.CopyReason;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.LogicalTypeUtils;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.HeapScratch;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.NestedVectors;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.Validity;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanMetrics;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The reader of one native {@code STRUCT} column chunk at {@code v0.22.1} ({@code
 * src/storage/table/struct_column.cpp}), which also reads a {@code UNION} column because a union is
 * stored as a struct whose first child is the {@code UINT16} tag.
 *
 * <p>A struct segment is row-aligned: the parent chunk carries the null side-chunk and one child
 * chunk per field, each covering the same rows. Decode reads the parent nulls, each field for the
 * same rows, and then clears the validity of every field under a null parent, recursively for
 * nested struct fields, as native's {@code setNullFieldsOfNullStructs} does; nested list and union
 * fields get type-generic empty placeholders so offsets stay monotonic.
 *
 * <p>A union scan decodes the parent nulls and the tag child into scratch, validates every non-null
 * row's tag against the member count, gathers each member's active rows in row order, and decodes
 * only those. A null union row takes tag zero and an appended null member-zero value. Inactive
 * member bytes are never read.
 *
 * <p>A table column (depth zero) whose plan holds a union, a list or a string preflights the whole
 * selection before it writes anything, as a top-level {@link ListColumn} does: every union tag,
 * list range and string index of every run is validated and every string leaf's UTF-8 domain is
 * checked, so a corrupt value in a later run or segment fails the morsel before any row is copied.
 * Nested struct columns are preflighted by their table column.
 *
 * <p>Memory: nulls and tags live in the scan's governed decode scratch; values go to the output
 * vector tree's reusable domains. The only heap arrays are the reused per-morsel gather positions
 * and per-member cursors, sized at open by the schema's member count.
 *
 * <p>Lifetime: one open scan ({@code WORKER_LOCAL}), like {@link Column}.
 */
final class StructColumn {

  private static final byte[] EMPTY = new byte[0];

  /** One segment: its parent row domain, the union tag column (else null), and field columns. */
  private record Part(Column.Segment rows, String location, Column tag, Column[] fields) {}

  private final String location;
  private final LogicalTypeId id;
  private final VectorLayout layout;
  private final int depth;
  private final Part[] parts;
  private final DecodeScratch scratch;
  private final ScanMetrics metrics;
  // The scan's page pins, which the shared row segments read through.
  private final PagePins frames;
  private int[] gather = HeapScratch.emptyInts();
  private final int[] starts;
  private final boolean preflights;

  /** The table column's preflight totals ({@link ListColumn#STRING_BYTES} layout), else null. */
  private final long[] descendants;

  private int lastPart;

  private StructColumn(
      String location,
      LogicalTypeId id,
      VectorLayout layout,
      int depth,
      Part[] parts,
      DecodeScratch scratch,
      ScanMetrics metrics,
      PagePins frames) {
    this.location = location;
    this.id = id;
    this.layout = layout;
    this.depth = depth;
    this.parts = parts;
    this.scratch = scratch;
    this.metrics = metrics;
    this.frames = frames;
    this.starts = new int[parts.length == 0 ? 0 : parts[0].fields().length];
    this.preflights = id == LogicalTypeId.UNION || anyFieldPreflights(parts);
    this.descendants = depth == 0 && preflights ? new long[ListColumn.STRING_BYTES + 1] : null;
  }

  private static boolean anyFieldPreflights(Part[] parts) {
    for (Part part : parts) {
      for (Column field : part.fields()) {
        if (field.preflights()) {
          return true;
        }
      }
    }
    return false;
  }

  /**
   * Whether a parent must {@link #preflightRange preflight} this column before copying payload: a
   * union, whose tags can be invalid, or a struct with a field that preflights.
   */
  boolean preflights() {
    return preflights;
  }

  /**
   * Opens every segment's field chunks before any page is read.
   *
   * @throws FormatException for a segment without struct children, a misaligned child, or a union
   *     without its leading {@code UINT16} tag
   */
  static StructColumn open(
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
      throw new FormatException(location + ": struct nesting deeper than the contract limit");
    }
    LogicalType full = type.type();
    LogicalTypeId id = LogicalTypeUtils.logicalOrNull(type.logicalCode());
    boolean union = id == LogicalTypeId.UNION;
    int first = union ? 1 : 0;
    List<LogicalType.StructField> declared =
        full.extraTypeInfo() instanceof LogicalType.StructTypeInfo struct
            ? struct.fields()
            : List.of();
    List<Part> parts = new ArrayList<>(chunk.segments().size());
    long start = 0;
    for (StorageMetadata.ColumnChunkData data : chunk.segments()) {
      List<StorageMetadata.ColumnChunkData> children = data.structChildren();
      if (children.size() != declared.size()) {
        throw new FormatException(
            data.sourceLocation()
                + ": struct segment carries "
                + children.size()
                + " field chunks but the type declares "
                + declared.size()
                + " fields");
      }
      Column.Segment segment = Column.parentSegment(data, start, frames, metrics);
      Column tag = null;
      if (union) {
        StorageMetadata.ColumnChunkData tagData = children.getFirst();
        if (tagData.dataType().type().id() != LogicalTypeId.UINT16) {
          throw new FormatException(tagData.sourceLocation() + ": union tag chunk is not UINT16");
        }
        tag =
            Column.open(
                tableName,
                columnId,
                columnName + " tag",
                tagData.dataType(),
                single(chunk, tagData),
                frames,
                scratch,
                tagData.numValues(),
                metrics,
                support,
                depth);
      }
      Column[] fields = new Column[declared.size() - first];
      for (int i = 0; i < fields.length; i++) {
        StorageMetadata.ColumnChunkData child = children.get(first + i);
        fields[i] =
            Column.open(
                tableName,
                columnId,
                columnName + " " + declared.get(first + i).name(),
                child.dataType(),
                single(chunk, child),
                frames,
                scratch,
                data.numValues(),
                metrics,
                support,
                depth + 1);
      }
      parts.add(new Part(segment, data.sourceLocation(), tag, fields));
      start += data.numValues();
    }
    if (start != expectedRows) {
      throw new FormatException(
          location + ": segments cover " + start + " rows but the chunk declares " + expectedRows);
    }
    return new StructColumn(
        location,
        id,
        NestedVectors.layoutOf(full),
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

  /** The execution layout: a struct or a dense union of its members. */
  VectorLayout layout() {
    return layout;
  }

  /** Scans the ascending selected positions into output rows {@code [0, count)}. */
  void scan(int[] positions, int count, ValueVector output) {
    scan(positions, 0, count, output, 0);
  }

  /** Scans the ascending selected positions into output rows from {@code outRow}. */
  void scanAt(int[] positions, int count, ValueVector output, int outRow) {
    scan(positions, 0, count, output, outRow);
  }

  /**
   * Scans the contiguous positions {@code [first, first + count)} into rows from {@code outRow}.
   */
  void scanRange(long first, int count, ValueVector output, int outRow) {
    scan(null, first, count, output, outRow);
  }

  /** Writes {@code count} null placeholder rows from {@code outRow}; see {@link Column}. */
  void writeNulls(ValueVector output, int outRow, int count) {
    for (int i = 0; i < count; i++) {
      writeNullRow(output, outRow + i);
    }
  }

  /**
   * Writes {@code count} null rows of any layout from the sequential append row {@code row},
   * reading no native page. String rows are written once per batch (one empty reservation and
   * commit, as {@link Column#writeNulls}), struct fields and fixed-list elements recurse per batch,
   * and only list and union rows are written one by one; none allocates per row.
   */
  static void nullRows(ValueVector vector, int row, int count) {
    if (count == 0) {
      return;
    }
    switch (vector.layout().form()) {
      case UTF8 -> {
        long cursor = vector.reserveUtf8(row, 0);
        MemorySegment ends = vector.offsetData();
        for (int i = 0; i < count; i++) {
          ends.set(NativeLayouts.LE_INT, ((long) row + i + 1) << 2, (int) cursor);
        }
        vector.commitUtf8(row, count);
      }
      case STRUCT -> {
        for (int k = 0; k < vector.childCount(); k++) {
          nullRows(vector.child(k), row, count);
        }
      }
      case FIXED_LIST -> {
        int size = vector.layout().listSize();
        nullRows(vector.child(0), Math.multiplyExact(row, size), Math.multiplyExact(count, size));
      }
      case LIST, DENSE_UNION -> {
        for (int i = 0; i < count; i++) {
          writeNullRow(vector, row + i);
        }
        return;
      }
      case BOOLEAN, FIXED_WIDTH, INTERNAL_ID, UNSUPPORTED -> {}
    }
    for (int i = 0; i < count; i++) {
      vector.setNull(row + i);
    }
  }

  /**
   * Writes one null row of any layout: the parent bit is cleared and every child placeholder needed
   * to keep the vector valid is written, without reading native pages. A null union row takes tag
   * zero and appends a null member-zero value.
   */
  static void writeNullRow(ValueVector vector, int row) {
    switch (vector.layout().form()) {
      case UTF8 -> vector.appendUtf8(row, EMPTY);
      case LIST -> {
        int end = vector.child(0).count();
        vector.setListOffset(row, end);
        vector.setListOffset(row + 1, end);
      }
      case FIXED_LIST -> {
        int size = vector.layout().listSize();
        for (int k = 0; k < size; k++) {
          writeNullRow(vector.child(0), row * size + k);
        }
      }
      case STRUCT -> {
        for (int k = 0; k < vector.childCount(); k++) {
          writeNullRow(vector.child(k), row);
        }
      }
      case DENSE_UNION -> {
        ValueVector memberZero = vector.child(0);
        int offset = memberZero.count();
        vector.ensureChildCapacity(0, Math.addExact(offset, 1));
        memberZero.setBaseAndCount(0, offset + 1);
        writeNullRow(memberZero, offset);
        vector.setNullUnionRow(row, offset);
        return;
      }
      case BOOLEAN, FIXED_WIDTH, INTERNAL_ID, UNSUPPORTED -> {}
    }
    vector.setNull(row);
  }

  /**
   * Masks an already-decoded row as null: the parent bit is cleared and, for a nested struct, its
   * fields are masked too. No value or offset is rewritten; a null union row is rewritten through
   * {@link #writeNullRow} so it still references a null member-zero value.
   */
  private static void maskNullRow(ValueVector vector, int row) {
    if (vector.layout().form() == VectorLayout.Form.DENSE_UNION) {
      writeNullRow(vector, row);
      return;
    }
    if (vector.layout().form() == VectorLayout.Form.STRUCT) {
      for (int k = 0; k < vector.childCount(); k++) {
        maskNullRow(vector.child(k), row);
      }
    }
    vector.setNull(row);
  }

  /**
   * Validates the rows {@code [first, first + count)} as their scan would: every field's readable
   * ranges, and for a union every active member's, without writing payload.
   */
  void preflightRange(long first, int count, long[] levelTotals) {
    if (count == 0) {
      return;
    }
    MemorySegment validity =
        scratch.segment(DecodeScratch.listValidity(depth), ((long) count + 63) / 64 * 8);
    Validity.fillRange(validity, 0, count, true);
    int row = 0;
    while (row < count) {
      long position = first + row;
      Part part = part(position);
      long partEnd = part.rows().startValue() + part.rows().numValues();
      int runEnd = row + 1;
      while (runEnd < count && first + runEnd < partEnd) {
        runEnd++;
      }
      int run = runEnd - row;
      long local = position - part.rows().startValue();
      if (part.rows().hasNulls()) {
        part.rows().decodeNulls(frames, metrics, local, run, validity, row);
      }
      if (id == LogicalTypeId.UNION) {
        MemorySegment tags = scratch.segment(DecodeScratch.unionTags(depth), (long) run * 2);
        part.tag().decodeTo(local, run, tags, 0, 2);
        validateTags(part, tags, run, local, validity, row);
        // D3: a union preflight counts only the active member rows; inactive payload is not read.
        for (int r = 0; r < run; r++) {
          if (isNull(validity, row + r)) {
            continue;
          }
          int tag = tags.get(NativeLayouts.LE_SHORT, (long) r * 2) & 0xFFFF;
          part.fields()[tag].preflightRange(local + r, 1, levelTotals);
        }
      } else {
        for (Column field : part.fields()) {
          field.preflightRange(local, run, levelTotals);
        }
      }
      row = runEnd;
    }
  }

  private void scan(int[] positions, long rangeFirst, int count, ValueVector output, int outRow) {
    if (count == 0) {
      return;
    }
    if (descendants != null) {
      preflightSelection(positions, rangeFirst, count);
      ListColumn.verifyUtf8Domains(
          output, descendants[ListColumn.STRING_BYTES], metrics.utf8OffsetLimit(), location);
    }
    VectorView out = output.openWriteView(outRow, outRow + count);
    if (out.layout().nullable()) {
      out.fillAllValid();
    }
    MemorySegment validity = out.layout().nullable() ? out.validity() : null;
    long validityBase = out.base();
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
      if (part.rows().hasNulls()) {
        anyNull |=
            part.rows().decodeNulls(frames, metrics, local, run, validity, validityBase + row);
      }
      if (id == LogicalTypeId.UNION) {
        decodeUnionRun(part, local, run, output, outRow + row, validity, validityBase + row);
      } else {
        decodeStructRun(part, local, run, output, outRow + row, validity, validityBase + row);
      }
      row = runEnd;
    }
    if (anyNull) {
      out.declareMayHaveNulls();
    }
    metrics.recordBytesCopied(CopyReason.DECODE, (long) count * 4);
  }

  /** Preflights every run of consecutive selected positions into {@link #descendants}. */
  private void preflightSelection(int[] positions, long rangeFirst, int count) {
    Arrays.fill(descendants, 0);
    int row = 0;
    while (row < count) {
      long first = position(positions, rangeFirst, row);
      int runEnd = row + 1;
      while (runEnd < count && position(positions, rangeFirst, runEnd) == first + (runEnd - row)) {
        runEnd++;
      }
      preflightRange(first, runEnd - row, descendants);
      row = runEnd;
    }
  }

  private void decodeStructRun(
      Part part,
      long local,
      int run,
      ValueVector output,
      int outRow,
      MemorySegment validity,
      long validityBase) {
    checkCancellation();
    for (int k = 0; k < part.fields().length; k++) {
      part.fields()[k].scanRange(local, run, output.child(k), outRow);
    }
    if (validity == null || !part.rows().hasNulls()) {
      return;
    }
    for (int r = 0; r < run; r++) {
      if (Validity.isValid(validity, validityBase + r)) {
        continue;
      }
      for (int k = 0; k < part.fields().length; k++) {
        maskNullRow(output.child(k), outRow + r);
      }
    }
  }

  private void decodeUnionRun(
      Part part,
      long local,
      int run,
      ValueVector output,
      int outRow,
      MemorySegment validity,
      long validityBase) {
    MemorySegment tags = scratch.segment(DecodeScratch.unionTags(depth), (long) run * 2);
    part.tag().decodeTo(local, run, tags, 0, 2);
    int members = part.fields().length;
    validateTags(part, tags, run, local, validity, validityBase);
    gather = HeapScratch.ensure(gather, run, Limits.MAX_VECTOR_CAPACITY);
    for (int k = 0; k < members; k++) {
      starts[k] = output.child(k).count();
    }
    for (int k = 0; k < members; k++) {
      checkCancellation();
      int n = 0;
      for (int r = 0; r < run; r++) {
        if (isNull(validity, validityBase + r)) {
          continue;
        }
        if ((tags.get(NativeLayouts.LE_SHORT, (long) r * 2) & 0xFFFF) == k) {
          gather[n++] = (int) (local + r);
        }
      }
      if (n == 0) {
        continue;
      }
      int end = Math.addExact(starts[k], n);
      output.ensureChildCapacity(k, end);
      ValueVector values = output.child(k);
      values.setBaseAndCount(0, end);
      part.fields()[k].scanAt(gather, n, values, starts[k]);
    }
    int[] next = starts;
    for (int r = 0; r < run; r++) {
      if (isNull(validity, validityBase + r)) {
        writeNullRow(output, outRow + r);
        continue;
      }
      int tag = tags.get(NativeLayouts.LE_SHORT, (long) r * 2) & 0xFFFF;
      output.setUnionRow(outRow + r, (byte) tag, next[tag]++);
    }
  }

  private void validateTags(
      Part part,
      MemorySegment tags,
      int run,
      long local,
      MemorySegment validity,
      long validityBase) {
    int members = part.fields().length;
    for (int r = 0; r < run; r++) {
      if (isNull(validity, validityBase + r)) {
        continue;
      }
      int tag = tags.get(NativeLayouts.LE_SHORT, (long) r * 2) & 0xFFFF;
      if (tag >= members) {
        throw new FormatException(
            part.location()
                + " ("
                + location
                + " tag row "
                + (local + r)
                + "): tag "
                + tag
                + " names no member of "
                + members);
      }
    }
  }

  private static boolean isNull(MemorySegment validity, long bit) {
    return validity != null && !Validity.isValid(validity, bit);
  }

  private static long position(int[] positions, long rangeFirst, int row) {
    return positions != null ? positions[row] : rangeFirst + row;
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
      Part part = parts[i];
      if (position >= part.rows().startValue()
          && position < part.rows().startValue() + part.rows().numValues()) {
        lastPart = i;
        return part;
      }
    }
    throw new IndexOutOfBoundsException(location + ": row " + position + " is not in this chunk");
  }

  private void checkCancellation() {
    metrics.recordChildBatch();
    if (Thread.currentThread().isInterrupted()) {
      throw ScanCancellation.interrupted(location + ": struct scan interrupted between fields");
    }
  }
}
