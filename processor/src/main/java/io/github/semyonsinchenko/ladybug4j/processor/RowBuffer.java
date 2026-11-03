package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.BufferLease;
import io.github.semyonsinchenko.ladybug4j.common.memory.CopyReason;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryOwner;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemorySizes;
import io.github.semyonsinchenko.ladybug4j.common.memory.PublicationRetain;
import io.github.semyonsinchenko.ladybug4j.common.vector.ScratchBuffers;
import io.github.semyonsinchenko.ladybug4j.common.vector.Validity;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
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
 * <p>Lifetime: written by one worker, then handed to the sink's shared state at combine and read by
 * any thread after the task joined, or, for a result batch, after the stream's hand-off published
 * it. Owners are registered in the worker's {@code SINK} scope, or in the result's {@code RESULT}
 * scope for a result batch; the buffer holds one lease per owner, and {@link #close()} closes the
 * leases and owners exactly once.
 */
final class RowBuffer implements AutoCloseable {

  static final long INITIAL_ROWS = Limits.DEFAULT_VECTOR_CAPACITY;
  static final long INITIAL_STRING_BYTES = 16 * 1024;

  /** The first string-byte allocation of a hash-table buffer, per row of its first allocation. */
  static final long HASH_TABLE_STRING_BYTES_PER_ROW = 8;

  enum Kind {
    FIXED,
    BOOLEAN,
    STRING,
    INTERNAL_ID
  }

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

  /** One column's buffers. */
  private static final class Column {
    final Kind kind;
    final int width;
    final Buffer values = new Buffer();
    final Buffer offsets = new Buffer();
    final Buffer bytes = new Buffer();
    final Buffer validity = new Buffer();
    long bytesUsed;

    Column(Kind kind, int width) {
      this.kind = kind;
      this.width = width;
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
  private boolean closed;

  RowBuffer(List<VectorLayout> layouts, MemoryGovernor governor, MemoryScope scope) {
    this(
        layouts,
        governor,
        scope,
        governor.metrics(),
        INITIAL_ROWS,
        INITIAL_STRING_BYTES,
        false,
        false);
  }

  /**
   * A result-batch buffer: one byte per Boolean, a first allocation of {@code initialRows} rows,
   * and string bytes starting at {@code initialStringBytes}, so a batch sized from its predecessor
   * never grows its fixed-width columns. Its copies are counted in {@code copies}, the query's
   * metrics, while {@code governor} reserves its bytes.
   */
  static RowBuffer forResultBatch(
      List<VectorLayout> layouts,
      MemoryGovernor governor,
      MemoryScope scope,
      MemoryMetrics copies,
      long initialRows,
      long initialStringBytes) {
    return new RowBuffer(
        layouts, governor, scope, copies, initialRows, initialStringBytes, false, false);
  }

  /**
   * A hash-table buffer: bit-packed Booleans, a first allocation of {@code initialRows} rows, and
   * string bytes starting at {@link #HASH_TABLE_STRING_BYTES_PER_ROW} per row.
   */
  static RowBuffer forHashTable(
      List<VectorLayout> layouts, MemoryGovernor governor, MemoryScope scope, long initialRows) {
    return new RowBuffer(
        layouts,
        governor,
        scope,
        governor.metrics(),
        initialRows,
        MemorySizes.checkedMultiply(initialRows, HASH_TABLE_STRING_BYTES_PER_ROW),
        true,
        false);
  }

  /**
   * The fixed-size buffer sizes of a hash-table chunk buffer of {@code rows} rows over {@code
   * layouts}, in the member order {@link #forHashTableChunk} consumes: per column its validity,
   * then its values unless it is a string column, then its offsets for an internal-ID or string
   * column.
   */
  static long[] chunkBufferBytes(List<VectorLayout> layouts, long rows) {
    long validityBytes =
        MemorySizes.checkedMultiply(MemorySizes.checkedAdd(rows, 63) / 64, Long.BYTES);
    long eightByteValues = MemorySizes.checkedMultiply(rows, Long.BYTES);
    long[] sizes = new long[3 * layouts.size()];
    int n = 0;
    for (VectorLayout layout : layouts) {
      sizes[n++] = validityBytes;
      switch (kindOf(layout)) {
        case FIXED -> sizes[n++] = MemorySizes.checkedMultiply(rows, layout.byteWidth());
        case BOOLEAN -> sizes[n++] = validityBytes;
        case INTERNAL_ID -> {
          sizes[n++] = eightByteValues;
          sizes[n++] = eightByteValues;
        }
        case STRING ->
            sizes[n++] = MemorySizes.checkedMultiply(MemorySizes.checkedAdd(rows, 1), Long.BYTES);
      }
    }
    return Arrays.copyOf(sizes, n);
  }

  /**
   * A hash-table chunk buffer of exactly {@code rows} rows whose fixed-size buffers are slices of
   * {@code region}, a zeroed lease the caller keeps open until this buffer closes: member {@code
   * firstMember + i} of {@code offsets}, laid out by {@link MemorySizes#groupOffsets} over {@link
   * #chunkBufferBytes}, backs this buffer's {@code i}-th fixed-size buffer. String bytes are owned
   * and grow under {@code governor} in {@code scope}.
   */
  static RowBuffer forHashTableChunk(
      List<VectorLayout> layouts,
      MemoryGovernor governor,
      MemoryScope scope,
      long rows,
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
            true);
    long[] sizes = chunkBufferBytes(layouts, rows);
    int member = firstMember;
    int n = 0;
    for (Column column : buffer.columns) {
      borrow(column.validity, region, offsets[member++], sizes[n++]);
      if (column.kind != Kind.STRING) {
        borrow(column.values, region, offsets[member++], sizes[n++]);
      }
      if (column.kind == Kind.INTERNAL_ID || column.kind == Kind.STRING) {
        borrow(column.offsets, region, offsets[member++], sizes[n++]);
      }
    }
    buffer.capacity = rows;
    return buffer;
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
      boolean borrowedRegion) {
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
    this.columns = new Column[layouts.size()];
    for (int c = 0; c < columns.length; c++) {
      VectorLayout layout = layouts.get(c);
      columns[c] =
          switch (layout.form()) {
            case FIXED_WIDTH -> new Column(Kind.FIXED, layout.byteWidth());
            case BOOLEAN -> new Column(Kind.BOOLEAN, 1);
            case UTF8 -> new Column(Kind.STRING, 0);
            case INTERNAL_ID -> new Column(Kind.INTERNAL_ID, 8);
            case UNSUPPORTED ->
                throw new IllegalArgumentException(
                    "no materialized layout for " + layout.unsupportedKind());
          };
    }
  }

  static Kind kindOf(VectorLayout layout) {
    return switch (layout.form()) {
      case FIXED_WIDTH -> Kind.FIXED;
      case BOOLEAN -> Kind.BOOLEAN;
      case UTF8 -> Kind.STRING;
      case INTERNAL_ID -> Kind.INTERNAL_ID;
      case UNSUPPORTED -> throw new IllegalArgumentException(layout.unsupportedKind());
    };
  }

  long rows() {
    return rows;
  }

  /** The rows the column buffers can hold without growing. */
  long capacity() {
    return capacity;
  }

  /** The largest string-byte buffer of any string column, or 0 when none is allocated. */
  long stringCapacity() {
    long largest = 0;
    for (Column column : columns) {
      if (column.kind == Kind.STRING && column.bytes.segment != null) {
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

  int columnCount() {
    return columns.length;
  }

  MemoryScope scope() {
    return scope;
  }

  /** Bytes appended or read back, counted as {@link CopyReason#RESULT}, since creation. */
  long copiedBytes() {
    return copiedBytes;
  }

  /**
   * Appends {@code count} rows: column {@code c} reads view {@code views[c]} at the positions
   * {@code positions[chunkOf[c]][0..count)}.
   */
  void append(VectorView[] views, int[] chunkOf, int[][] positions, int count) {
    ensureRows(count);
    long before = copiedBytes;
    for (int c = 0; c < columns.length; c++) {
      Column column = columns[c];
      VectorView view = views[c];
      int[] rowsOf = positions[chunkOf[c]];
      appendValidity(column, view, rowsOf, count);
      switch (column.kind) {
        case FIXED -> appendFixed(column, view, rowsOf, count);
        case BOOLEAN -> {
          MemorySegment out = column.values.segment;
          if (packedBooleans) {
            // Fresh buffers are zeroed and rows are appended once, so only true bits are set.
            for (int i = 0; i < count; i++) {
              if (view.getBoolean(rowsOf[i])) {
                Validity.setValid(out, rows + i);
              }
            }
            copiedBytes += (count + 7) / 8;
          } else {
            for (int i = 0; i < count; i++) {
              out.set(ValueLayout.JAVA_BYTE, rows + i, view.getBoolean(rowsOf[i]) ? (byte) 1 : 0);
            }
            copiedBytes += count;
          }
        }
        case INTERNAL_ID -> {
          MemorySegment tables = column.values.segment;
          MemorySegment offsets = column.offsets.segment;
          for (int i = 0; i < count; i++) {
            long at = (rows + i) << 3;
            tables.set(NativeLayouts.LE_LONG, at, view.tableIdAt(rowsOf[i]));
            offsets.set(NativeLayouts.LE_LONG, at, view.offsetAt(rowsOf[i]));
          }
          copiedBytes += 16L * count;
        }
        case STRING -> appendStrings(column, view, rowsOf, count);
      }
    }
    rows += count;
    metrics.recordCopy(CopyReason.RESULT, copiedBytes - before);
  }

  private void appendValidity(Column column, VectorView view, int[] rowsOf, int count) {
    MemorySegment validity = column.validity.segment;
    boolean nullable = view.mayHaveNulls();
    for (int i = 0; i < count; i++) {
      if (!nullable || view.isValid(rowsOf[i])) {
        Validity.setValid(validity, rows + i);
      }
    }
  }

  private void appendFixed(Column column, VectorView view, int[] rowsOf, int count) {
    MemorySegment out = column.values.segment;
    switch (column.width) {
      case 16 -> {
        for (int i = 0; i < count; i++) {
          long at = (rows + i) << 4;
          out.set(NativeLayouts.LE_LONG, at, view.int128Low(rowsOf[i]));
          out.set(NativeLayouts.LE_LONG, at + 8, view.int128High(rowsOf[i]));
        }
      }
      case 8 -> {
        for (int i = 0; i < count; i++) {
          out.set(NativeLayouts.LE_LONG, (rows + i) << 3, view.getLong(rowsOf[i]));
        }
      }
      case 4 -> {
        for (int i = 0; i < count; i++) {
          out.set(NativeLayouts.LE_INT, (rows + i) << 2, view.getInt(rowsOf[i]));
        }
      }
      case 2 -> {
        for (int i = 0; i < count; i++) {
          out.set(NativeLayouts.LE_SHORT, (rows + i) << 1, view.getShort(rowsOf[i]));
        }
      }
      case 1 -> {
        for (int i = 0; i < count; i++) {
          out.set(ValueLayout.JAVA_BYTE, rows + i, view.getByte(rowsOf[i]));
        }
      }
      default -> throw new IllegalStateException("unsupported fixed width " + column.width);
    }
    copiedBytes += (long) column.width * count;
  }

  private void appendStrings(Column column, VectorView view, int[] rowsOf, int count) {
    long total = 0;
    for (int i = 0; i < count; i++) {
      int row = rowsOf[i];
      total += view.utf8End(row) - view.utf8Start(row);
    }
    ensureBytes(column, MemorySizes.checkedAdd(column.bytesUsed, total));
    MemorySegment source = view.data();
    MemorySegment bytes = column.bytes.segment;
    MemorySegment offsets = column.offsets.segment;
    long cursor = column.bytesUsed;
    for (int i = 0; i < count; i++) {
      int row = rowsOf[i];
      long start = view.utf8Start(row);
      long length = view.utf8End(row) - start;
      MemorySegment.copy(source, start, bytes, cursor, length);
      cursor += length;
      offsets.set(NativeLayouts.LE_LONG, (rows + i + 1) << 3, cursor);
    }
    copiedBytes += total + 8L * count;
    column.bytesUsed = cursor;
  }

  /**
   * Copies rows {@code [start, start + count)} of every column into {@code vectors[c]} rows {@code
   * [0, count)}.
   */
  long copyRows(long start, int count, ValueVector[] vectors) {
    long copied = 0;
    for (int c = 0; c < columns.length; c++) {
      Column column = columns[c];
      ValueVector vector = vectors[c];
      if (column.kind == Kind.STRING) {
        copied += copyStrings(column, start, count, vector);
        continue;
      }
      VectorView out = vector.openWriteView(0, count);
      switch (column.kind) {
        case FIXED -> {
          MemorySegment in = column.values.segment;
          for (int i = 0; i < count; i++) {
            long row = start + i;
            switch (column.width) {
              case 16 ->
                  out.setInt128(
                      i,
                      in.get(NativeLayouts.LE_LONG, row << 4),
                      in.get(NativeLayouts.LE_LONG, (row << 4) + 8));
              case 8 -> out.setLong(i, in.get(NativeLayouts.LE_LONG, row << 3));
              case 4 -> out.setInt(i, in.get(NativeLayouts.LE_INT, row << 2));
              case 2 -> out.setShort(i, in.get(NativeLayouts.LE_SHORT, row << 1));
              case 1 -> out.setByte(i, in.get(ValueLayout.JAVA_BYTE, row));
              default -> throw new IllegalStateException("unsupported fixed width " + column.width);
            }
          }
          copied += (long) column.width * count;
        }
        case BOOLEAN -> {
          for (int i = 0; i < count; i++) {
            out.setBoolean(i, booleanAt(start + i, c));
          }
          copied += packedBooleans ? (count + 7) / 8 : count;
        }
        case INTERNAL_ID -> {
          MemorySegment tables = column.values.segment;
          MemorySegment offsets = column.offsets.segment;
          for (int i = 0; i < count; i++) {
            long at = (start + i) << 3;
            out.setId(
                i, tables.get(NativeLayouts.LE_LONG, at), offsets.get(NativeLayouts.LE_LONG, at));
          }
          copied += 16L * count;
        }
        case STRING -> throw new AssertionError("handled above");
      }
      copyValidity(column, start, count, out);
    }
    copiedBytes += copied;
    metrics.recordCopy(CopyReason.RESULT, copied);
    return copied;
  }

  /**
   * Copies rows {@code rows[from..from + count)} of every column, in that order and repeats
   * allowed, into {@code vectors[c]} rows {@code [outRow, outRow + count)}; returns the bytes
   * copied. Successive calls for one batch append at ascending {@code outRow}, as the UTF-8 append
   * protocol requires.
   */
  long copyRows(long[] rows, int from, int count, ValueVector[] vectors, int outRow) {
    long copied = 0;
    for (int c = 0; c < columns.length; c++) {
      Column column = columns[c];
      ValueVector vector = vectors[c];
      if (column.kind == Kind.STRING) {
        copied += gatherStrings(column, rows, from, count, vector, outRow);
        continue;
      }
      VectorView out = vector.openWriteView(outRow, outRow + count);
      MemorySegment in = column.values.segment;
      switch (column.kind) {
        case FIXED -> {
          switch (column.width) {
            case 16 -> {
              for (int i = 0; i < count; i++) {
                long at = rows[from + i] << 4;
                out.setInt128(
                    i, in.get(NativeLayouts.LE_LONG, at), in.get(NativeLayouts.LE_LONG, at + 8));
              }
            }
            case 8 -> {
              for (int i = 0; i < count; i++) {
                out.setLong(i, in.get(NativeLayouts.LE_LONG, rows[from + i] << 3));
              }
            }
            case 4 -> {
              for (int i = 0; i < count; i++) {
                out.setInt(i, in.get(NativeLayouts.LE_INT, rows[from + i] << 2));
              }
            }
            case 2 -> {
              for (int i = 0; i < count; i++) {
                out.setShort(i, in.get(NativeLayouts.LE_SHORT, rows[from + i] << 1));
              }
            }
            case 1 -> {
              for (int i = 0; i < count; i++) {
                out.setByte(i, in.get(ValueLayout.JAVA_BYTE, rows[from + i]));
              }
            }
            default -> throw new IllegalStateException("unsupported fixed width " + column.width);
          }
          copied += (long) column.width * count;
        }
        case BOOLEAN -> {
          for (int i = 0; i < count; i++) {
            out.setBoolean(i, booleanAt(rows[from + i], c));
          }
          copied += count;
        }
        case INTERNAL_ID -> {
          MemorySegment offsets = column.offsets.segment;
          for (int i = 0; i < count; i++) {
            long at = rows[from + i] << 3;
            out.setId(i, in.get(NativeLayouts.LE_LONG, at), offsets.get(NativeLayouts.LE_LONG, at));
          }
          copied += 16L * count;
        }
        case STRING -> throw new AssertionError("handled above");
      }
      if (out.layout().nullable()) {
        MemorySegment validity = column.validity.segment;
        out.fillAllValid();
        for (int i = 0; i < count; i++) {
          if (!Validity.isValid(validity, rows[from + i])) {
            out.setNull(i);
          }
        }
      }
    }
    copiedBytes += copied;
    metrics.recordCopy(CopyReason.RESULT, copied);
    return copied;
  }

  private long gatherStrings(
      Column column, long[] rows, int from, int count, ValueVector vector, int outRow) {
    MemorySegment offsets = column.offsets.segment;
    long total = 0;
    for (int i = 0; i < count; i++) {
      long at = rows[from + i] << 3;
      total += offsets.get(NativeLayouts.LE_LONG, at + 8) - offsets.get(NativeLayouts.LE_LONG, at);
    }
    long cursor = vector.reserveUtf8(outRow, total);
    VectorView out = vector.openWriteView(outRow, outRow + count);
    MemorySegment data = out.data();
    MemorySegment endOffsets = out.offsets();
    long base = out.base();
    MemorySegment bytes = column.bytes.segment;
    MemorySegment validity = column.validity.segment;
    boolean nullable = out.layout().nullable();
    if (nullable) {
      out.fillAllValid();
    }
    for (int i = 0; i < count; i++) {
      long at = rows[from + i] << 3;
      long start = offsets.get(NativeLayouts.LE_LONG, at);
      long length = offsets.get(NativeLayouts.LE_LONG, at + 8) - start;
      MemorySegment.copy(bytes, start, data, cursor, length);
      cursor += length;
      endOffsets.set(NativeLayouts.LE_INT, (base + i + 1) << 2, (int) cursor);
      if (nullable && !Validity.isValid(validity, rows[from + i])) {
        out.setNull(i);
      }
    }
    vector.commitUtf8(outRow, count);
    return total + 4L * count;
  }

  /**
   * Appends rows {@code rows[0..count)} of {@code source}, a buffer of the same column kinds and
   * widths, in that order: the compaction of sort state, recorded as an explicit compaction.
   */
  void appendRows(RowBuffer source, long[] rows, int count) {
    if (source.columns.length != columns.length) {
      throw new IllegalArgumentException("row buffers differ in column count");
    }
    ensureRows(count);
    long copied = 0;
    for (int c = 0; c < columns.length; c++) {
      Column column = columns[c];
      Column in = source.columns[c];
      if (in.kind != column.kind || in.width != column.width) {
        throw new IllegalArgumentException("row buffers differ in column " + c);
      }
      MemorySegment validityIn = in.validity.segment;
      MemorySegment validityOut = column.validity.segment;
      for (int i = 0; i < count; i++) {
        if (Validity.isValid(validityIn, rows[i])) {
          Validity.setValid(validityOut, this.rows + i);
        }
      }
      switch (column.kind) {
        case FIXED -> {
          long width = column.width;
          for (int i = 0; i < count; i++) {
            MemorySegment.copy(
                in.values.segment,
                rows[i] * width,
                column.values.segment,
                (this.rows + i) * width,
                width);
          }
          copied += width * count;
        }
        case BOOLEAN -> {
          for (int i = 0; i < count; i++) {
            boolean value = source.booleanAt(rows[i], c);
            if (packedBooleans) {
              if (value) {
                Validity.setValid(column.values.segment, this.rows + i);
              }
            } else {
              column.values.segment.set(ValueLayout.JAVA_BYTE, this.rows + i, value ? (byte) 1 : 0);
            }
          }
          copied += count;
        }
        case INTERNAL_ID -> {
          for (int i = 0; i < count; i++) {
            long from = rows[i] << 3;
            long to = (this.rows + i) << 3;
            column.values.segment.set(
                NativeLayouts.LE_LONG, to, in.values.segment.get(NativeLayouts.LE_LONG, from));
            column.offsets.segment.set(
                NativeLayouts.LE_LONG, to, in.offsets.segment.get(NativeLayouts.LE_LONG, from));
          }
          copied += 16L * count;
        }
        case STRING -> {
          MemorySegment ends = in.offsets.segment;
          long total = 0;
          for (int i = 0; i < count; i++) {
            long at = rows[i] << 3;
            total += ends.get(NativeLayouts.LE_LONG, at + 8) - ends.get(NativeLayouts.LE_LONG, at);
          }
          ensureBytes(column, MemorySizes.checkedAdd(column.bytesUsed, total));
          long cursor = column.bytesUsed;
          for (int i = 0; i < count; i++) {
            long at = rows[i] << 3;
            long start = ends.get(NativeLayouts.LE_LONG, at);
            long length = ends.get(NativeLayouts.LE_LONG, at + 8) - start;
            MemorySegment.copy(in.bytes.segment, start, column.bytes.segment, cursor, length);
            cursor += length;
            column.offsets.segment.set(NativeLayouts.LE_LONG, (this.rows + i + 1) << 3, cursor);
          }
          column.bytesUsed = cursor;
          copied += total + 8L * count;
        }
      }
    }
    this.rows += count;
    copiedBytes += copied;
    metrics.recordCompaction(count, copied);
  }

  private long copyStrings(Column column, long start, int count, ValueVector vector) {
    MemorySegment offsets = column.offsets.segment;
    long first = offsets.get(NativeLayouts.LE_LONG, start << 3);
    long last = offsets.get(NativeLayouts.LE_LONG, (start + count) << 3);
    long cursor = vector.reserveUtf8(0, last - first);
    VectorView out = vector.openWriteView(0, count);
    MemorySegment data = out.data();
    MemorySegment endOffsets = out.offsets();
    long base = out.base();
    MemorySegment.copy(column.bytes.segment, first, data, cursor, last - first);
    for (int i = 0; i < count; i++) {
      long end = offsets.get(NativeLayouts.LE_LONG, (start + i + 1) << 3);
      endOffsets.set(NativeLayouts.LE_INT, (base + i + 1) << 2, (int) (cursor + end - first));
    }
    copyValidity(column, start, count, out);
    vector.commitUtf8(0, count);
    return last - first + 4L * count;
  }

  private static void copyValidity(Column column, long start, int count, VectorView out) {
    if (!out.layout().nullable()) {
      return;
    }
    MemorySegment validity = column.validity.segment;
    out.fillAllValid();
    for (int i = 0; i < count; i++) {
      if (!Validity.isValid(validity, start + i)) {
        out.setNull(i);
      }
    }
  }

  /** The storage kind of column {@code column}. */
  Kind kind(int column) {
    return columns[column].kind;
  }

  /** The value width in bytes of a fixed-width column. */
  int width(int column) {
    return columns[column].width;
  }

  /**
   * The values segment of a column: fixed-width values, one byte or, in a hash-table buffer, one
   * bit per Boolean, or the table IDs of an internal-ID column. Valid until the next append that
   * grows the buffer.
   */
  MemorySegment values(int column) {
    return columns[column].values.segment;
  }

  /** The node offsets of an internal-ID column, or the int64 end offsets of a string column. */
  MemorySegment offsets(int column) {
    return columns[column].offsets.segment;
  }

  /** The UTF-8 bytes of a string column. */
  MemorySegment bytes(int column) {
    return columns[column].bytes.segment;
  }

  /** The Arrow-polarity validity bitmap of a column. */
  MemorySegment validity(int column) {
    return columns[column].validity.segment;
  }

  /** The bytes used by a string column. */
  long stringBytes(int column) {
    return columns[column].bytesUsed;
  }

  /**
   * One publication retain of {@code column}'s buffer of {@code part}, taken from the buffer's
   * lease, or {@code null} when the column has no such buffer. The buffer starts at the returned
   * offset of the retained allocation: zero for an owned buffer, the slice offset for a borrowed
   * one.
   */
  Published retainForPublication(int column, Part part) {
    Buffer buffer = buffer(columns[column], part);
    return buffer.lease == null
        ? null
        : new Published(buffer.lease.retainForPublication(), buffer.offset);
  }

  /**
   * A publication retain of one column buffer and the buffer's offset in the retained allocation.
   * The receiver exports ranges starting at {@code offset} and closes the retain exactly once.
   */
  record Published(PublicationRetain retain, long offset) {}

  /** The current segment of {@code column}'s buffer of {@code part}, or {@code null}. */
  MemorySegment segment(int column, Part part) {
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
  enum Part {
    VALIDITY,
    VALUES,
    OFFSETS,
    BYTES
  }

  /**
   * The native bytes this buffer owns, over every column buffer; borrowed slices count elsewhere.
   */
  long allocatedBytes() {
    long total = 0;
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
  boolean booleanAt(long row, int column) {
    MemorySegment in = columns[column].values.segment;
    return packedBooleans ? Validity.isValid(in, row) : in.get(ValueLayout.JAVA_BYTE, row) != 0;
  }

  boolean isNull(long row, int column) {
    return !Validity.isValid(columns[column].validity.segment, row);
  }

  long getFixed(long row, int column) {
    Column c = columns[column];
    MemorySegment in = c.values.segment;
    return switch (c.kind) {
      case BOOLEAN -> booleanAt(row, column) ? 1 : 0;
      case FIXED ->
          switch (c.width) {
            case 8 -> in.get(NativeLayouts.LE_LONG, row << 3);
            case 4 -> in.get(NativeLayouts.LE_INT, row << 2);
            case 2 -> in.get(NativeLayouts.LE_SHORT, row << 1);
            case 1 -> in.get(ValueLayout.JAVA_BYTE, row);
            default -> throw new IllegalStateException("unsupported fixed width " + c.width);
          };
      case STRING, INTERNAL_ID ->
          throw new IllegalStateException("column " + column + " is " + c.kind);
    };
  }

  /** The low 64 bits of a 16-byte {@code INT128} value. */
  long int128LowAt(long row, int column) {
    return int128Values(column).get(NativeLayouts.LE_LONG, row << 4);
  }

  /** The high 64 bits, sign included, of a 16-byte {@code INT128} value. */
  long int128HighAt(long row, int column) {
    return int128Values(column).get(NativeLayouts.LE_LONG, (row << 4) + 8);
  }

  private MemorySegment int128Values(int column) {
    Column c = columns[column];
    if (c.kind != Kind.FIXED || c.width != 16) {
      throw new IllegalStateException("column " + column + " has no 16-byte values");
    }
    return c.values.segment;
  }

  long tableIdAt(long row, int column) {
    return columns[column].values.segment.get(NativeLayouts.LE_LONG, row << 3);
  }

  long offsetAt(long row, int column) {
    return columns[column].offsets.segment.get(NativeLayouts.LE_LONG, row << 3);
  }

  byte[] bytesAt(long row, int column) {
    Column c = columns[column];
    long start = c.offsets.segment.get(NativeLayouts.LE_LONG, row << 3);
    long end = c.offsets.segment.get(NativeLayouts.LE_LONG, (row + 1) << 3);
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
    for (Column column : columns) {
      grow(column.validity, validityBytes, (capacity + 63) / 64 * 8);
      switch (column.kind) {
        case FIXED ->
            grow(
                column.values,
                MemorySizes.checkedMultiply(next, column.width),
                capacity * column.width);
        case BOOLEAN ->
            grow(
                column.values,
                packedBooleans ? validityBytes : next,
                packedBooleans ? (capacity + 63) / 64 * 8 : capacity);
        case INTERNAL_ID -> {
          grow(column.values, eightByteValues, capacity * 8);
          grow(column.offsets, eightByteValues, capacity * 8);
        }
        case STRING -> {
          grow(column.offsets, stringOffsets, capacity == 0 ? 0 : (capacity + 1) * 8);
          if (column.bytes.segment == null) {
            grow(column.bytes, Math.max(initialStringBytes, 64), 0);
          }
        }
      }
    }
    capacity = next;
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
   * bytes over. The request is rounded to the allocator's power-of-two size, which the governor
   * reserves anyway: above the allocator's chunk size a request that is not a power of two, such as
   * the {@code (rows + 1) * 8} bytes of string offsets, would otherwise be refused.
   */
  private void grow(Buffer buffer, long bytes, long used) {
    ScratchBuffers.Allocation allocation =
        ScratchBuffers.allocate(MemorySizes.roundedAllocationBytes(bytes), governor, scope);
    MemoryOwner owner = allocation.owner();
    BufferLease lease = allocation.lease();
    MemorySegment segment = lease.segment();
    if (buffer.segment != null && used > 0) {
      MemorySegment.copy(buffer.segment, 0, segment, 0, used);
      metrics.recordCopy(CopyReason.GROW, used);
    }
    release(buffer);
    buffer.owner = owner;
    buffer.lease = lease;
    buffer.segment = segment;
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
    for (Column column : columns) {
      release(column.values);
      release(column.offsets);
      release(column.bytes);
      release(column.validity);
    }
  }
}
