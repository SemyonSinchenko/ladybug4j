package io.github.semyonsinchenko.ladybug4j.function.row;

import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.Validity;
import io.github.semyonsinchenko.ladybug4j.function.kernel.OrderKeyDefinitions;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;

/**
 * The row-format owner of the Boolean form: bit-packed geometry for hash-table and sort-run
 * buffers, one byte per value for result buffers, store, load, range copy, gather copy,
 * single-value copy, and the two-byte order-key encoding.
 *
 * <p>Lifetime: stateless utility.
 */
public final class BooleanValues {

  private static final ValueLayout.OfShort BE_SHORT =
      ValueLayout.JAVA_SHORT_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN);

  private BooleanValues() {}

  /** Appends {@code count} values of {@code view} at {@code positions} into {@code out}. */
  public static void append(
      boolean packed,
      VectorView view,
      int[] positions,
      int count,
      MemorySegment out,
      long startRow) {
    if (packed) {
      // Fresh buffers are zeroed and rows are appended once, so only true bits are set.
      for (int i = 0; i < count; i++) {
        if (view.getBoolean(positions[i])) {
          Validity.setValid(out, startRow + i);
        }
      }
      return;
    }
    for (int i = 0; i < count; i++) {
      out.set(ValueLayout.JAVA_BYTE, startRow + i, view.getBoolean(positions[i]) ? (byte) 1 : 0);
    }
  }

  /** Appends {@code count} rows of {@code in} selected by {@code rows} into {@code out}. */
  public static void appendRows(
      boolean packed, MemorySegment in, long[] rows, int count, MemorySegment out, long startRow) {
    for (int i = 0; i < count; i++) {
      boolean value = at(packed, in, rows[i]);
      if (packed) {
        if (value) {
          Validity.setValid(out, startRow + i);
        }
      } else {
        out.set(ValueLayout.JAVA_BYTE, startRow + i, value ? (byte) 1 : 0);
      }
    }
  }

  /** The Boolean value of {@code row}: one bit in a packed buffer, one byte otherwise. */
  public static boolean at(boolean packed, MemorySegment in, long row) {
    return packed ? Validity.isValid(in, row) : in.get(ValueLayout.JAVA_BYTE, row) != 0;
  }

  /**
   * Copies rows {@code [start, start + count)} of {@code in} into {@code out} rows {@code [0,
   * count)}.
   */
  public static void copyRange(
      boolean packed,
      MemorySegment in,
      MemorySegment validity,
      long start,
      int count,
      ValueVector out) {
    VectorView view = out.openWriteView(0, count);
    for (int i = 0; i < count; i++) {
      view.setBoolean(i, at(packed, in, start + i));
    }
    RowValidity.copyRange(validity, start, count, view);
  }

  /**
   * Copies {@code rows[from..from + count)} of {@code in} into {@code out} rows {@code [0, count)}.
   */
  public static void gather(
      boolean packed,
      MemorySegment in,
      MemorySegment validity,
      long[] rows,
      int from,
      int count,
      ValueVector out,
      int outRow) {
    VectorView view = out.openWriteView(outRow, outRow + count);
    for (int i = 0; i < count; i++) {
      view.setBoolean(i, at(packed, in, rows[from + i]));
    }
    RowValidity.copyGather(validity, rows, from, count, view);
  }

  /** Copies the Boolean value of {@code row} to {@code out} at {@code position}. */
  public static void copyValue(
      boolean packed, MemorySegment in, long row, VectorView out, int position) {
    out.setBoolean(position, at(packed, in, row));
  }

  /** Copies a Boolean value from another vector. */
  public static void copyVectorValue(VectorView source, int row, VectorView out, int position) {
    out.setBoolean(position, source.getBoolean(row));
  }

  /**
   * Encodes the Boolean order keys of {@code positions} into {@code records}, each at {@code at + i
   * * stride}: a zero value byte, then the normalized two-byte pattern, a null filled with ones.
   */
  public static void encodeOrderKeys(
      VectorView view,
      int[] positions,
      int count,
      MemorySegment records,
      long at,
      long stride,
      boolean desc) {
    short mask = desc ? (short) 0xFFFF : 0;
    short isNull = desc ? 0 : (short) 0xFFFF;
    boolean nullable = view.mayHaveNulls();
    for (int i = 0; i < count; i++, at += stride) {
      int position = positions[i];
      short encoded =
          nullable && !view.isValid(position)
              ? isNull
              : OrderKeyDefinitions.normalizeBool(view.getBoolean(position), mask);
      records.set(BE_SHORT, at, encoded);
    }
  }
}
