package io.github.semyonsinchenko.ladybug4j.function.row;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.Validity;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;

/**
 * The row-format owner of the UTF-8 form: {@code int64} end offsets plus an out-of-line byte heap,
 * store, {@code start}/{@code length} loads with the ordered-offset check, range copy, gather copy,
 * the window copy a join probe uses, single-value copy, and the order-key encoding (a 12-byte
 * prefix plus one length byte).
 *
 * <p>The append protocol is the caller's: it reserves the bytes, then calls an owner method with an
 * ascending cursor and commits the vector afterwards. The owner writes the end offsets and validity
 * it owns and allocates nothing.
 *
 * <p>Lifetime: stateless utility.
 */
public final class Utf8Values {

  /** The prefix bytes of an order key; the length byte follows them. */
  public static final int ORDER_KEY_PREFIX_BYTES = 12;

  /** The length byte of a string longer than its prefix. */
  public static final int ORDER_KEY_LONG_STRING = ORDER_KEY_PREFIX_BYTES + 1;

  private static final ValueLayout.OfLong BE_LONG =
      ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN);
  private static final ValueLayout.OfInt BE_INT =
      ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN);

  private Utf8Values() {}

  /** The start byte of {@code row}: its previous end offset. */
  public static long start(MemorySegment ends, long row) {
    return ends.get(NativeLayouts.LE_LONG, row << 3);
  }

  /** The end byte of {@code row}. */
  public static long end(MemorySegment ends, long row) {
    return ends.get(NativeLayouts.LE_LONG, (row + 1) << 3);
  }

  /**
   * The length of {@code row}.
   *
   * @throws IllegalStateException when the offsets are not ordered or the range is not an int
   */
  public static int length(MemorySegment ends, long row) {
    long start = start(ends, row);
    long end = end(ends, row);
    if (end < start || end - start > Integer.MAX_VALUE) {
      throw new IllegalStateException(
          "UTF-8 offsets [" + start + ", " + end + ") of row " + row + " are not ordered");
    }
    return (int) (end - start);
  }

  /** The bytes of {@code positions} of {@code view}, summed for the caller's reservation. */
  public static long byteCount(VectorView view, int[] positions, int count) {
    long total = 0;
    for (int i = 0; i < count; i++) {
      int row = positions[i];
      total += view.utf8End(row) - view.utf8Start(row);
    }
    return total;
  }

  /**
   * Appends the bytes of {@code positions} of {@code view} into {@code bytes} at {@code cursor} and
   * writes the end offsets at {@code startRow}; returns the new cursor.
   */
  public static long append(
      VectorView view,
      int[] positions,
      int count,
      MemorySegment bytes,
      MemorySegment ends,
      long startRow,
      long cursor) {
    MemorySegment source = view.data();
    for (int i = 0; i < count; i++) {
      int row = positions[i];
      long start = view.utf8Start(row);
      long length = view.utf8End(row) - start;
      MemorySegment.copy(source, start, bytes, cursor, length);
      cursor += length;
      ends.set(NativeLayouts.LE_LONG, (startRow + i + 1) << 3, cursor);
    }
    return cursor;
  }

  /**
   * Appends {@code rows[from..from + count)} of {@code in} into {@code bytes} at {@code cursor} and
   * writes the end offsets at {@code startRow}; returns the new cursor.
   */
  public static long appendRows(
      MemorySegment inBytes,
      MemorySegment inEnds,
      long[] rows,
      int count,
      MemorySegment bytes,
      MemorySegment ends,
      long startRow,
      long cursor) {
    for (int i = 0; i < count; i++) {
      long start = start(inEnds, rows[i]);
      long length = end(inEnds, rows[i]) - start;
      MemorySegment.copy(inBytes, start, bytes, cursor, length);
      cursor += length;
      ends.set(NativeLayouts.LE_LONG, (startRow + i + 1) << 3, cursor);
    }
    return cursor;
  }

  /**
   * Appends the values of {@code positions} of {@code view} to the UTF-8 vector {@code target} at
   * its sequential append row {@code targetRow}, with the vector's int32 offsets: one reservation,
   * the bytes, the end offsets, then the commit. Returns the copied bytes, offsets included.
   * Validity stays the caller's.
   */
  public static long appendToVector(
      VectorView view, int[] positions, int count, ValueVector target, int targetRow) {
    if (count == 0) {
      return 0;
    }
    long total = byteCount(view, positions, count);
    long cursor = target.reserveUtf8(targetRow, total);
    // The target appends at base zero; its grown data region and offsets are written directly.
    MemorySegment bytes = target.dataSnapshot();
    MemorySegment ends = target.utf8AppendOffsets(targetRow + count);
    MemorySegment source = view.data();
    for (int i = 0; i < count; i++) {
      int row = positions[i];
      long start = view.utf8Start(row);
      long length = view.utf8End(row) - start;
      MemorySegment.copy(source, start, bytes, cursor, length);
      cursor += length;
      ends.set(NativeLayouts.LE_INT, ((long) targetRow + i + 1) << 2, (int) cursor);
    }
    target.commitUtf8(targetRow, count);
    return total + 4L * count;
  }

  /** The bytes of {@code rows} of a stored column, summed for the caller's reservation. */
  public static long storedByteCount(MemorySegment ends, long[] rows, int from, int count) {
    long total = 0;
    for (int i = 0; i < count; i++) {
      long row = rows[from + i];
      total += end(ends, row) - start(ends, row);
    }
    return total;
  }

  /** The bytes of rows {@code [from, from + count)} of a stored column. */
  public static long storedRangeByteCount(MemorySegment ends, long from, int count) {
    return end(ends, from + count - 1) - start(ends, from);
  }

  /**
   * Copies rows {@code [start, start + count)} of the stored bytes into {@code out}: one
   * reservation, the bytes, the int32 end offsets, validity, then the commit.
   */
  public static void copyRange(
      MemorySegment bytes,
      MemorySegment ends,
      MemorySegment validity,
      long start,
      int count,
      ValueVector out) {
    long first = start(ends, start);
    long last = end(ends, start + count - 1);
    long cursor = out.reserveUtf8(0, last - first);
    VectorView view = out.openWriteView(0, count);
    MemorySegment data = view.data();
    MemorySegment endOffsets = view.offsets();
    long base = view.base();
    MemorySegment.copy(bytes, first, data, cursor, last - first);
    for (int i = 0; i < count; i++) {
      long end = end(ends, start + i);
      endOffsets.set(NativeLayouts.LE_INT, (base + i + 1) << 2, (int) (cursor + end - first));
    }
    RowValidity.copyRange(validity, start, count, view);
    out.commitUtf8(0, count);
  }

  /**
   * Copies {@code rows[from..from + count)} of the stored bytes into {@code out} rows {@code
   * [outRow, outRow + count)}: one reservation, the bytes, the int32 end offsets, validity, then
   * the commit.
   */
  public static void gather(
      MemorySegment bytes,
      MemorySegment ends,
      MemorySegment validity,
      long[] rows,
      int from,
      int count,
      ValueVector out,
      int outRow) {
    long total = storedByteCount(ends, rows, from, count);
    long cursor = out.reserveUtf8(outRow, total);
    VectorView view = out.openWriteView(outRow, outRow + count);
    MemorySegment data = view.data();
    MemorySegment endOffsets = view.offsets();
    long base = view.base();
    MemorySegment validitySegment = validity;
    boolean nullable = view.layout().nullable();
    if (nullable) {
      view.fillAllValid();
    }
    for (int i = 0; i < count; i++) {
      long row = rows[from + i];
      long start = start(ends, row);
      long length = end(ends, row) - start;
      MemorySegment.copy(bytes, start, data, cursor, length);
      cursor += length;
      endOffsets.set(NativeLayouts.LE_INT, (base + i + 1) << 2, (int) cursor);
      if (nullable && !Validity.isValid(validitySegment, row)) {
        view.setNull(i);
      }
    }
    out.commitUtf8(outRow, count);
  }

  /**
   * Appends one stored value to {@code out} at {@code position}, as the flat copy protocol does.
   */
  public static void copyOne(
      ValueVector out, int position, MemorySegment bytes, long start, long length) {
    out.appendUtf8(position, bytes, start, length);
  }

  /**
   * Encodes the UTF-8 order keys of {@code positions} into {@code records}, each at {@code at + i *
   * stride}: the null byte, a 12-byte zero-padded prefix, then the length byte.
   */
  public static void encodeOrderKeys(
      VectorView view,
      int[] positions,
      int count,
      MemorySegment records,
      long at,
      long stride,
      boolean desc) {
    MemorySegment data = view.data();
    for (int i = 0; i < count; i++, at += stride) {
      int position = positions[i];
      if (view.mayHaveNulls() && !view.isValid(position)) {
        encodeNullOrderKey(records, at, desc);
        continue;
      }
      long start = view.utf8Start(position);
      encodeOrderKey(records, at, data, start, view.utf8End(position) - start, desc);
    }
  }

  /** Encodes a null UTF-8 order key at {@code at} of {@code records}: every byte all ones. */
  public static void encodeNullOrderKey(MemorySegment records, long at, boolean desc) {
    byte flag = desc ? (byte) 0xFF : 0;
    long mask = desc ? -1L : 0L;
    records.set(ValueLayout.JAVA_BYTE, at, (byte) ~flag);
    records.set(BE_LONG, at + 1, ~mask);
    records.set(BE_INT, at + 9, (int) ~mask);
    records.set(ValueLayout.JAVA_BYTE, at + 13, (byte) ~flag);
  }

  /**
   * Encodes the UTF-8 order key of the {@code length} bytes at {@code start} of {@code data} at
   * {@code at} of {@code records}: the null byte, the 12-byte zero-padded prefix, the length byte.
   * {@link #encodeOrderKeys} and the generated top-k stage both call it.
   */
  public static void encodeOrderKey(
      MemorySegment records, long at, MemorySegment data, long start, long length, boolean desc) {
    byte flag = desc ? (byte) 0xFF : 0;
    long mask = desc ? -1L : 0L;
    long high;
    int low;
    if (length >= ORDER_KEY_PREFIX_BYTES) {
      high = data.get(BE_LONG, start);
      low = data.get(BE_INT, start + 8);
    } else {
      high = 0;
      low = 0;
      for (int b = 0; b < length; b++) {
        long value = Byte.toUnsignedLong(data.get(ValueLayout.JAVA_BYTE, start + b));
        if (b < 8) {
          high |= value << (56 - 8 * b);
        } else {
          low |= (int) (value << (24 - 8 * (b - 8)));
        }
      }
    }
    records.set(ValueLayout.JAVA_BYTE, at, flag);
    records.set(BE_LONG, at + 1, high ^ mask);
    records.set(BE_INT, at + 9, low ^ (int) mask);
    records.set(
        ValueLayout.JAVA_BYTE, at + 13, (byte) (Math.min(length, ORDER_KEY_LONG_STRING) ^ flag));
  }
}
