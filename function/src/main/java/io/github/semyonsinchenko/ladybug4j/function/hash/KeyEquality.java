package io.github.semyonsinchenko.ladybug4j.function.hash;

import io.github.semyonsinchenko.ladybug4j.function.string.StringKernels;
import java.lang.foreign.MemorySegment;

/**
 * The one scalar definition of native key equality on valid values: {@code Equals} of Ladybug
 * {@code v0.22.1}, C++ {@code ==} per physical type. Integers and Booleans compare by value (an
 * unsigned value compares by its bits), floating point by IEEE {@code ==}, so {@code -0.0} equals
 * {@code 0.0} and NaN equals nothing, strings by their bytes, and internal IDs by table ID and
 * offset. Null handling is the caller's choice. {@link VectorKeyEquality} and the hash table
 * compare through these methods.
 *
 * <p>Lifetime: stateless utility.
 */
public final class KeyEquality {

  private KeyEquality() {}

  public static boolean ofBool(boolean left, boolean right) {
    return left == right;
  }

  /** Integers of any width and signedness, widened alike on both sides. */
  public static boolean ofInteger(long left, long right) {
    return left == right;
  }

  public static boolean ofDouble(double left, double right) {
    return left == right;
  }

  public static boolean ofFloat(float left, float right) {
    return left == right;
  }

  public static boolean ofInternalId(
      long leftTableId, long leftOffset, long rightTableId, long rightOffset) {
    return leftTableId == rightTableId && leftOffset == rightOffset;
  }

  /** Byte equality; the segment range checks reject corrupt offsets. */
  public static boolean ofString(
      MemorySegment left,
      long leftOffset,
      int leftLength,
      MemorySegment right,
      long rightOffset,
      int rightLength) {
    return StringKernels.equals(
        left, leftOffset, leftLength, right, rightOffset, rightLength, null);
  }
}
