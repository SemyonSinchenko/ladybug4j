package io.github.semyonsinchenko.ladybug4j.function.string;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import jdk.incubator.vector.ByteVector;
import jdk.incubator.vector.VectorMask;
import jdk.incubator.vector.VectorOperators;
import jdk.incubator.vector.VectorSpecies;

/** Isolated Vector API implementations for confirmed-ASCII bytes. */
public final class AsciiVectorKernels {
  public static final VectorSpecies<Byte> SPECIES = ByteVector.SPECIES_PREFERRED;
  private static final ByteOrder ORDER = ByteOrder.nativeOrder();

  private AsciiVectorKernels() {}

  /** Confirms ASCII using full vector blocks and a scalar in-range tail. */
  public static StringEncodingFact confirmEncoding(MemorySegment bytes, long offset, int length) {
    StringKernels.checkRange(bytes, offset, length);
    int lanes = SPECIES.length();
    int i = 0;
    for (; i + lanes <= length; i += lanes) {
      ByteVector block = ByteVector.fromMemorySegment(SPECIES, bytes, offset + i, ORDER);
      if (block.compare(VectorOperators.LT, (byte) 0).anyTrue()) {
        return StringEncodingFact.VALID_UTF8_NON_ASCII;
      }
    }
    for (; i < length; i++) {
      if (bytes.get(ValueLayout.JAVA_BYTE, offset + i) < 0) {
        return StringEncodingFact.VALID_UTF8_NON_ASCII;
      }
    }
    return StringEncodingFact.ASCII;
  }

  public static boolean equals(ByteStringView left, ByteStringView right) {
    requireAscii(left.encodingFact(), right.encodingFact());
    return equals(left.bytes(), 0, left.length(), right.bytes(), 0, right.length(), null);
  }

  public static boolean equals(
      MemorySegment left,
      long leftOffset,
      int leftLength,
      MemorySegment right,
      long rightOffset,
      int rightLength,
      StringKernelMetrics metrics) {
    StringKernels.checkRange(left, leftOffset, leftLength);
    StringKernels.checkRange(right, rightOffset, rightLength);
    if (leftLength != rightLength) return false;
    int lanes = SPECIES.length();
    int i = 0;
    for (; i + lanes <= leftLength; i += lanes) {
      ByteVector a = ByteVector.fromMemorySegment(SPECIES, left, leftOffset + i, ORDER);
      ByteVector b = ByteVector.fromMemorySegment(SPECIES, right, rightOffset + i, ORDER);
      if (metrics != null) metrics.recordBytesExamined(2L * lanes);
      if (!a.eq(b).allTrue()) return false;
    }
    int tail = leftLength - i;
    if (tail > 0) {
      VectorMask<Byte> mask = SPECIES.indexInRange(0, tail);
      MemorySegment aTail = left.asSlice(leftOffset + i, tail);
      MemorySegment bTail = right.asSlice(rightOffset + i, tail);
      ByteVector a = ByteVector.fromMemorySegment(SPECIES, aTail, 0, ORDER, mask);
      ByteVector b = ByteVector.fromMemorySegment(SPECIES, bTail, 0, ORDER, mask);
      if (metrics != null) metrics.recordBytesExamined(2L * tail);
      if (!a.eq(b).or(mask.not()).allTrue()) return false;
    }
    return true;
  }

  public static boolean contains(ByteStringView haystack, ByteStringView needle) {
    requireAscii(haystack.encodingFact(), needle.encodingFact());
    return contains(
        haystack.bytes(), 0, haystack.length(), needle.bytes(), 0, needle.length(), null);
  }

  public static boolean contains(
      MemorySegment haystack,
      long haystackOffset,
      int haystackLength,
      MemorySegment needle,
      long needleOffset,
      int needleLength,
      StringKernelMetrics metrics) {
    StringKernels.checkRange(haystack, haystackOffset, haystackLength);
    StringKernels.checkRange(needle, needleOffset, needleLength);
    if (needleLength == 0) return false;
    if (needleLength > haystackLength) return false;
    if (needleLength > SPECIES.length()) {
      return StringKernels.contains(
          haystack, haystackOffset, haystackLength, needle, needleOffset, needleLength, metrics);
    }
    byte first = needle.get(ValueLayout.JAVA_BYTE, needleOffset);
    int lastStart = haystackLength - needleLength;
    int lanes = SPECIES.length();
    int blockStart = 0;
    while (blockStart <= lastStart) {
      int candidates = Math.min(lanes, lastStart - blockStart + 1);
      VectorMask<Byte> inRange = SPECIES.indexInRange(0, candidates);
      MemorySegment block = haystack.asSlice(haystackOffset + blockStart, candidates);
      ByteVector values = ByteVector.fromMemorySegment(SPECIES, block, 0, ORDER, inRange);
      long candidateBits = values.eq(first).and(inRange).toLong();
      if (metrics != null) metrics.recordBytesExamined(candidates);
      while (candidateBits != 0) {
        int lane = Long.numberOfTrailingZeros(candidateBits);
        int candidate = blockStart + lane;
        if (needleLength == 1
            || boundedEquals(
                haystack,
                haystackOffset + candidate + 1,
                needle,
                needleOffset + 1,
                needleLength - 1,
                metrics)) return true;
        candidateBits &= candidateBits - 1;
      }
      blockStart += candidates;
    }
    return false;
  }

  private static boolean boundedEquals(
      MemorySegment left,
      long leftOffset,
      MemorySegment right,
      long rightOffset,
      int length,
      StringKernelMetrics metrics) {
    if (length == 0) return true;
    VectorMask<Byte> inRange = SPECIES.indexInRange(0, length);
    MemorySegment leftSlice = left.asSlice(leftOffset, length);
    MemorySegment rightSlice = right.asSlice(rightOffset, length);
    ByteVector leftBlock = ByteVector.fromMemorySegment(SPECIES, leftSlice, 0, ORDER, inRange);
    ByteVector rightBlock = ByteVector.fromMemorySegment(SPECIES, rightSlice, 0, ORDER, inRange);
    if (metrics != null) metrics.recordBytesExamined(2L * length);
    return leftBlock.eq(rightBlock).and(inRange).equals(inRange);
  }

  private static void requireAscii(StringEncodingFact left, StringEncodingFact right) {
    if (!left.permitsAsciiFastPath() || !right.permitsAsciiFastPath()) {
      throw new IllegalArgumentException("ASCII vector kernels require confirmed ASCII operands");
    }
  }
}
