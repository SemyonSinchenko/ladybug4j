package io.github.semyonsinchenko.ladybug4j.function.kernel;

import io.github.semyonsinchenko.ladybug4j.function.scalar.ScalarFunctions;
import java.lang.foreign.MemorySegment;

/**
 * The per-value comparison definitions over every physical input type: {@code BOOL}, every integer
 * width ({@code INT32} also serves dates, and {@code INT64} also {@code SERIAL}), {@code FLOAT},
 * {@code DOUBLE}, {@code STRING}, and {@code INTERNAL_ID}. Unsigned widths are held in the
 * same-width Java primitive and compare unsigned. Floating comparisons are IEEE: an ordered
 * comparison or {@code =} with a NaN operand is false and {@code <>} is true. Native writes {@code
 * <} and {@code <=} in a negated form ({@code comparison_functions.h}) that makes them true for
 * NaN; Ladybug4j does not copy that (change 135.17, D1).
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

  /**
   * Grouping equality (change 135.17, D2): IEEE {@code ==}, except that every NaN equals every
   * other NaN, so {@code -0.0} equals {@code 0.0} and all NaNs are one group key.
   */
  public static boolean groupingEqualsFloat(float left, float right) {
    return left == right || (left != left && right != right);
  }

  /** As {@link #groupingEqualsFloat}. */
  public static boolean groupingEqualsDouble(double left, double right) {
    return left == right || (left != left && right != right);
  }

  public static boolean notEqualsFloat(float left, float right) {
    return left != right;
  }

  /** IEEE {@code <}: a NaN operand makes it false. */
  public static boolean lessThanFloat(float left, float right) {
    return left < right;
  }

  /** IEEE {@code <=}: a NaN operand makes it false. */
  public static boolean lessThanEqualsFloat(float left, float right) {
    return left <= right;
  }

  public static boolean greaterThanFloat(float left, float right) {
    return left > right;
  }

  public static boolean greaterThanEqualsFloat(float left, float right) {
    return left >= right;
  }

  public static boolean notEqualsDouble(double left, double right) {
    return left != right;
  }

  /**
   * The total order of {@link Float#compare} (numeric, -0.0 before 0.0, every NaN after +inf and
   * equal to every other NaN), which {@code MIN} and {@code MAX} use (change 135.15, N2); native's
   * IEEE {@code <} makes a NaN's effect depend on the processing order.
   */
  public static boolean totalLessThanFloat(float left, float right) {
    return Float.compare(left, right) < 0;
  }

  /** {@link #totalLessThanFloat} with the operands swapped. */
  public static boolean totalGreaterThanFloat(float left, float right) {
    return Float.compare(left, right) > 0;
  }

  /** The total order of {@link Double#compare}, as {@link #totalLessThanFloat}. */
  public static boolean totalLessThanDouble(double left, double right) {
    return Double.compare(left, right) < 0;
  }

  /** {@link #totalLessThanDouble} with the operands swapped. */
  public static boolean totalGreaterThanDouble(double left, double right) {
    return Double.compare(left, right) > 0;
  }

  /** IEEE {@code <}: a NaN operand makes it false. */
  public static boolean lessThanDouble(double left, double right) {
    return left < right;
  }

  /** IEEE {@code <=}: a NaN operand makes it false. */
  public static boolean lessThanEqualsDouble(double left, double right) {
    return left <= right;
  }

  public static boolean greaterThanDouble(double left, double right) {
    return left > right;
  }

  public static boolean greaterThanEqualsDouble(double left, double right) {
    return left >= right;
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

  public static boolean equalsInt16(short left, short right) {
    return left == right;
  }

  public static boolean notEqualsInt16(short left, short right) {
    return left != right;
  }

  public static boolean lessThanInt16(short left, short right) {
    return left < right;
  }

  public static boolean lessThanEqualsInt16(short left, short right) {
    return left <= right;
  }

  public static boolean greaterThanInt16(short left, short right) {
    return left > right;
  }

  public static boolean greaterThanEqualsInt16(short left, short right) {
    return left >= right;
  }

  public static boolean equalsInt8(byte left, byte right) {
    return left == right;
  }

  public static boolean notEqualsInt8(byte left, byte right) {
    return left != right;
  }

  public static boolean lessThanInt8(byte left, byte right) {
    return left < right;
  }

  public static boolean lessThanEqualsInt8(byte left, byte right) {
    return left <= right;
  }

  public static boolean greaterThanInt8(byte left, byte right) {
    return left > right;
  }

  public static boolean greaterThanEqualsInt8(byte left, byte right) {
    return left >= right;
  }

  public static boolean equalsUInt64(long left, long right) {
    return left == right;
  }

  public static boolean notEqualsUInt64(long left, long right) {
    return left != right;
  }

  public static boolean lessThanUInt64(long left, long right) {
    return Long.compareUnsigned(left, right) < 0;
  }

  public static boolean lessThanEqualsUInt64(long left, long right) {
    return Long.compareUnsigned(left, right) <= 0;
  }

  public static boolean greaterThanUInt64(long left, long right) {
    return Long.compareUnsigned(left, right) > 0;
  }

  public static boolean greaterThanEqualsUInt64(long left, long right) {
    return Long.compareUnsigned(left, right) >= 0;
  }

  public static boolean equalsUInt32(int left, int right) {
    return left == right;
  }

  public static boolean notEqualsUInt32(int left, int right) {
    return left != right;
  }

  public static boolean lessThanUInt32(int left, int right) {
    return Integer.compareUnsigned(left, right) < 0;
  }

  public static boolean lessThanEqualsUInt32(int left, int right) {
    return Integer.compareUnsigned(left, right) <= 0;
  }

  public static boolean greaterThanUInt32(int left, int right) {
    return Integer.compareUnsigned(left, right) > 0;
  }

  public static boolean greaterThanEqualsUInt32(int left, int right) {
    return Integer.compareUnsigned(left, right) >= 0;
  }

  public static boolean equalsUInt16(short left, short right) {
    return left == right;
  }

  public static boolean notEqualsUInt16(short left, short right) {
    return left != right;
  }

  public static boolean lessThanUInt16(short left, short right) {
    return Short.toUnsignedInt(left) < Short.toUnsignedInt(right);
  }

  public static boolean lessThanEqualsUInt16(short left, short right) {
    return Short.toUnsignedInt(left) <= Short.toUnsignedInt(right);
  }

  public static boolean greaterThanUInt16(short left, short right) {
    return Short.toUnsignedInt(left) > Short.toUnsignedInt(right);
  }

  public static boolean greaterThanEqualsUInt16(short left, short right) {
    return Short.toUnsignedInt(left) >= Short.toUnsignedInt(right);
  }

  public static boolean equalsUInt8(byte left, byte right) {
    return left == right;
  }

  public static boolean notEqualsUInt8(byte left, byte right) {
    return left != right;
  }

  public static boolean lessThanUInt8(byte left, byte right) {
    return Byte.toUnsignedInt(left) < Byte.toUnsignedInt(right);
  }

  public static boolean lessThanEqualsUInt8(byte left, byte right) {
    return Byte.toUnsignedInt(left) <= Byte.toUnsignedInt(right);
  }

  public static boolean greaterThanUInt8(byte left, byte right) {
    return Byte.toUnsignedInt(left) > Byte.toUnsignedInt(right);
  }

  public static boolean greaterThanEqualsUInt8(byte left, byte right) {
    return Byte.toUnsignedInt(left) >= Byte.toUnsignedInt(right);
  }
}
