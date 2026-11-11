package io.github.semyonsinchenko.ladybug4j.codegen.runtime;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.vector.Validity;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * Precompiled helpers generated stages call for little-endian value and bit access and for checked
 * UTF-8 start and length reads. Every method is a small static method the JIT inlines; none
 * allocates.
 *
 * <p>Lifetime: stateless.
 */
public final class VectorOps {

  /** The helper ABI version. */
  public static final int VERSION = 5;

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
   * The start of the UTF-8 value at buffer row {@code base + row}, checked against its end, the
   * data region, and the {@code int} length range, as the scalar operand checks it.
   */
  public static long utf8Start(MemorySegment data, MemorySegment offsets, int base, int row) {
    long index = (long) base + row;
    long start = offsets.get(NativeLayouts.LE_INT, index << 2) & 0xFFFFFFFFL;
    long end = offsets.get(NativeLayouts.LE_INT, (index + 1) << 2) & 0xFFFFFFFFL;
    if (start > end || end > data.byteSize() || end - start > Integer.MAX_VALUE) {
      throw new IllegalStateException(
          "UTF-8 offsets ["
              + start
              + ", "
              + end
              + ") of row "
              + row
              + " leave the "
              + data.byteSize()
              + "-byte data region");
    }
    return start;
  }

  /** The length of a UTF-8 value whose start {@link #utf8Start} has checked. */
  public static int utf8Length(MemorySegment offsets, int base, int row, long start) {
    long end = offsets.get(NativeLayouts.LE_INT, ((long) base + row + 1) << 2) & 0xFFFFFFFFL;
    return (int) (end - start);
  }

  /** The low {@code bits} bits set, for {@code bits} in {@code [0, 64]}. */
  public static long lowBits(int bits) {
    return bits >= 64 ? -1L : (1L << bits) - 1;
  }
}
