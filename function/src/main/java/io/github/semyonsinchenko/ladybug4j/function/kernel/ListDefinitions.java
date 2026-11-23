package io.github.semyonsinchenko.ladybug4j.function.kernel;

import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import java.lang.foreign.MemorySegment;

/**
 * The per-value definitions of the list and array functions: one per overload, over the overload's
 * physical inputs. A list or array operand, and an element operand that a list receives, is a
 * borrowed {@link ValueAccess} plus its primitive row; scalar operands are primitives or byte
 * ranges, as in every other definition. A definition producing a list or a value of the element
 * type writes it at the primitive {@code position} through the batch's borrowed {@link ListWriter}
 * or {@link ValueWriter} and returns whether the written value is valid. Definitions hold no state
 * and own nothing; the structural work is in {@link ListKernels}.
 *
 * <p>Shape rule: as for every {@code *Definitions} class, checked by the kernel body extractor. The
 * structural access, writer, and comparator types are the only non-primitive parameters, and their
 * calls are qualified.
 */
public final class ListDefinitions {

  private ListDefinitions() {}

  /** {@code ALL}: native {@code allHandler} over the true count and the list size. */
  public static boolean all(long trues, long size) {
    return trues == size;
  }

  /** {@code ANY}: native {@code anyHandler}. */
  public static boolean any(long trues, long size) {
    return trues > 0;
  }

  /** {@code NONE}: native {@code noneHandler}. */
  public static boolean none(long trues, long size) {
    return trues == 0;
  }

  /** {@code SINGLE}: native {@code singleHandler}. */
  public static boolean single(long trues, long size) {
    return trues == 1;
  }

  public static long size(ValueAccess list, int row) {
    return ListKernels.size(list, row);
  }

  public static boolean create(ArgumentAccess arguments, ListWriter out, int position) {
    return ListKernels.create(arguments, out, position);
  }

  public static boolean extract(
      ValueAccess list, int row, long index, ValueWriter out, int position, ErrorSink errors) {
    return ListKernels.extract(list, row, index, out, position, errors);
  }

  public static FunctionValueException extractFailure(
      ValueAccess list, int row, long index, ValueWriter out, int position) {
    return ListKernels.extractFailure(index);
  }

  public static boolean slice(
      ValueAccess list, int row, long begin, long end, ListWriter out, int position) {
    return ListKernels.slice(list, row, begin, end, out, position);
  }

  public static boolean containsBool(ValueAccess list, int row, boolean value) {
    return ListKernels.positionBool(list, row, value) != 0;
  }

  public static boolean containsInt64(ValueAccess list, int row, long value) {
    return ListKernels.positionInt64(list, row, value) != 0;
  }

  public static boolean containsInt32(ValueAccess list, int row, int value) {
    return ListKernels.positionInt32(list, row, value) != 0;
  }

  public static boolean containsString(
      ValueAccess list, int row, MemorySegment data, long offset, int length) {
    return ListKernels.positionString(list, row, data, offset, length) != 0;
  }

  public static boolean containsInternalId(ValueAccess list, int row, long tableId, long offset) {
    return ListKernels.positionInternalId(list, row, tableId, offset) != 0;
  }

  public static boolean containsInterval(ValueAccess list, int row, long word0, long micros) {
    return ListKernels.positionInterval(list, row, word0, micros) != 0;
  }

  public static boolean containsNested(
      ValueAccess list, int row, ValueAccess value, int valueRow, NestedComparator comparator) {
    return ListKernels.positionNested(list, row, value, valueRow, comparator) != 0;
  }

  public static long positionBool(ValueAccess list, int row, boolean value) {
    return ListKernels.positionBool(list, row, value);
  }

  public static long positionInt64(ValueAccess list, int row, long value) {
    return ListKernels.positionInt64(list, row, value);
  }

  public static long positionInt32(ValueAccess list, int row, int value) {
    return ListKernels.positionInt32(list, row, value);
  }

  public static long positionString(
      ValueAccess list, int row, MemorySegment data, long offset, int length) {
    return ListKernels.positionString(list, row, data, offset, length);
  }

  public static long positionInternalId(ValueAccess list, int row, long tableId, long offset) {
    return ListKernels.positionInternalId(list, row, tableId, offset);
  }

  public static long positionInterval(ValueAccess list, int row, long word0, long micros) {
    return ListKernels.positionInterval(list, row, word0, micros);
  }

  public static long positionNested(
      ValueAccess list, int row, ValueAccess value, int valueRow, NestedComparator comparator) {
    return ListKernels.positionNested(list, row, value, valueRow, comparator);
  }

  /**
   * Native {@code ListPosition} when the element's type differs from the list's child type: no
   * element can match.
   */
  public static long positionOfOtherType(
      ValueAccess list, int row, ValueAccess value, int valueRow) {
    return 0L;
  }

  public static boolean concat(
      ValueAccess left,
      int leftRow,
      ValueAccess right,
      int rightRow,
      ListWriter out,
      int position) {
    return ListKernels.concat(left, leftRow, right, rightRow, out, position);
  }

  public static boolean append(
      ValueAccess list, int row, ValueAccess value, int valueRow, ListWriter out, int position) {
    return ListKernels.append(list, row, value, valueRow, out, position);
  }

  public static boolean prepend(
      ValueAccess list, int row, ValueAccess value, int valueRow, ListWriter out, int position) {
    return ListKernels.prepend(list, row, value, valueRow, out, position);
  }

  public static boolean reverse(ValueAccess list, int row, ListWriter out, int position) {
    return ListKernels.reverse(list, row, out, position);
  }

  public static boolean range(
      long start, long end, ListWriter out, int position, ErrorSink errors) {
    return ListKernels.range(start, end, 1L, out, position, errors);
  }

  public static FunctionValueException rangeFailure(
      long start, long end, ListWriter out, int position) {
    return ListKernels.rangeFailure(start, end, 1L);
  }

  public static boolean rangeWithStep(
      long start, long end, long step, ListWriter out, int position, ErrorSink errors) {
    return ListKernels.range(start, end, step, out, position, errors);
  }

  public static FunctionValueException rangeWithStepFailure(
      long start, long end, long step, ListWriter out, int position) {
    return ListKernels.rangeFailure(start, end, step);
  }

  // Ranges over the other integer widths (change 121): the values are widened to long, and the
  // list writes each element at the width's size; UINT64 values stay unsigned bit patterns.

  public static boolean rangeInt32(
      int start, int end, ListWriter out, int position, ErrorSink errors) {
    return ListKernels.range(start, end, 1L, false, out, position, errors);
  }

  public static FunctionValueException rangeInt32Failure(
      int start, int end, ListWriter out, int position) {
    return ListKernels.rangeFailure(start, end, 1L, false);
  }

  public static boolean rangeWithStepInt32(
      int start, int end, int step, ListWriter out, int position, ErrorSink errors) {
    return ListKernels.range(start, end, step, false, out, position, errors);
  }

  public static FunctionValueException rangeWithStepInt32Failure(
      int start, int end, int step, ListWriter out, int position) {
    return ListKernels.rangeFailure(start, end, step, false);
  }

  public static boolean rangeInt16(
      short start, short end, ListWriter out, int position, ErrorSink errors) {
    return ListKernels.range(start, end, 1L, false, out, position, errors);
  }

  public static FunctionValueException rangeInt16Failure(
      short start, short end, ListWriter out, int position) {
    return ListKernels.rangeFailure(start, end, 1L, false);
  }

  public static boolean rangeWithStepInt16(
      short start, short end, short step, ListWriter out, int position, ErrorSink errors) {
    return ListKernels.range(start, end, step, false, out, position, errors);
  }

  public static FunctionValueException rangeWithStepInt16Failure(
      short start, short end, short step, ListWriter out, int position) {
    return ListKernels.rangeFailure(start, end, step, false);
  }

  public static boolean rangeInt8(
      byte start, byte end, ListWriter out, int position, ErrorSink errors) {
    return ListKernels.range(start, end, 1L, false, out, position, errors);
  }

  public static FunctionValueException rangeInt8Failure(
      byte start, byte end, ListWriter out, int position) {
    return ListKernels.rangeFailure(start, end, 1L, false);
  }

  public static boolean rangeWithStepInt8(
      byte start, byte end, byte step, ListWriter out, int position, ErrorSink errors) {
    return ListKernels.range(start, end, step, false, out, position, errors);
  }

  public static FunctionValueException rangeWithStepInt8Failure(
      byte start, byte end, byte step, ListWriter out, int position) {
    return ListKernels.rangeFailure(start, end, step, false);
  }

  public static boolean rangeUInt64(
      long start, long end, ListWriter out, int position, ErrorSink errors) {
    return ListKernels.range(start, end, 1L, true, out, position, errors);
  }

  public static FunctionValueException rangeUInt64Failure(
      long start, long end, ListWriter out, int position) {
    return ListKernels.rangeFailure(start, end, 1L, true);
  }

  public static boolean rangeWithStepUInt64(
      long start, long end, long step, ListWriter out, int position, ErrorSink errors) {
    return ListKernels.range(start, end, step, true, out, position, errors);
  }

  public static FunctionValueException rangeWithStepUInt64Failure(
      long start, long end, long step, ListWriter out, int position) {
    return ListKernels.rangeFailure(start, end, step, true);
  }

  public static boolean rangeUInt32(
      int start, int end, ListWriter out, int position, ErrorSink errors) {
    return ListKernels.range(
        Integer.toUnsignedLong(start),
        Integer.toUnsignedLong(end),
        1L,
        false,
        out,
        position,
        errors);
  }

  public static FunctionValueException rangeUInt32Failure(
      int start, int end, ListWriter out, int position) {
    return ListKernels.rangeFailure(
        Integer.toUnsignedLong(start), Integer.toUnsignedLong(end), 1L, false);
  }

  public static boolean rangeWithStepUInt32(
      int start, int end, int step, ListWriter out, int position, ErrorSink errors) {
    return ListKernels.range(
        Integer.toUnsignedLong(start),
        Integer.toUnsignedLong(end),
        Integer.toUnsignedLong(step),
        false,
        out,
        position,
        errors);
  }

  public static FunctionValueException rangeWithStepUInt32Failure(
      int start, int end, int step, ListWriter out, int position) {
    return ListKernels.rangeFailure(
        Integer.toUnsignedLong(start),
        Integer.toUnsignedLong(end),
        Integer.toUnsignedLong(step),
        false);
  }

  public static boolean rangeUInt16(
      short start, short end, ListWriter out, int position, ErrorSink errors) {
    return ListKernels.range(
        Short.toUnsignedLong(start), Short.toUnsignedLong(end), 1L, false, out, position, errors);
  }

  public static FunctionValueException rangeUInt16Failure(
      short start, short end, ListWriter out, int position) {
    return ListKernels.rangeFailure(
        Short.toUnsignedLong(start), Short.toUnsignedLong(end), 1L, false);
  }

  public static boolean rangeWithStepUInt16(
      short start, short end, short step, ListWriter out, int position, ErrorSink errors) {
    return ListKernels.range(
        Short.toUnsignedLong(start),
        Short.toUnsignedLong(end),
        Short.toUnsignedLong(step),
        false,
        out,
        position,
        errors);
  }

  public static FunctionValueException rangeWithStepUInt16Failure(
      short start, short end, short step, ListWriter out, int position) {
    return ListKernels.rangeFailure(
        Short.toUnsignedLong(start), Short.toUnsignedLong(end), Short.toUnsignedLong(step), false);
  }

  public static boolean rangeUInt8(
      byte start, byte end, ListWriter out, int position, ErrorSink errors) {
    return ListKernels.range(
        Byte.toUnsignedLong(start), Byte.toUnsignedLong(end), 1L, false, out, position, errors);
  }

  public static FunctionValueException rangeUInt8Failure(
      byte start, byte end, ListWriter out, int position) {
    return ListKernels.rangeFailure(
        Byte.toUnsignedLong(start), Byte.toUnsignedLong(end), 1L, false);
  }

  public static boolean rangeWithStepUInt8(
      byte start, byte end, byte step, ListWriter out, int position, ErrorSink errors) {
    return ListKernels.range(
        Byte.toUnsignedLong(start),
        Byte.toUnsignedLong(end),
        Byte.toUnsignedLong(step),
        false,
        out,
        position,
        errors);
  }

  public static FunctionValueException rangeWithStepUInt8Failure(
      byte start, byte end, byte step, ListWriter out, int position) {
    return ListKernels.rangeFailure(
        Byte.toUnsignedLong(start), Byte.toUnsignedLong(end), Byte.toUnsignedLong(step), false);
  }

  public static boolean equals(
      ValueAccess left, int leftRow, ValueAccess right, int rightRow, NestedComparator comparator) {
    return ListKernels.equal(left, leftRow, right, rightRow, comparator);
  }

  public static boolean notEquals(
      ValueAccess left, int leftRow, ValueAccess right, int rightRow, NestedComparator comparator) {
    return !ListKernels.equal(left, leftRow, right, rightRow, comparator);
  }

  public static boolean lessThan(
      ValueAccess left, int leftRow, ValueAccess right, int rightRow, NestedComparator comparator) {
    return ListKernels.compare(left, leftRow, right, rightRow, comparator) < 0;
  }

  public static boolean lessThanEquals(
      ValueAccess left, int leftRow, ValueAccess right, int rightRow, NestedComparator comparator) {
    return ListKernels.compare(left, leftRow, right, rightRow, comparator) <= 0;
  }

  public static boolean greaterThan(
      ValueAccess left, int leftRow, ValueAccess right, int rightRow, NestedComparator comparator) {
    return ListKernels.compare(left, leftRow, right, rightRow, comparator) > 0;
  }

  public static boolean greaterThanEquals(
      ValueAccess left, int leftRow, ValueAccess right, int rightRow, NestedComparator comparator) {
    return ListKernels.compare(left, leftRow, right, rightRow, comparator) >= 0;
  }
}
