package io.github.semyonsinchenko.ladybug4j.function.string;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/** Allocation-free scalar byte semantics matching Ladybug v0.22.1 string operations. */
public final class StringKernels {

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
    // Bytes examined are counted locally and recorded once per call.
    long examined = 0;
    boolean equal = true;
    for (int i = 0; i < leftLength; i++) {
      examined += 2;
      if (left.get(ValueLayout.JAVA_BYTE, leftOffset + i)
          != right.get(ValueLayout.JAVA_BYTE, rightOffset + i)) {
        equal = false;
        break;
      }
    }
    recordBytesExamined(metrics, examined);
    return equal;
  }

  public static Boolean contains(
      boolean haystackNull, ByteStringView haystack, boolean needleNull, ByteStringView needle) {
    return haystackNull || needleNull ? null : contains(haystack, needle);
  }

  public static boolean contains(ByteStringView haystack, ByteStringView needle) {
    return contains(
        haystack.bytes(), 0, haystack.length(), needle.bytes(), 0, needle.length(), null);
  }

  /**
   * Whether {@code needle} occurs in {@code haystack}. Every haystack contains the empty needle, a
   * recorded divergence from native {@code v0.22.1}, whose {@code Find::operation} overwrites its
   * empty-needle result with false (fixed upstream in {@code b786c7ea4}). The length test runs once
   * per value, before the candidate loop.
   */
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
    if (needleLength == 0) return true;
    if (needleLength > haystackLength) return false;
    byte first = needle.get(ValueLayout.JAVA_BYTE, needleOffset);
    int candidates = haystackLength - needleLength + 1;
    long examined = 0;
    boolean found = false;
    int candidate = 0;
    // Eight candidate starts per step: bytes equal to the needle's first byte become zero bytes of
    // word ^ broadcast, and the zero-byte test flags every one of them (and possibly a byte just
    // above one, which the full compare rejects). The word lies inside the haystack, since the
    // last candidate start plus the needle's remaining bytes ends inside it.
    long broadcast = 0x0101010101010101L * (first & 0xFF);
    for (; !found && candidate + Long.BYTES <= candidates; candidate += Long.BYTES) {
      examined += Long.BYTES;
      long x = haystack.get(NativeLayouts.LE_LONG, haystackOffset + candidate) ^ broadcast;
      long flagged = (x - 0x0101010101010101L) & ~x & 0x8080808080808080L;
      while (flagged != 0) {
        int at = candidate + (Long.numberOfTrailingZeros(flagged) >>> 3);
        flagged &= flagged - 1;
        examined += needleLength;
        if (matchesAt(haystack, haystackOffset + at, needle, needleOffset, needleLength)) {
          found = true;
          break;
        }
      }
    }
    for (; !found && candidate < candidates; candidate++) {
      examined++;
      if (haystack.get(ValueLayout.JAVA_BYTE, haystackOffset + candidate) == first
          && matchesAt(haystack, haystackOffset + candidate, needle, needleOffset, needleLength)) {
        examined += needleLength;
        found = true;
      }
    }
    recordBytesExamined(metrics, examined);
    return found;
  }

  /** Whether the {@code length} bytes at {@code at} of {@code haystack} equal the needle's. */
  private static boolean matchesAt(
      MemorySegment haystack, long at, MemorySegment needle, long needleOffset, int length) {
    for (int i = 0; i < length; i++) {
      if (haystack.get(ValueLayout.JAVA_BYTE, at + i)
          != needle.get(ValueLayout.JAVA_BYTE, needleOffset + i)) {
        return false;
      }
    }
    return true;
  }

  public static long hash(ByteStringView value) {
    return hash(value.bytes(), 0, value.length(), null);
  }

  public static long hash(boolean isNull, ByteStringView value) {
    return isNull ? NativeFormat.HASH_NULL : hash(value);
  }

  public static long hash(
      MemorySegment bytes, long offset, int length, StringKernelMetrics metrics) {
    checkRange(bytes, offset, length);
    long result = 0;
    int position = 0;
    while (position + 8 <= length) {
      long block = bytes.get(NativeLayouts.LE_LONG, offset + position);
      result = combineHashScalar(result, murmurHash64(block));
      position += 8;
    }
    long tail = 0;
    int shift = 0;
    while (position < length) {
      tail |= (long) (bytes.get(ValueLayout.JAVA_BYTE, offset + position) & 0xff) << shift;
      position++;
      shift += 8;
    }
    recordBytesExamined(metrics, length);
    return combineHashScalar(result, murmurHash64(tail));
  }

  public static long combineHashScalar(long left, long right) {
    return left * NativeFormat.HASH_COMBINE_MULTIPLIER ^ right;
  }

  public static long murmurHash64(long value) {
    value ^= value >>> 32;
    value *= NativeFormat.MURMUR64_MULTIPLIER;
    value ^= value >>> 32;
    value *= NativeFormat.MURMUR64_MULTIPLIER;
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

  static void recordBytesExamined(StringKernelMetrics metrics, long bytes) {
    if (metrics != null && bytes != 0) metrics.recordBytesExamined(bytes);
  }
}
