package io.github.semyonsinchenko.ladybug4j.function.string;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import jdk.incubator.vector.ByteVector;
import jdk.incubator.vector.VectorOperators;
import jdk.incubator.vector.VectorSpecies;

/**
 * Isolated Vector API implementations for confirmed-ASCII bytes. Loads use the caller's segment
 * plus offsets, so the row loops create no per-row or per-block slice objects.
 *
 * <p>Only unmasked full-vector loads that lie inside the operand are used; tails and short
 * candidate checks compare bytes in scalar words. Masked byte loads have no AVX2 instruction, and
 * C2's fallback for them, like a byte {@code indexInRange} mask, allocates per call wherever escape
 * analysis cannot remove it, such as inside a generated stage.
 */
public final class AsciiVectorKernels {
  public static final VectorSpecies<Byte> SPECIES = ByteVector.SPECIES_PREFERRED;
  private static final ByteOrder ORDER = ByteOrder.nativeOrder();
  private static final ValueLayout.OfLong LONG_UNALIGNED = ValueLayout.JAVA_LONG_UNALIGNED;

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
    boolean equal = scalarEquals(left, leftOffset + i, right, rightOffset + i, leftLength - i);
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
    // Every haystack contains the empty needle (StringKernels.contains, change 135.17 D4).
    if (needleLength == 0) return true;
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
      long candidateBits;
      if (blockStart + lanes <= haystackLength) {
        ByteVector values =
            ByteVector.fromMemorySegment(SPECIES, haystack, haystackOffset + blockStart, ORDER);
        candidateBits = values.eq(first).toLong();
        if (candidates < Long.SIZE) {
          candidateBits &= (1L << candidates) - 1;
        }
      } else {
        candidateBits = 0;
        for (int lane = 0; lane < candidates; lane++) {
          if (haystack.get(ValueLayout.JAVA_BYTE, haystackOffset + blockStart + lane) == first) {
            candidateBits |= 1L << lane;
          }
        }
      }
      examined += candidates;
      while (candidateBits != 0) {
        int lane = Long.numberOfTrailingZeros(candidateBits);
        int candidate = blockStart + lane;
        if (needleLength == 1) {
          found = true;
          break search;
        }
        examined += 2L * (needleLength - 1);
        if (scalarEquals(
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

  /** Whether {@code length} bytes are equal, eight bytes at a time and then byte by byte. */
  private static boolean scalarEquals(
      MemorySegment left, long leftOffset, MemorySegment right, long rightOffset, int length) {
    int i = 0;
    for (; i + Long.BYTES <= length; i += Long.BYTES) {
      if (left.get(LONG_UNALIGNED, leftOffset + i) != right.get(LONG_UNALIGNED, rightOffset + i)) {
        return false;
      }
    }
    for (; i < length; i++) {
      if (left.get(ValueLayout.JAVA_BYTE, leftOffset + i)
          != right.get(ValueLayout.JAVA_BYTE, rightOffset + i)) {
        return false;
      }
    }
    return true;
  }

  private static void requireAscii(StringEncodingFact left, StringEncodingFact right) {
    if (!left.permitsAsciiFastPath() || !right.permitsAsciiFastPath()) {
      throw new IllegalArgumentException("ASCII vector kernels require confirmed ASCII operands");
    }
  }
}
