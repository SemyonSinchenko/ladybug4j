package io.github.semyonsinchenko.ladybug4j.spike.exec;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;

/**
 * Little-endian element access to Arrow-layout segments, by element index. Every backend reads and
 * writes buffers only through these methods (or, in the hand-inlined kernel form, through the same
 * layouts), so all variants touch memory identically. Validity bitmaps use Arrow polarity (bit
 * {@code 1} is valid) and are allocated in whole 8-byte words with one spare word, so a 64-bit read
 * at any bit offset of the batch stays in bounds.
 */
public final class Mem {
  public static final ValueLayout.OfLong LONG_LE =
      ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
  public static final ValueLayout.OfDouble DOUBLE_LE =
      ValueLayout.JAVA_DOUBLE_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

  private Mem() {}

  public static long i64(MemorySegment segment, long index) {
    return segment.get(LONG_LE, index << 3);
  }

  public static double f64(MemorySegment segment, long index) {
    return segment.get(DOUBLE_LE, index << 3);
  }

  public static long lo128(MemorySegment segment, long index) {
    return segment.get(LONG_LE, index << 4);
  }

  public static long hi128(MemorySegment segment, long index) {
    return segment.get(LONG_LE, (index << 4) + 8);
  }

  public static void setI64(MemorySegment segment, long index, long value) {
    segment.set(LONG_LE, index << 3, value);
  }

  public static void setF64(MemorySegment segment, long index, double value) {
    segment.set(DOUBLE_LE, index << 3, value);
  }

  public static void set128(MemorySegment segment, long index, long high, long low) {
    segment.set(LONG_LE, index << 4, low);
    segment.set(LONG_LE, (index << 4) + 8, high);
  }

  public static boolean bit(MemorySegment validity, long bitIndex) {
    return ((validity.get(LONG_LE, (bitIndex >>> 6) << 3) >>> (bitIndex & 63)) & 1L) != 0;
  }

  public static void setBit(MemorySegment validity, long bitIndex, boolean valid) {
    long offset = (bitIndex >>> 6) << 3;
    long word = validity.get(LONG_LE, offset);
    long mask = 1L << (bitIndex & 63);
    validity.set(LONG_LE, offset, valid ? word | mask : word & ~mask);
  }

  /** The 64 validity bits starting at {@code bitIndex}, bit 0 being {@code bitIndex} itself. */
  public static long word(MemorySegment validity, long bitIndex) {
    long offset = (bitIndex >>> 6) << 3;
    int shift = (int) (bitIndex & 63);
    long low = validity.get(LONG_LE, offset) >>> shift;
    return shift == 0 ? low : low | (validity.get(LONG_LE, offset + 8) << (64 - shift));
  }

  /** Overwrites the {@code count} (1 to 64) validity bits starting at {@code bitIndex}. */
  public static void setBits(MemorySegment validity, long bitIndex, long bits, int count) {
    long mask = count == 64 ? -1L : (1L << count) - 1L;
    bits &= mask;
    long offset = (bitIndex >>> 6) << 3;
    int shift = (int) (bitIndex & 63);
    long word = validity.get(LONG_LE, offset);
    validity.set(LONG_LE, offset, (word & ~(mask << shift)) | (bits << shift));
    if (shift != 0 && shift + count > 64) {
      int spill = 64 - shift;
      long next = validity.get(LONG_LE, offset + 8);
      validity.set(LONG_LE, offset + 8, (next & ~(mask >>> spill)) | (bits >>> spill));
    }
  }
}
