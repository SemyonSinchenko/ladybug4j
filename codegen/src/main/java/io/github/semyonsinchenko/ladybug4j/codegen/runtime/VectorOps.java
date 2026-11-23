package io.github.semyonsinchenko.ladybug4j.codegen.runtime;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.vector.Validity;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * Precompiled helpers generated stages call for little-endian value and bit access and for checked
 * UTF-8 range reads. Every method is a small static method the JIT inlines; none allocates.
 *
 * <p>Lifetime: stateless.
 */
public final class VectorOps {

  /** The helper ABI version. */
  public static final int VERSION = 7;

  private VectorOps() {}

  /** The 64 bits of {@code bitmap} from bit {@code bit}, unaligned; bits past the end read zero. */
  public static long word(MemorySegment bitmap, long bit) {
    return Validity.loadWord(bitmap, bit);
  }

  /** Bit {@code bit} of {@code bitmap}. */
  public static boolean bit(MemorySegment bitmap, long bit) {
    return Validity.isValid(bitmap, bit);
  }

  /**
   * The aligned 64-bit word {@code word} of a stage-owned or output bitmap at base 0; bytes past
   * the end of a bitmap whose capacity is not a multiple of 64 read as zero.
   */
  public static long wordAt(MemorySegment bitmap, int word) {
    long offset = (long) word << 3;
    if (offset + 8 <= bitmap.byteSize()) {
      return bitmap.get(NativeLayouts.LE_LONG, offset);
    }
    return Validity.loadWord(bitmap, offset << 3);
  }

  /**
   * Stores the aligned 64-bit word {@code word} of a stage-owned or output bitmap at base 0. Only
   * the bitmap's own bytes are written when its capacity is not a multiple of 64.
   */
  public static void storeWord(MemorySegment bitmap, int word, long bits) {
    long offset = (long) word << 3;
    if (offset + 8 <= bitmap.byteSize()) {
      bitmap.set(NativeLayouts.LE_LONG, offset, bits);
      return;
    }
    for (long at = offset; at < bitmap.byteSize(); at++) {
      bitmap.set(ValueLayout.JAVA_BYTE, at, (byte) (bits >>> ((at - offset) << 3)));
    }
  }

  /** Sets or clears bit {@code bit} of {@code bitmap}. */
  public static void setBit(MemorySegment bitmap, long bit, boolean value) {
    if (value) {
      Validity.setValid(bitmap, bit);
    } else {
      Validity.setNull(bitmap, bit);
    }
  }

  /** The little-endian {@code INT64} at row {@code row}. */
  public static long longAt(MemorySegment data, long row) {
    return data.get(NativeLayouts.LE_LONG, row << 3);
  }

  /** The low word of the 16-byte little-endian value at row {@code row}. */
  public static long int128LowAt(MemorySegment data, long row) {
    return data.get(NativeLayouts.LE_LONG, row << 4);
  }

  /** The high word of the 16-byte little-endian value at row {@code row}. */
  public static long int128HighAt(MemorySegment data, long row) {
    return data.get(NativeLayouts.LE_LONG, (row << 4) + 8);
  }

  /**
   * Stores the 16-byte little-endian value of words {@code low} and {@code high} at row {@code
   * row}.
   */
  public static void setInt128(MemorySegment data, long row, long low, long high) {
    data.set(NativeLayouts.LE_LONG, row << 4, low);
    data.set(NativeLayouts.LE_LONG, (row << 4) + 8, high);
  }

  /** The little-endian {@code INT32} at row {@code row}. */
  public static int intAt(MemorySegment data, long row) {
    return data.get(NativeLayouts.LE_INT, row << 2);
  }

  /** The little-endian 16-bit value at row {@code row}. */
  public static short shortAt(MemorySegment data, long row) {
    return data.get(NativeLayouts.LE_SHORT, row << 1);
  }

  /** The 8-bit value at row {@code row}. */
  public static byte byteAt(MemorySegment data, long row) {
    return data.get(java.lang.foreign.ValueLayout.JAVA_BYTE, row);
  }

  /** The little-endian {@code DOUBLE} at row {@code row}, with its exact bits. */
  public static double doubleAt(MemorySegment data, long row) {
    return data.get(NativeLayouts.LE_DOUBLE, row << 3);
  }

  /** The little-endian {@code FLOAT} at row {@code row}, with its exact bits. */
  public static float floatAt(MemorySegment data, long row) {
    return data.get(NativeLayouts.LE_FLOAT, row << 2);
  }

  /** Stores the little-endian {@code DOUBLE} at row {@code row}. */
  public static void setDouble(MemorySegment data, long row, double value) {
    data.set(NativeLayouts.LE_DOUBLE, row << 3, value);
  }

  /** Stores the little-endian {@code FLOAT} at row {@code row}. */
  public static void setFloat(MemorySegment data, long row, float value) {
    data.set(NativeLayouts.LE_FLOAT, row << 2, value);
  }

  /** Stores the little-endian 16-bit value at row {@code row}. */
  public static void setShort(MemorySegment data, long row, short value) {
    data.set(NativeLayouts.LE_SHORT, row << 1, value);
  }

  /** Stores the 8-bit value at row {@code row}. */
  public static void setByte(MemorySegment data, long row, byte value) {
    data.set(java.lang.foreign.ValueLayout.JAVA_BYTE, row, value);
  }

  /** Stores the little-endian {@code INT64} at row {@code row}. */
  public static void setLong(MemorySegment data, long row, long value) {
    data.set(NativeLayouts.LE_LONG, row << 3, value);
  }

  /** Stores the little-endian {@code INT32} at row {@code row}. */
  public static void setInt(MemorySegment data, long row, int value) {
    data.set(NativeLayouts.LE_INT, row << 2, value);
  }

  /**
   * The UTF-8 range of buffer row {@code base + row}, packed as its start in the low 32 bits and
   * its length in the high 32 bits, so a stage reads both offsets once per value (change 135.18).
   * The range is checked against the data region and the {@code int} length range per value, as the
   * interpreter's operands check it: interior offsets are monotonic only as long as no producer
   * writes the offsets segment directly.
   */
  public static long utf8Range(MemorySegment data, MemorySegment offsets, int base, int row) {
    long index = (long) base + row;
    long start = offsets.get(NativeLayouts.LE_INT, index << 2) & 0xFFFFFFFFL;
    long end = offsets.get(NativeLayouts.LE_INT, (index + 1) << 2) & 0xFFFFFFFFL;
    if (start > end || end > data.byteSize() || end - start > Integer.MAX_VALUE) {
      throw outsideData(start, end, row, data.byteSize());
    }
    return start | ((end - start) << 32);
  }

  /** The start of a range {@link #utf8Range} returned. */
  public static long utf8Start(long range) {
    return range & 0xFFFFFFFFL;
  }

  /** The length of a range {@link #utf8Range} returned. */
  public static int utf8Length(long range) {
    return (int) (range >>> 32);
  }

  private static IllegalStateException outsideData(long start, long end, int row, long bytes) {
    return new IllegalStateException(
        "UTF-8 offsets ["
            + start
            + ", "
            + end
            + ") of row "
            + row
            + " leave the "
            + bytes
            + "-byte data region");
  }

  /**
   * The bits of mask word {@code word} that an {@code ALL} selection of rows {@code [start, end)}
   * sets, so a stage derives the word instead of reading a mask its frame never filled.
   */
  public static long rangeWord(int start, int end, int word) {
    long from = Math.max(start, (long) word << 6);
    long to = Math.min(end, ((long) word << 6) + 64);
    if (from >= to) {
      return 0L;
    }
    int bits = (int) (to - from);
    return (bits == 64 ? -1L : (1L << bits) - 1) << (from & 63);
  }

  /** The low {@code bits} bits set, for {@code bits} in {@code [0, 64]}. */
  public static long lowBits(int bits) {
    return bits >= 64 ? -1L : (1L << bits) - 1;
  }
}
