package io.github.semyonsinchenko.ladybug4j.codegen.runtime;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.vector.Validity;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import jdk.incubator.vector.VectorOperators;

/**
 * Precompiled helpers generated templates call for what Janino source cannot or should not express
 * directly: the unsigned Vector API comparison constants, whose names differ between JDK releases,
 * and little-endian loads and stores of values and 64-row bit words. Every method is a small static
 * method the JIT inlines; none allocates.
 *
 * <p>Lifetime: stateless.
 */
public final class VectorOps {

  /** The helper ABI version; part of the template ABI and so of every cache key. */
  public static final int VERSION = 2;

  /** The byte order of every value and bit-word load and store; generated templates name it. */
  public static final ByteOrder ORDER = NativeLayouts.ORDER;

  public static final VectorOperators.Comparison UNSIGNED_LT = VectorOperators.ULT;
  public static final VectorOperators.Comparison UNSIGNED_LE = VectorOperators.ULE;
  public static final VectorOperators.Comparison UNSIGNED_GT = VectorOperators.UGT;
  public static final VectorOperators.Comparison UNSIGNED_GE = VectorOperators.UGE;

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

  /** The little-endian {@code INT32} at row {@code row}. */
  public static int intAt(MemorySegment data, long row) {
    return data.get(NativeLayouts.LE_INT, row << 2);
  }

  /** Stores the little-endian {@code INT32} at row {@code row}. */
  public static void setInt(MemorySegment data, long row, int value) {
    data.set(NativeLayouts.LE_INT, row << 2, value);
  }

  /** The low {@code bits} bits set, for {@code bits} in {@code [0, 64]}. */
  public static long lowBits(int bits) {
    return bits >= 64 ? -1L : (1L << bits) - 1;
  }
}
