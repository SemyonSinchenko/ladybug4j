package io.github.semyonsinchenko.ladybug4j.function.kernel;

import io.github.semyonsinchenko.ladybug4j.function.scalar.ScalarFunctions;
import java.lang.foreign.MemorySegment;

/**
 * The per-value comparison definitions over every physical input type: {@code BOOL}, {@code INT64},
 * {@code INT32} (dates), {@code STRING}, and {@code INTERNAL_ID}.
 *
 * <p>Shape rule (checked by the kernel body extractor): every {@code public static} method of a
 * {@code *Definitions} class is a definition unless its name ends in {@code Failure}. A definition
 * has primitive, {@link MemorySegment}, and {@link ErrorSink} parameters and a primitive return
 * type, and its body is zero or more allowed statements followed by exactly one final {@code
 * return}. It creates no objects, throws nothing, and calls only qualified static methods. The
 * emitter inlines the body verbatim, so it must stay valid both as a method and as a block.
 */
public final class ComparisonDefinitions {

  private ComparisonDefinitions() {}

  public static boolean equalsBool(boolean left, boolean right) {
    return left == right;
  }

  public static boolean notEqualsBool(boolean left, boolean right) {
    return left != right;
  }

  public static boolean lessThanBool(boolean left, boolean right) {
    return Boolean.compare(left, right) < 0;
  }

  public static boolean lessThanEqualsBool(boolean left, boolean right) {
    return Boolean.compare(left, right) <= 0;
  }

  public static boolean greaterThanBool(boolean left, boolean right) {
    return Boolean.compare(left, right) > 0;
  }

  public static boolean greaterThanEqualsBool(boolean left, boolean right) {
    return Boolean.compare(left, right) >= 0;
  }

  public static boolean equalsInt64(long left, long right) {
    return left == right;
  }

  public static boolean notEqualsInt64(long left, long right) {
    return left != right;
  }

  public static boolean lessThanInt64(long left, long right) {
    return Long.compare(left, right) < 0;
  }

  public static boolean lessThanEqualsInt64(long left, long right) {
    return Long.compare(left, right) <= 0;
  }

  public static boolean greaterThanInt64(long left, long right) {
    return Long.compare(left, right) > 0;
  }

  public static boolean greaterThanEqualsInt64(long left, long right) {
    return Long.compare(left, right) >= 0;
  }

  public static boolean equalsInt32(int left, int right) {
    return left == right;
  }

  public static boolean notEqualsInt32(int left, int right) {
    return left != right;
  }

  public static boolean lessThanInt32(int left, int right) {
    return Integer.compare(left, right) < 0;
  }

  public static boolean lessThanEqualsInt32(int left, int right) {
    return Integer.compare(left, right) <= 0;
  }

  public static boolean greaterThanInt32(int left, int right) {
    return Integer.compare(left, right) > 0;
  }

  public static boolean greaterThanEqualsInt32(int left, int right) {
    return Integer.compare(left, right) >= 0;
  }

  /** IEEE {@code ==}, so {@code -0.0} equals {@code 0.0} and NaN equals nothing. */
  public static boolean equalsFloat(float left, float right) {
    return left == right;
  }

  /** IEEE {@code ==}, so {@code -0.0} equals {@code 0.0} and NaN equals nothing. */
  public static boolean equalsDouble(double left, double right) {
    return left == right;
  }

  public static boolean equalsString(
      MemorySegment leftData,
      long leftOffset,
      int leftLength,
      MemorySegment rightData,
      long rightOffset,
      int rightLength) {
    return ScalarFunctions.compareBytes(
            leftData, leftOffset, leftLength, rightData, rightOffset, rightLength)
        == 0;
  }

  public static boolean notEqualsString(
      MemorySegment leftData,
      long leftOffset,
      int leftLength,
      MemorySegment rightData,
      long rightOffset,
      int rightLength) {
    return ScalarFunctions.compareBytes(
            leftData, leftOffset, leftLength, rightData, rightOffset, rightLength)
        != 0;
  }

  public static boolean lessThanString(
      MemorySegment leftData,
      long leftOffset,
      int leftLength,
      MemorySegment rightData,
      long rightOffset,
      int rightLength) {
    return ScalarFunctions.compareBytes(
            leftData, leftOffset, leftLength, rightData, rightOffset, rightLength)
        < 0;
  }

  public static boolean lessThanEqualsString(
      MemorySegment leftData,
      long leftOffset,
      int leftLength,
      MemorySegment rightData,
      long rightOffset,
      int rightLength) {
    return ScalarFunctions.compareBytes(
            leftData, leftOffset, leftLength, rightData, rightOffset, rightLength)
        <= 0;
  }

  public static boolean greaterThanString(
      MemorySegment leftData,
      long leftOffset,
      int leftLength,
      MemorySegment rightData,
      long rightOffset,
      int rightLength) {
    return ScalarFunctions.compareBytes(
            leftData, leftOffset, leftLength, rightData, rightOffset, rightLength)
        > 0;
  }

  public static boolean greaterThanEqualsString(
      MemorySegment leftData,
      long leftOffset,
      int leftLength,
      MemorySegment rightData,
      long rightOffset,
      int rightLength) {
    return ScalarFunctions.compareBytes(
            leftData, leftOffset, leftLength, rightData, rightOffset, rightLength)
        >= 0;
  }

  public static boolean equalsInternalId(
      long leftTableId, long leftOffset, long rightTableId, long rightOffset) {
    return ScalarFunctions.compareInternalIds(leftTableId, leftOffset, rightTableId, rightOffset)
        == 0;
  }

  public static boolean notEqualsInternalId(
      long leftTableId, long leftOffset, long rightTableId, long rightOffset) {
    return ScalarFunctions.compareInternalIds(leftTableId, leftOffset, rightTableId, rightOffset)
        != 0;
  }

  public static boolean lessThanInternalId(
      long leftTableId, long leftOffset, long rightTableId, long rightOffset) {
    return ScalarFunctions.compareInternalIds(leftTableId, leftOffset, rightTableId, rightOffset)
        < 0;
  }

  public static boolean lessThanEqualsInternalId(
      long leftTableId, long leftOffset, long rightTableId, long rightOffset) {
    return ScalarFunctions.compareInternalIds(leftTableId, leftOffset, rightTableId, rightOffset)
        <= 0;
  }

  public static boolean greaterThanInternalId(
      long leftTableId, long leftOffset, long rightTableId, long rightOffset) {
    return ScalarFunctions.compareInternalIds(leftTableId, leftOffset, rightTableId, rightOffset)
        > 0;
  }

  public static boolean greaterThanEqualsInternalId(
      long leftTableId, long leftOffset, long rightTableId, long rightOffset) {
    return ScalarFunctions.compareInternalIds(leftTableId, leftOffset, rightTableId, rightOffset)
        >= 0;
  }
}
