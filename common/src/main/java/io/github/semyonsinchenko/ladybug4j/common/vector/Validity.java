package io.github.semyonsinchenko.ladybug4j.common.vector;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * Stateless utility over Arrow-polarity, least-significant-bit-first validity bitmaps. Internal
 * validity bit {@code 1} means valid and bit {@code 0} means null; this is the opposite polarity of
 * the native Ladybug null masks, which {@link #invertNativeNullMask} converts exactly once at
 * import.
 *
 * <p>All ranges may start at unaligned bit positions, and range operations preserve every bit
 * outside the requested range. Segment bounds are checked by the segments themselves; the utility
 * never reads a native database.
 *
 * <p>Lifetime: stateless utility ({@code IMMUTABLE_PLAN} semantics, no state).
 */
public final class Validity {

  /** LSB-first bitmaps are little-endian words: bit {@code k} of the word is bit {@code k}. */
  private static final ValueLayout.OfLong WORD = LeLayouts.LONG;

  private Validity() {}

  /** Whether the validity bit at {@code bitIndex} is set (valid). */
  public static boolean isValid(MemorySegment validity, long bitIndex) {
    return (validity.get(ValueLayout.JAVA_BYTE, byteIndex(bitIndex)) >>> bitInByte(bitIndex) & 1)
        != 0;
  }

  /** Sets the validity bit at {@code bitIndex} to valid. */
  public static void setValid(MemorySegment validity, long bitIndex) {
    int byteIndex = byteIndex(bitIndex);
    byte bits = validity.get(ValueLayout.JAVA_BYTE, byteIndex);
    validity.set(ValueLayout.JAVA_BYTE, byteIndex, (byte) (bits | (1 << bitInByte(bitIndex))));
  }

  /** Sets the validity bit at {@code bitIndex} to null. */
  public static void setNull(MemorySegment validity, long bitIndex) {
    int byteIndex = byteIndex(bitIndex);
    byte bits = validity.get(ValueLayout.JAVA_BYTE, byteIndex);
    validity.set(ValueLayout.JAVA_BYTE, byteIndex, (byte) (bits & ~(1 << bitInByte(bitIndex))));
  }

  /**
   * Fills {@code [fromBit, toBitExclusive)} with valid or null bits. An empty range is a no-op;
   * every bit outside the range is preserved. Whole 64-bit words inside the range are written at
   * once; only the unaligned edges are written bit by bit.
   */
  public static void fillRange(
      MemorySegment validity, long fromBit, long toBitExclusive, boolean valid) {
    checkRange(fromBit, toBitExclusive);
    long bit = fromBit;
    for (; bit < toBitExclusive && (bit & 63) != 0; bit++) {
      setBit(validity, bit, valid);
    }
    long word = valid ? -1L : 0L;
    for (; bit + 64 <= toBitExclusive; bit += 64) {
      validity.set(WORD, bit >>> 3, word);
    }
    for (; bit < toBitExclusive; bit++) {
      setBit(validity, bit, valid);
    }
  }

  /**
   * The number of set bits in {@code [fromBit, toBitExclusive)}, counted a 64-bit word at a time
   * with bit-by-bit unaligned edges. For validity bitmaps this is the valid-row count; for native
   * null masks it is the null count.
   */
  public static long countSetBits(MemorySegment bitmap, long fromBit, long toBitExclusive) {
    checkRange(fromBit, toBitExclusive);
    long count = 0;
    long bit = fromBit;
    for (; bit < toBitExclusive && (bit & 63) != 0; bit++) {
      if (isValid(bitmap, bit)) {
        count++;
      }
    }
    for (; bit + 64 <= toBitExclusive; bit += 64) {
      count += Long.bitCount(bitmap.get(WORD, bit >>> 3));
    }
    for (; bit < toBitExclusive; bit++) {
      if (isValid(bitmap, bit)) {
        count++;
      }
    }
    return count;
  }

  /** Whether every validity bit in {@code [fromBit, toBitExclusive)} is valid. */
  public static boolean allValid(MemorySegment validity, long fromBit, long toBitExclusive) {
    return countSetBits(validity, fromBit, toBitExclusive) == toBitExclusive - fromBit;
  }

  /**
   * Copies {@code bits} bits from {@code src} at {@code srcBit} into {@code dst} at {@code dstBit}.
   * Both ranges may be unaligned; only the copied bits are written.
   */
  public static void copyRange(
      MemorySegment src, long srcBit, MemorySegment dst, long dstBit, long bits) {
    checkBits(bits);
    for (long i = 0; i < bits; i++) {
      if (isValid(src, srcBit + i)) {
        setValid(dst, dstBit + i);
      } else {
        setNull(dst, dstBit + i);
      }
    }
  }

  /**
   * The one named native-null-to-Arrow-validity operation. Ladybug null masks use bit {@code 1} =
   * null while Arrow validity uses bit {@code 1} = valid, so a native null bit of {@code 1} becomes
   * an Arrow validity bit of {@code 0} and a native bit of {@code 0} (non-null) becomes {@code 1}
   * (valid). Inverts exactly the requested range once and preserves every adjacent destination bit.
   */
  public static void invertNativeNullMask(
      MemorySegment nativeNulls, long srcBit, MemorySegment validity, long dstBit, long bits) {
    checkBits(bits);
    for (long i = 0; i < bits; i++) {
      if (isValid(nativeNulls, srcBit + i)) {
        setNull(validity, dstBit + i);
      } else {
        setValid(validity, dstBit + i);
      }
    }
  }

  /**
   * Zeroes every validity bit at index {@code >= exposedCount} up to {@code capacityBits}, so a
   * published result never exposes stale validity tail bits.
   */
  public static void clearPublicationTail(
      MemorySegment validity, long exposedCount, long capacityBits) {
    if (exposedCount < 0 || capacityBits < exposedCount) {
      throw new IllegalArgumentException(
          "invalid publication tail: exposed " + exposedCount + ", capacity bits " + capacityBits);
    }
    fillRange(validity, exposedCount, capacityBits, false);
  }

  private static void setBit(MemorySegment validity, long bitIndex, boolean valid) {
    if (valid) {
      setValid(validity, bitIndex);
    } else {
      setNull(validity, bitIndex);
    }
  }

  private static void checkRange(long fromBit, long toBitExclusive) {
    if (fromBit < 0 || toBitExclusive < fromBit) {
      throw new IllegalArgumentException(
          "invalid validity range [" + fromBit + ", " + toBitExclusive + ")");
    }
  }

  private static void checkBits(long bits) {
    if (bits < 0) {
      throw new IllegalArgumentException("negative bit count: " + bits);
    }
  }

  private static int byteIndex(long bitIndex) {
    if (bitIndex < 0) {
      throw new IllegalArgumentException("negative bit index: " + bitIndex);
    }
    return (int) (bitIndex >>> 3);
  }

  private static int bitInByte(long bitIndex) {
    return (int) (bitIndex & 7);
  }
}
