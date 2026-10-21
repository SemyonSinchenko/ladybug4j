package io.github.semyonsinchenko.ladybug4j.function.string;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;

/** Allocation-free scalar byte semantics matching Ladybug v0.21.1 string operations. */
public final class StringKernels {
  public static final long NULL_HASH = -1L;
  private static final long COMBINE_MULTIPLIER = 0xbf58476d1ce4e5b9L;
  private static final ValueLayout.OfLong LE_LONG =
      ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

  private StringKernels() {}

  public static int byteLength(ByteStringView value) {
    return value.length();
  }

  public static int byteLength(boolean isNull, ByteStringView value) {
    return isNull ? 0 : value.length();
  }

  public static boolean equals(ByteStringView left, ByteStringView right) {
    return equals(left.bytes(), 0, left.length(), right.bytes(), 0, right.length(), null);
  }

  public static boolean notEquals(ByteStringView left, ByteStringView right) {
    return !equals(left, right);
  }

  public static Boolean equals(
      boolean leftNull, ByteStringView left, boolean rightNull, ByteStringView right) {
    return leftNull || rightNull ? null : equals(left, right);
  }

  public static Boolean notEquals(
      boolean leftNull, ByteStringView left, boolean rightNull, ByteStringView right) {
    Boolean equal = equals(leftNull, left, rightNull, right);
    return equal == null ? null : !equal;
  }

  public static boolean equals(
      MemorySegment left,
      long leftOffset,
      int leftLength,
      MemorySegment right,
      long rightOffset,
      int rightLength,
      StringKernelMetrics metrics) {
    checkRange(left, leftOffset, leftLength);
    checkRange(right, rightOffset, rightLength);
    if (leftLength != rightLength) return false;
    int prefix = Math.min(4, leftLength);
    for (int i = 0; i < prefix; i++) {
      recordBytePair(metrics);
      if (left.get(ValueLayout.JAVA_BYTE, leftOffset + i)
          != right.get(ValueLayout.JAVA_BYTE, rightOffset + i)) return false;
    }
    for (int i = prefix; i < leftLength; i++) {
      recordBytePair(metrics);
      if (left.get(ValueLayout.JAVA_BYTE, leftOffset + i)
          != right.get(ValueLayout.JAVA_BYTE, rightOffset + i)) return false;
    }
    return true;
  }

  public static Boolean contains(
      boolean haystackNull, ByteStringView haystack, boolean needleNull, ByteStringView needle) {
    return haystackNull || needleNull ? null : contains(haystack, needle);
  }

  public static boolean contains(ByteStringView haystack, ByteStringView needle) {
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
    checkRange(haystack, haystackOffset, haystackLength);
    checkRange(needle, needleOffset, needleLength);
    if (needleLength == 0) return false;
    if (needleLength > haystackLength) return false;
    byte first = needle.get(ValueLayout.JAVA_BYTE, needleOffset);
    for (int candidate = 0; candidate <= haystackLength - needleLength; candidate++) {
      recordByte(metrics);
      if (haystack.get(ValueLayout.JAVA_BYTE, haystackOffset + candidate) != first) continue;
      int i = 1;
      while (i < needleLength) {
        recordBytePair(metrics);
        if (haystack.get(ValueLayout.JAVA_BYTE, haystackOffset + candidate + i)
            != needle.get(ValueLayout.JAVA_BYTE, needleOffset + i)) break;
        i++;
      }
      if (i == needleLength) return true;
    }
    return false;
  }

  public static long hash(ByteStringView value) {
    return hash(value.bytes(), 0, value.length(), null);
  }

  public static long hash(boolean isNull, ByteStringView value) {
    return isNull ? NULL_HASH : hash(value);
  }

  public static long hash(
      MemorySegment bytes, long offset, int length, StringKernelMetrics metrics) {
    checkRange(bytes, offset, length);
    long result = 0;
    int position = 0;
    while (position + 8 <= length) {
      long block = bytes.get(LE_LONG, offset + position);
      result = combineHashScalar(result, murmurHash64(block));
      position += 8;
      if (metrics != null) metrics.recordBytesExamined(8);
    }
    long tail = 0;
    int shift = 0;
    while (position < length) {
      tail |= (long) (bytes.get(ValueLayout.JAVA_BYTE, offset + position) & 0xff) << shift;
      position++;
      shift += 8;
      recordByte(metrics);
    }
    return combineHashScalar(result, murmurHash64(tail));
  }

  public static long combineHashScalar(long left, long right) {
    return left * COMBINE_MULTIPLIER ^ right;
  }

  public static long murmurHash64(long value) {
    value ^= value >>> 32;
    value *= 0xd6e8feb86659fd93L;
    value ^= value >>> 32;
    value *= 0xd6e8feb86659fd93L;
    value ^= value >>> 32;
    return value;
  }

  static void checkRange(MemorySegment segment, long offset, int length) {
    if (segment == null) throw new IllegalArgumentException("segment");
    if (offset < 0 || length < 0 || offset > segment.byteSize() - length) {
      throw new IndexOutOfBoundsException(
          "byte range [" + offset + ", " + (offset + length) + ") outside " + segment.byteSize());
    }
  }

  private static void recordByte(StringKernelMetrics metrics) {
    if (metrics != null) metrics.recordBytesExamined(1);
  }

  private static void recordBytePair(StringKernelMetrics metrics) {
    if (metrics != null) metrics.recordBytesExamined(2);
  }
}
