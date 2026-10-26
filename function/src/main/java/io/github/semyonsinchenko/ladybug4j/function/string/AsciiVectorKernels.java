package io.github.semyonsinchenko.ladybug4j.function.string;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import jdk.incubator.vector.ByteVector;
import jdk.incubator.vector.VectorMask;
import jdk.incubator.vector.VectorOperators;
import jdk.incubator.vector.VectorSpecies;

/**
 * Isolated Vector API implementations for confirmed-ASCII bytes. Masked loads use the caller's
 * segment plus offsets, so the row loops create no per-row or per-block slice objects.
 */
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
    // Bytes examined are counted locally and recorded once per call.
    int lanes = SPECIES.length();
    int i = 0;
    for (; i + lanes <= leftLength; i += lanes) {
      ByteVector a = ByteVector.fromMemorySegment(SPECIES, left, leftOffset + i, ORDER);
      ByteVector b = ByteVector.fromMemorySegment(SPECIES, right, rightOffset + i, ORDER);
      if (!a.eq(b).allTrue()) {
        StringKernels.recordBytesExamined(metrics, 2L * (i + lanes));
        return false;
      }
    }
    int tail = leftLength - i;
    boolean equal = true;
    if (tail > 0) {
      VectorMask<Byte> mask = SPECIES.indexInRange(0, tail);
      ByteVector a = ByteVector.fromMemorySegment(SPECIES, left, leftOffset + i, ORDER, mask);
      ByteVector b = ByteVector.fromMemorySegment(SPECIES, right, rightOffset + i, ORDER, mask);
      equal = a.eq(b).or(mask.not()).allTrue();
    }
    StringKernels.recordBytesExamined(metrics, 2L * leftLength);
    return equal;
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
    long examined = 0;
    boolean found = false;
    int blockStart = 0;
    search:
    while (blockStart <= lastStart) {
      int candidates = Math.min(lanes, lastStart - blockStart + 1);
      VectorMask<Byte> inRange = SPECIES.indexInRange(0, candidates);
      ByteVector values =
          ByteVector.fromMemorySegment(
              SPECIES, haystack, haystackOffset + blockStart, ORDER, inRange);
      long candidateBits = values.eq(first).and(inRange).toLong();
      examined += candidates;
      while (candidateBits != 0) {
        int lane = Long.numberOfTrailingZeros(candidateBits);
        int candidate = blockStart + lane;
        if (needleLength == 1) {
          found = true;
          break search;
        }
        examined += 2L * (needleLength - 1);
        if (boundedEquals(
            haystack, haystackOffset + candidate + 1, needle, needleOffset + 1, needleLength - 1)) {
          found = true;
          break search;
        }
        candidateBits &= candidateBits - 1;
      }
      blockStart += candidates;
    }
    StringKernels.recordBytesExamined(metrics, examined);
    return found;
  }

  private static boolean boundedEquals(
      MemorySegment left, long leftOffset, MemorySegment right, long rightOffset, int length) {
    VectorMask<Byte> inRange = SPECIES.indexInRange(0, length);
    ByteVector leftBlock = ByteVector.fromMemorySegment(SPECIES, left, leftOffset, ORDER, inRange);
    ByteVector rightBlock =
        ByteVector.fromMemorySegment(SPECIES, right, rightOffset, ORDER, inRange);
    return leftBlock.eq(rightBlock).and(inRange).equals(inRange);
  }

  private static void requireAscii(StringEncodingFact left, StringEncodingFact right) {
    if (!left.permitsAsciiFastPath() || !right.permitsAsciiFastPath()) {
      throw new IllegalArgumentException("ASCII vector kernels require confirmed ASCII operands");
    }
  }
}
