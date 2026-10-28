package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.memory.CopyReason;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.vector.Validity;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * Writes flat build payloads of matched join rows into probe output vectors. {@link #write} serves
 * an unflat output group: column {@code column} of build row {@code rows[i]} goes to output row
 * {@code positions[i]}, for ascending positions, and the vector is reset to a window of {@code
 * window} rows, so rows outside the written positions read as valid empty values that no selection
 * reaches. {@link #writeFlat} serves a flat output group, whose selection exposes one position.
 * Values are read straight from the build chunks' off-heap columns; nothing is allocated per row.
 */
final class JoinPayloads {

  private JoinPayloads() {}

  /** Writes the payload column and returns the bytes copied. */
  static long write(
      JoinHashTable table,
      RowBuffer.Kind kind,
      int width,
      int column,
      int[] rows,
      int[] positions,
      int count,
      ValueVector out,
      int window,
      MemoryMetrics metrics) {
    out.resetForReuse();
    out.setBaseAndCount(0, window);
    long copied =
        kind == RowBuffer.Kind.STRING
            ? writeStrings(table, column, rows, positions, count, out, window)
            : writeFixed(table, kind, width, column, rows, positions, count, out, window);
    metrics.recordCopy(CopyReason.RESULT, copied);
    return copied;
  }

  /**
   * Writes column {@code column} of build row {@code row} at output row {@code position} of a flat
   * group, declares the window {@code [0, window)}, and returns the bytes copied. Only the exposed
   * position is written: other rows keep what an earlier match or the batch reset left there, which
   * the flat selection never reaches. Fixed-width kinds touch one row; a string column is reset
   * first, because the UTF-8 append protocol keeps every offset of the window monotonic.
   */
  static long writeFlat(
      JoinHashTable table,
      RowBuffer.Kind kind,
      int width,
      int column,
      int row,
      int position,
      ValueVector out,
      int window,
      MemoryMetrics metrics) {
    RowBuffer chunk = table.payloadChunk(row);
    long local = row & table.chunkMask;
    boolean nullable = out.layout().nullable();
    boolean isNull = nullable && !Validity.isValid(chunk.validity(column), local);
    long copied;
    if (kind == RowBuffer.Kind.STRING) {
      out.resetForReuse();
      out.setBaseAndCount(0, window);
      MemorySegment ends = chunk.offsets(column);
      long start = ends.get(NativeLayouts.LE_LONG, local << 3);
      long length = ends.get(NativeLayouts.LE_LONG, (local + 1) << 3) - start;
      out.appendUtf8(position, chunk.bytes(column), start, length);
      if (isNull) {
        out.setNull(position);
      }
      copied = length + 4;
    } else {
      out.setBaseAndCount(0, window);
      VectorView view = out.openWriteView(position, position + 1);
      if (isNull) {
        view.setNull(0);
      } else {
        if (nullable) {
          view.setValid(0);
        }
        writeValue(kind, width, chunk, column, local, view, 0);
      }
      copied = kind == RowBuffer.Kind.INTERNAL_ID ? 16 : width;
    }
    metrics.recordCopy(CopyReason.RESULT, copied);
    return copied;
  }

  private static void writeValue(
      RowBuffer.Kind kind,
      int width,
      RowBuffer chunk,
      int column,
      long local,
      VectorView view,
      int position) {
    MemorySegment values = chunk.values(column);
    switch (kind) {
      case FIXED -> {
        switch (width) {
          case 8 -> view.setLong(position, values.get(NativeLayouts.LE_LONG, local << 3));
          case 4 -> view.setInt(position, values.get(NativeLayouts.LE_INT, local << 2));
          case 2 -> view.setShort(position, values.get(NativeLayouts.LE_SHORT, local << 1));
          case 1 -> view.setByte(position, values.get(ValueLayout.JAVA_BYTE, local));
          default -> throw new IllegalStateException("unsupported fixed width " + width);
        }
      }
      case BOOLEAN -> view.setBoolean(position, values.get(ValueLayout.JAVA_BYTE, local) != 0);
      case INTERNAL_ID ->
          view.setId(
              position,
              values.get(NativeLayouts.LE_LONG, local << 3),
              chunk.offsets(column).get(NativeLayouts.LE_LONG, local << 3));
      case STRING -> throw new IllegalStateException("a string payload is not fixed-width");
    }
  }

  private static long writeFixed(
      JoinHashTable table,
      RowBuffer.Kind kind,
      int width,
      int column,
      int[] rows,
      int[] positions,
      int count,
      ValueVector out,
      int window) {
    // resetForReuse left every row of the window valid; only nulls are written.
    VectorView view = out.openWriteView(0, window);
    if (view.layout().nullable()) {
      writeNulls(table, column, rows, positions, count, view);
    }
    // One dispatch per batch: each kind and width has its own counted loop.
    int mask = table.chunkMask;
    switch (kind) {
      case FIXED -> {
        switch (width) {
          case 8 -> {
            for (int i = 0; i < count; i++) {
              int row = rows[i];
              long local = row & mask;
              view.setLong(
                  positions[i],
                  table.payloadChunk(row).values(column).get(NativeLayouts.LE_LONG, local << 3));
            }
          }
          case 4 -> {
            for (int i = 0; i < count; i++) {
              int row = rows[i];
              long local = row & mask;
              view.setInt(
                  positions[i],
                  table.payloadChunk(row).values(column).get(NativeLayouts.LE_INT, local << 2));
            }
          }
          case 2 -> {
            for (int i = 0; i < count; i++) {
              int row = rows[i];
              long local = row & mask;
              view.setShort(
                  positions[i],
                  table.payloadChunk(row).values(column).get(NativeLayouts.LE_SHORT, local << 1));
            }
          }
          case 1 -> {
            for (int i = 0; i < count; i++) {
              int row = rows[i];
              long local = row & mask;
              view.setByte(
                  positions[i],
                  table.payloadChunk(row).values(column).get(ValueLayout.JAVA_BYTE, local));
            }
          }
          default -> throw new IllegalStateException("unsupported fixed width " + width);
        }
      }
      case BOOLEAN -> {
        for (int i = 0; i < count; i++) {
          int row = rows[i];
          long local = row & mask;
          view.setBoolean(
              positions[i],
              table.payloadChunk(row).values(column).get(ValueLayout.JAVA_BYTE, local) != 0);
        }
      }
      case INTERNAL_ID -> {
        for (int i = 0; i < count; i++) {
          int row = rows[i];
          RowBuffer chunk = table.payloadChunk(row);
          long at = (long) (row & mask) << 3;
          view.setId(
              positions[i],
              chunk.values(column).get(NativeLayouts.LE_LONG, at),
              chunk.offsets(column).get(NativeLayouts.LE_LONG, at));
        }
      }
      case STRING -> throw new IllegalStateException("a string payload is not fixed-width");
    }
    return (long) (kind == RowBuffer.Kind.INTERNAL_ID ? 16 : width) * count;
  }

  /**
   * Marks the null build values' output rows; a null row's value bytes are written too but stay
   * unreachable behind the validity bit.
   */
  private static void writeNulls(
      JoinHashTable table, int column, int[] rows, int[] positions, int count, VectorView view) {
    int mask = table.chunkMask;
    for (int i = 0; i < count; i++) {
      int row = rows[i];
      if (!Validity.isValid(table.payloadChunk(row).validity(column), row & mask)) {
        view.setNull(positions[i]);
      }
    }
  }

  /**
   * Writes the window's UTF-8 rows sequentially, as the vector's append protocol requires: matched
   * positions carry their build value, every other row an empty value.
   */
  private static long writeStrings(
      JoinHashTable table,
      int column,
      int[] rows,
      int[] positions,
      int count,
      ValueVector out,
      int window) {
    int mask = table.chunkMask;
    long total = 0;
    for (int i = 0; i < count; i++) {
      RowBuffer chunk = table.payloadChunk(rows[i]);
      long local = rows[i] & mask;
      MemorySegment ends = chunk.offsets(column);
      total +=
          ends.get(NativeLayouts.LE_LONG, (local + 1) << 3)
              - ends.get(NativeLayouts.LE_LONG, local << 3);
    }
    long cursor = out.reserveUtf8(0, total);
    VectorView view = out.openWriteView(0, window);
    MemorySegment data = view.data();
    MemorySegment endOffsets = view.offsets();
    long base = view.base();
    boolean nullable = view.layout().nullable();
    int next = 0;
    for (int row = 0; row < window; row++) {
      if (next < count && positions[next] == row) {
        int buildRow = rows[next];
        RowBuffer chunk = table.payloadChunk(buildRow);
        long local = buildRow & mask;
        MemorySegment ends = chunk.offsets(column);
        long start = ends.get(NativeLayouts.LE_LONG, local << 3);
        long length = ends.get(NativeLayouts.LE_LONG, (local + 1) << 3) - start;
        MemorySegment.copy(chunk.bytes(column), start, data, cursor, length);
        cursor += length;
        if (nullable && !Validity.isValid(chunk.validity(column), local)) {
          view.setNull(row);
        }
        next++;
      }
      endOffsets.set(NativeLayouts.LE_INT, (base + row + 1) << 2, (int) cursor);
    }
    out.commitUtf8(0, window);
    return total + 4L * count;
  }
}
