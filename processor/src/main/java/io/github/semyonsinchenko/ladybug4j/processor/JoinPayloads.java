package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.memory.CopyReason;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.vector.Validity;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;

/**
 * Writes flat build payloads of matched join rows into probe output vectors: column {@code column}
 * of build row {@code rows[i]} goes to output row {@code positions[i]}, for ascending positions.
 * Each call resets the output vector to a window of {@code window} rows, so rows outside the
 * written positions read as valid empty values that no selection reaches. Values are read straight
 * from the build chunks' off-heap columns; nothing is allocated per row.
 */
final class JoinPayloads {

  private static final ValueLayout.OfShort LE_SHORT =
      ValueLayout.JAVA_SHORT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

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
    VectorView view = out.openWriteView(0, window);
    boolean nullable = view.layout().nullable();
    if (nullable) {
      view.fillAllValid();
    }
    int mask = table.chunkMask;
    for (int i = 0; i < count; i++) {
      int row = rows[i];
      RowBuffer chunk = table.payloadChunk(row);
      long local = row & mask;
      int position = positions[i];
      if (nullable && !Validity.isValid(chunk.validity(column), local)) {
        view.setNull(position);
        continue;
      }
      MemorySegment values = chunk.values(column);
      switch (kind) {
        case FIXED -> {
          switch (width) {
            case 8 -> view.setLong(position, values.get(SelectionEdits.LE_LONG, local << 3));
            case 4 -> view.setInt(position, values.get(SelectionEdits.LE_INT, local << 2));
            case 2 -> view.setShort(position, values.get(LE_SHORT, local << 1));
            default -> view.setByte(position, values.get(ValueLayout.JAVA_BYTE, local));
          }
        }
        case BOOLEAN -> view.setBoolean(position, values.get(ValueLayout.JAVA_BYTE, local) != 0);
        case INTERNAL_ID ->
            view.setId(
                position,
                values.get(SelectionEdits.LE_LONG, local << 3),
                chunk.offsets(column).get(SelectionEdits.LE_LONG, local << 3));
        case STRING -> throw new IllegalStateException("strings are written by writeStrings");
      }
    }
    return (long) (kind == RowBuffer.Kind.INTERNAL_ID ? 16 : width) * count;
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
          ends.get(SelectionEdits.LE_LONG, (local + 1) << 3)
              - ends.get(SelectionEdits.LE_LONG, local << 3);
    }
    long cursor = out.reserveUtf8(0, total);
    VectorView view = out.openWriteView(0, window);
    MemorySegment data = view.data();
    MemorySegment endOffsets = view.offsets();
    long base = view.base();
    boolean nullable = view.layout().nullable();
    if (nullable) {
      view.fillAllValid();
    }
    int next = 0;
    for (int row = 0; row < window; row++) {
      if (next < count && positions[next] == row) {
        int buildRow = rows[next];
        RowBuffer chunk = table.payloadChunk(buildRow);
        long local = buildRow & mask;
        MemorySegment ends = chunk.offsets(column);
        long start = ends.get(SelectionEdits.LE_LONG, local << 3);
        long length = ends.get(SelectionEdits.LE_LONG, (local + 1) << 3) - start;
        MemorySegment.copy(chunk.bytes(column), start, data, cursor, length);
        cursor += length;
        if (nullable && !Validity.isValid(chunk.validity(column), local)) {
          view.setNull(row);
        }
        next++;
      }
      endOffsets.set(SelectionEdits.LE_INT, (base + row + 1) << 2, (int) cursor);
    }
    out.commitUtf8(0, window);
    return total + 4L * count;
  }
}
