package io.github.semyonsinchenko.ladybug4j.common.vector.internal;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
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
  private static final ValueLayout.OfLong WORD = NativeLayouts.LE_LONG;

  /** The bytes past the byte of its last bit that every engine-allocated bitmap carries. */
  public static final int PADDING_BYTES = 8;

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
   * every bit outside the range is preserved, and no byte outside the range's bytes is touched. A
   * partial first or last byte is one masked write, whole bytes up to a word boundary are written
   * one by one, and whole 64-bit words at once.
   */
  public static void fillRange(
      MemorySegment validity, long fromBit, long toBitExclusive, boolean valid) {
    checkRange(fromBit, toBitExclusive);
    if (fromBit == toBitExclusive) {
      return;
    }
    long firstByte = fromBit >>> 3;
    long lastByte = (toBitExclusive - 1) >>> 3;
    int headMask = 0xFF << (int) (fromBit & 7);
    int tailMask = 0xFF >>> (7 - (int) ((toBitExclusive - 1) & 7));
    if (firstByte == lastByte) {
      fillByte(validity, firstByte, headMask & tailMask, valid);
      return;
    }
    fillByte(validity, firstByte, headMask, valid);
    byte fill = valid ? (byte) -1 : 0;
    long word = valid ? -1L : 0L;
    long at = firstByte + 1;
    for (; at < lastByte && (at & 7) != 0; at++) {
      validity.set(ValueLayout.JAVA_BYTE, at, fill);
    }
    for (; at + 8 <= lastByte; at += 8) {
      validity.set(WORD, at, word);
    }
    for (; at < lastByte; at++) {
      validity.set(ValueLayout.JAVA_BYTE, at, fill);
    }
    fillByte(validity, lastByte, tailMask, valid);
  }

  /** Sets ({@code valid}) or clears the bits of {@code mask} in byte {@code at}. */
  private static void fillByte(MemorySegment validity, long at, int mask, boolean valid) {
    byte bits = validity.get(ValueLayout.JAVA_BYTE, at);
    validity.set(ValueLayout.JAVA_BYTE, at, (byte) (valid ? bits | mask : bits & ~mask));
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

  /**
   * The 64 bits of {@code bitmap} starting at {@code bit}, which may be unaligned: bit {@code k} of
   * the result is bitmap bit {@code bit + k}. Bits past the end of the segment read as zero, so a
   * kernel can combine a whole selection word with the validity or value bits of a sliced vector
   * without tail handling. Inside a hot loop over a bitmap that {@link #wordsReadable} admits, use
   * {@link #loadPaddedWord}, which has no end-of-buffer branch.
   */
  public static long loadWord(MemorySegment bitmap, long bit) {
    long byteIndex = bit >>> 3;
    if (byteIndex + 9 <= bitmap.byteSize()) {
      return loadPaddedWord(bitmap, bit);
    }
    return loadWordNearEnd(bitmap, byteIndex, (int) (bit & 7));
  }

  /**
   * {@link #loadWord} for a bit whose word and following byte lie inside {@code bitmap}, as {@link
   * #wordsReadable} proves once per batch: two loads and no branch, so C2 compiles a loop around it
   * without a rarely taken path.
   */
  public static long loadPaddedWord(MemorySegment bitmap, long bit) {
    long byteIndex = bit >>> 3;
    int shift = (int) (bit & 7);
    long low = bitmap.get(WORD, byteIndex);
    long high = bitmap.get(ValueLayout.JAVA_BYTE, byteIndex + 8) & 0xFFL;
    // (high << 1) << (63 - shift) is high << (64 - shift), and zero for shift 0.
    return low >>> shift | (high << 1) << (63 - shift);
  }

  /**
   * Whether every 64-bit word load at a bit below {@code endBit} reads inside {@code bitmap} with
   * its following byte: true for every bitmap this engine allocates, which carries {@link
   * #PADDING_BYTES} past its last bit, and possibly false for a foreign or sliced one.
   */
  public static boolean wordsReadable(MemorySegment bitmap, long endBit) {
    return endBit <= 0 || ((endBit - 1) >>> 3) + 9 <= bitmap.byteSize();
  }

  /**
   * The bytes of an engine-allocated bitmap over {@code bits} bits: the bytes the bits occupy and
   * {@link #PADDING_BYTES} zero bytes, so a word load at any bit takes the word path.
   */
  public static long paddedBytes(long bits) {
    checkBits(bits);
    return ((bits + 7) >>> 3) + PADDING_BYTES;
  }

  /** The byte-wise path of {@link #loadWord} near the end of a foreign or sliced bitmap. */
  private static long loadWordNearEnd(MemorySegment bitmap, long byteIndex, int shift) {
    long size = bitmap.byteSize();
    long low = 0;
    long high = 0;
    for (int i = 0; i < 9 && byteIndex + i < size; i++) {
      long value = bitmap.get(ValueLayout.JAVA_BYTE, byteIndex + i) & 0xFF;
      if (i < 8) {
        low |= value << (i << 3);
      } else {
        high = value;
      }
    }
    return shift == 0 ? low : low >>> shift | high << (64 - shift);
  }

  /**
   * Writes the bits of {@code bits} that {@code mask} selects into word {@code word} of {@code
   * bitmap}, bitmap bits {@code 64 * word} to {@code 64 * word + 63}, and preserves every other
   * bit. A bitmap whose size is not a whole number of words is written byte by byte in its last
   * word, so a mask may name bits past the bitmap's end only when they are zero. Kernels write
   * Boolean and validity outputs one word at a time through it.
   */
  public static void storeWord(MemorySegment bitmap, int word, long mask, long bits) {
    long offset = (long) word << 3;
    if (offset + 8 <= bitmap.byteSize()) {
      storePaddedWord(bitmap, word, mask, bits);
      return;
    }
    storeWordNearEnd(bitmap, offset, mask, bits);
  }

  /**
   * {@link #storeWord} for a word that lies inside {@code bitmap}, as {@link #wordsReadable} proves
   * once per batch for the batch's last bit: one read-modify-write and no branch.
   */
  public static void storePaddedWord(MemorySegment bitmap, int word, long mask, long bits) {
    long offset = (long) word << 3;
    bitmap.set(WORD, offset, (bitmap.get(WORD, offset) & ~mask) | (bits & mask));
  }

  /** The byte-wise path of {@link #storeWord} in the last, partial word of a foreign bitmap. */
  private static void storeWordNearEnd(MemorySegment bitmap, long offset, long mask, long bits) {
    for (int i = 0; i < 8; i++) {
      int byteMask = (int) (mask >>> (i << 3)) & 0xFF;
      if (byteMask == 0) {
        continue;
      }
      int value = (int) (bits >>> (i << 3)) & byteMask;
      int old = bitmap.get(ValueLayout.JAVA_BYTE, offset + i) & 0xFF;
      bitmap.set(ValueLayout.JAVA_BYTE, offset + i, (byte) ((old & ~byteMask) | value));
    }
  }

  /** Whether every validity bit in {@code [fromBit, toBitExclusive)} is valid. */
  public static boolean allValid(MemorySegment validity, long fromBit, long toBitExclusive) {
    return countSetBits(validity, fromBit, toBitExclusive) == toBitExclusive - fromBit;
  }

  /**
   * Copies {@code bits} bits from {@code src} at {@code srcBit} into {@code dst} at {@code dstBit}.
   * Both ranges may be unaligned; only the copied bits are written, up to 64 bits per step.
   */
  public static void copyRange(
      MemorySegment src, long srcBit, MemorySegment dst, long dstBit, long bits) {
    checkBits(bits);
    checkCopy(src, srcBit, dst, dstBit, bits);
    long done = 0;
    while (done < bits) {
      long to = dstBit + done;
      int step = (int) Math.min(64 - (to & 63), bits - done);
      storeBits(dst, to, step, loadBits(src, srcBit + done, step));
      done += step;
    }
  }

  /**
   * Copies {@code bits} native Ladybug null bits ({@code 1} = null) from {@code nativeNulls} at
   * {@code srcBit} into Arrow-polarity {@code validity} at {@code dstBit}, inverting each bit once
   * and a word at a time. Both ranges may be unaligned. The destination bits after the copied range
   * up to the next 64-bit boundary are zeroed, so a producer that writes rows in ascending order
   * always leaves a clean publication tail. Returns whether any written validity bit is zero (a
   * null).
   */
  public static boolean copyInverted(
      MemorySegment nativeNulls, long srcBit, MemorySegment validity, long dstBit, long bits) {
    checkBits(bits);
    checkCopy(nativeNulls, srcBit, validity, dstBit, bits);
    long nullBits = 0;
    long done = 0;
    while (done < bits) {
      long to = dstBit + done;
      int step = (int) Math.min(64 - (to & 63), bits - done);
      long nativeWord = loadBits(nativeNulls, srcBit + done, step);
      nullBits |= nativeWord;
      done += step;
      long end = to + step;
      int tail = 0;
      if (done == bits && (end & 63) != 0) {
        // Final partial word: zero the rest of the word (inside the bitmap) in the same store.
        tail = (int) Math.min(64 - (end & 63), (validity.byteSize() << 3) - end);
      }
      storeBits(validity, to, step + tail, ~nativeWord & mask(step));
    }
    return nullBits != 0;
  }

  private static long mask(int bits) {
    return bits == 64 ? -1L : (1L << bits) - 1;
  }

  private static void checkCopy(
      MemorySegment src, long srcBit, MemorySegment dst, long dstBit, long bits) {
    if (srcBit < 0 || dstBit < 0) {
      throw new IllegalArgumentException("negative bit index: " + srcBit + ", " + dstBit);
    }
    // Both ranges are checked before the first write, so a rejected copy changes nothing.
    if (srcBit + bits > src.byteSize() << 3 || dstBit + bits > dst.byteSize() << 3) {
      throw new IndexOutOfBoundsException(
          "bit copy of "
              + bits
              + " bits from bit "
              + srcBit
              + " to bit "
              + dstBit
              + " leaves a "
              + src.byteSize()
              + "-byte source or "
              + dst.byteSize()
              + "-byte target");
    }
  }

  /**
   * The one named native-null-to-Arrow-validity operation. Ladybug null masks use bit {@code 1} =
   * null while Arrow validity uses bit {@code 1} = valid, so a native null bit of {@code 1} becomes
   * an Arrow validity bit of {@code 0} and a native bit of {@code 0} (non-null) becomes {@code 1}
   * (valid). Inverts exactly the requested range once, up to 64 bits per step, and preserves every
   * adjacent destination bit. Returns whether any imported bit was null.
   */
  public static boolean invertNativeNullMask(
      MemorySegment nativeNulls, long srcBit, MemorySegment validity, long dstBit, long bits) {
    checkBits(bits);
    if (srcBit < 0 || dstBit < 0) {
      throw new IllegalArgumentException("negative bit index: " + srcBit + ", " + dstBit);
    }
    // Both ranges are checked before the first write, so a rejected import changes nothing.
    if (srcBit + bits > nativeNulls.byteSize() << 3 || dstBit + bits > validity.byteSize() << 3) {
      throw new IndexOutOfBoundsException(
          "null-mask inversion of "
              + bits
              + " bits from bit "
              + srcBit
              + " to bit "
              + dstBit
              + " leaves a "
              + nativeNulls.byteSize()
              + "-byte source or "
              + validity.byteSize()
              + "-byte target");
    }
    long nullBits = 0;
    long done = 0;
    while (done < bits) {
      long dst = dstBit + done;
      // Step to the next destination word boundary, so middle steps store whole aligned words.
      int step = (int) Math.min(64 - (dst & 63), bits - done);
      long nativeWord = loadBits(nativeNulls, srcBit + done, step);
      nullBits |= nativeWord;
      storeBits(validity, dst, step, ~nativeWord);
      done += step;
    }
    return nullBits != 0;
  }

  /** The {@code count} (1 to 64) bits at {@code bit}, LSB-first; higher result bits are zero. */
  private static long loadBits(MemorySegment bitmap, long bit, int count) {
    long byteIndex = bit >>> 3;
    int shift = (int) (bit & 7);
    long word;
    if (byteIndex + 8 <= bitmap.byteSize()) {
      word = bitmap.get(WORD, byteIndex) >>> shift;
      if (shift + count > 64) {
        word |= (long) (bitmap.get(ValueLayout.JAVA_BYTE, byteIndex + 8) & 0xFF) << (64 - shift);
      }
    } else {
      // Near the end of the segment: read only the bytes the range touches.
      int bytes = (shift + count + 7) >>> 3;
      long raw = 0;
      for (int i = 0; i < bytes; i++) {
        raw |= (long) (bitmap.get(ValueLayout.JAVA_BYTE, byteIndex + i) & 0xFF) << (i << 3);
      }
      word = raw >>> shift;
    }
    return count == 64 ? word : word & ((1L << count) - 1);
  }

  /**
   * Writes the low {@code count} bits of {@code value} at {@code bit}, which must not cross a
   * 64-bit boundary; every other bit is preserved.
   */
  private static void storeBits(MemorySegment bitmap, long bit, int count, long value) {
    int shift = (int) (bit & 63);
    long mask = (count == 64 ? -1L : (1L << count) - 1) << shift;
    long wordByte = (bit >>> 6) << 3;
    if (wordByte + 8 <= bitmap.byteSize()) {
      long old = bitmap.get(WORD, wordByte);
      bitmap.set(WORD, wordByte, (old & ~mask) | ((value << shift) & mask));
      return;
    }
    // A bitmap whose size is not a whole number of words: update the touched bytes only.
    int firstByte = shift >>> 3;
    int lastByte = (shift + count - 1) >>> 3;
    for (int i = firstByte; i <= lastByte; i++) {
      long offset = wordByte + i;
      int byteMask = (int) (mask >>> (i << 3)) & 0xFF;
      int bits = (int) ((value << shift) >>> (i << 3)) & byteMask;
      int old = bitmap.get(ValueLayout.JAVA_BYTE, offset) & 0xFF;
      bitmap.set(ValueLayout.JAVA_BYTE, offset, (byte) ((old & ~byteMask) | bits));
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
