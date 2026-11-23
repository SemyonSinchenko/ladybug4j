package io.github.semyonsinchenko.ladybug4j.function.kernel;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import java.lang.foreign.MemorySegment;

/**
 * The structural helpers behind the per-value list definitions of {@link ListDefinitions}: one
 * method per operation, over borrowed {@link ValueAccess} operands and the batch's output cursor.
 * Element equality composes the scalar {@link ComparisonDefinitions} for leaf elements and {@link
 * NestedComparator} for nested ones; element movement composes {@link ListWriter} and {@link
 * ValueWriter}, which compose the shared nested copies. Each call works on one list row, so a
 * dispatch happens per row or per element range, never per copied element of a range.
 *
 * <p>Semantics, pinned to Ladybug {@code v0.22.1} ({@code src/function/list/*.cpp}): positions are
 * 1-based; extraction counts a negative index from the end and fails for zero and for an index
 * outside the list; a slice normalizes its inclusive endpoints as native {@code normalizeIndices}
 * does; membership and position skip null elements, and position reports the first match or zero; a
 * range includes its end, is empty when the end lies behind the start in the step's direction, and
 * fails for step zero.
 *
 * <p>Lifetime: stateless utility.
 */
public final class ListKernels {

  private ListKernels() {}

  // ---------------------------------------------------------------------------------------------
  // Length and search.

  public static long size(ValueAccess list, int row) {
    return list.size(row);
  }

  public static long positionBool(ValueAccess list, int row, boolean value) {
    VectorView elements = list.elements();
    int start = list.start(row);
    int size = list.size(row);
    for (int i = 0; i < size; i++) {
      int element = start + i;
      if (elements.isValid(element)
          && ComparisonDefinitions.equalsBool(elements.getBoolean(element), value)) {
        return i + 1;
      }
    }
    return 0;
  }

  public static long positionInt64(ValueAccess list, int row, long value) {
    VectorView elements = list.elements();
    int start = list.start(row);
    int size = list.size(row);
    for (int i = 0; i < size; i++) {
      int element = start + i;
      if (elements.isValid(element)
          && ComparisonDefinitions.equalsInt64(elements.getLong(element), value)) {
        return i + 1;
      }
    }
    return 0;
  }

  public static long positionInt32(ValueAccess list, int row, int value) {
    VectorView elements = list.elements();
    int start = list.start(row);
    int size = list.size(row);
    for (int i = 0; i < size; i++) {
      int element = start + i;
      if (elements.isValid(element)
          && ComparisonDefinitions.equalsInt32(elements.getInt(element), value)) {
        return i + 1;
      }
    }
    return 0;
  }

  public static long positionString(
      ValueAccess list, int row, MemorySegment data, long offset, int length) {
    VectorView elements = list.elements();
    MemorySegment bytes = elements.data();
    int start = list.start(row);
    int size = list.size(row);
    for (int i = 0; i < size; i++) {
      int element = start + i;
      if (!elements.isValid(element)) {
        continue;
      }
      long elementStart = elements.utf8Start(element);
      int elementLength = (int) (elements.utf8End(element) - elementStart);
      if (ComparisonDefinitions.equalsString(
          bytes, elementStart, elementLength, data, offset, length)) {
        return i + 1;
      }
    }
    return 0;
  }

  public static long positionInternalId(ValueAccess list, int row, long tableId, long offset) {
    VectorView elements = list.elements();
    int start = list.start(row);
    int size = list.size(row);
    for (int i = 0; i < size; i++) {
      int element = start + i;
      if (elements.isValid(element)
          && ComparisonDefinitions.equalsInternalId(
              elements.tableIdAt(element), elements.offsetAt(element), tableId, offset)) {
        return i + 1;
      }
    }
    return 0;
  }

  /** The first element equal to the interval under the normalized rule, as scalar {@code =}. */
  public static long positionInterval(ValueAccess list, int row, long word0, long micros) {
    VectorView elements = list.elements();
    int start = list.start(row);
    int size = list.size(row);
    for (int i = 0; i < size; i++) {
      int element = start + i;
      if (elements.isValid(element)
          && IntervalDefinitions.equalsInterval(
              elements.int128Low(element), elements.int128High(element), word0, micros)) {
        return i + 1;
      }
    }
    return 0;
  }

  public static long positionNested(
      ValueAccess list, int row, ValueAccess value, int valueRow, NestedComparator comparator) {
    int start = list.start(row);
    int size = list.size(row);
    for (int i = 0; i < size; i++) {
      int element = start + i;
      if (list.elementValid(element) && comparator.elementEquals(list, element, value, valueRow)) {
        return i + 1;
      }
    }
    return 0;
  }

  // ---------------------------------------------------------------------------------------------
  // Extraction and slices.

  /**
   * Copies the 1-based element {@code index} of the list at {@code row} to {@code position}, or
   * records a failure for a zero or out-of-range index and copies nothing.
   */
  public static boolean extract(
      ValueAccess list, int row, long index, ValueWriter out, int position, ErrorSink errors) {
    long size = list.size(row);
    if (index == 0 || (index > 0 && index > size) || (index < 0 && index < -size)) {
      errors.fail();
      return false;
    }
    long offset = index > 0 ? index - 1 : size + index;
    out.copy(list.elements(), list.start(row) + (int) offset, position);
    return true;
  }

  /** The native error of a failed extraction. */
  public static FunctionValueException extractFailure(long index) {
    return FunctionValueException.runtime(
        index == 0
            ? "List extract takes 1-based position."
            : "list_extract(list, index): index=" + index + " is out of range.");
  }

  /**
   * The elements of the inclusive 1-based range {@code [begin, end]} after native {@code
   * normalizeIndices}: a negative endpoint counts from the end, the start clamps to 1, the end to
   * the size, and a reversed range is empty.
   */
  public static boolean slice(
      ValueAccess list, int row, long begin, long end, ListWriter out, int position) {
    long size = list.size(row);
    long first = begin < 0 ? size + begin + 1 : begin;
    if (first <= 0) {
      first = 1;
    }
    long last = end < 0 ? size + end + 1 : end;
    if (last > size) {
      last = size;
    }
    if (last < first) {
      first = 1;
      last = 0;
    }
    out.begin(position);
    out.appendRange(list, list.start(row) + (int) (first - 1), (int) (last - first + 1));
    out.end(position);
    return true;
  }

  // ---------------------------------------------------------------------------------------------
  // List construction and movement.

  /** A list of every argument at {@code position}, null arguments as null elements. */
  public static boolean create(ArgumentAccess arguments, ListWriter out, int position) {
    out.begin(position);
    for (int i = 0; i < arguments.count(); i++) {
      out.appendValue(arguments.access(i), arguments.row(i, position));
    }
    out.end(position);
    return true;
  }

  public static boolean concat(
      ValueAccess left,
      int leftRow,
      ValueAccess right,
      int rightRow,
      ListWriter out,
      int position) {
    out.begin(position);
    out.appendRange(left, left.start(leftRow), left.size(leftRow));
    out.appendRange(right, right.start(rightRow), right.size(rightRow));
    out.end(position);
    return true;
  }

  public static boolean append(
      ValueAccess list, int row, ValueAccess value, int valueRow, ListWriter out, int position) {
    out.begin(position);
    out.appendRange(list, list.start(row), list.size(row));
    out.appendValue(value, valueRow);
    out.end(position);
    return true;
  }

  public static boolean prepend(
      ValueAccess list, int row, ValueAccess value, int valueRow, ListWriter out, int position) {
    out.begin(position);
    out.appendValue(value, valueRow);
    out.appendRange(list, list.start(row), list.size(row));
    out.end(position);
    return true;
  }

  public static boolean reverse(ValueAccess list, int row, ListWriter out, int position) {
    out.begin(position);
    out.appendReversed(list, list.start(row), list.size(row));
    out.end(position);
    return true;
  }

  // ---------------------------------------------------------------------------------------------
  // Ranges.

  /**
   * The inclusive {@code INT64} range from {@code start} to {@code end} by {@code step}, or a
   * failure for step zero or a range with more elements than one list may hold.
   */
  public static boolean range(
      long start, long end, long step, ListWriter out, int position, ErrorSink errors) {
    return range(start, end, step, false, out, position, errors);
  }

  /**
   * The inclusive integer range over values widened to {@code long}: signed widths sign-extend,
   * narrow unsigned widths zero-extend, and {@code UINT64} values are unsigned bit patterns ({@code
   * unsigned}). The list writes each element at its own width.
   */
  public static boolean range(
      long start,
      long end,
      long step,
      boolean unsigned,
      ListWriter out,
      int position,
      ErrorSink errors) {
    long count = unsigned ? unsignedRangeCount(start, end, step) : rangeCount(start, end, step);
    if (count < 0) {
      errors.fail();
      return false;
    }
    out.begin(position);
    out.appendIntegerSequence(start, step, (int) count);
    out.end(position);
    return true;
  }

  /** The native error of a failed range. */
  public static FunctionValueException rangeFailure(long start, long end, long step) {
    return rangeFailure(start, end, step, false);
  }

  /** The native error of a failed range, with {@code UINT64} values printed unsigned. */
  public static FunctionValueException rangeFailure(
      long start, long end, long step, boolean unsigned) {
    if (step == 0) {
      return FunctionValueException.runtime("Step of range cannot be 0.");
    }
    return FunctionValueException.runtime(
        "range("
            + (unsigned ? Long.toUnsignedString(start) : Long.toString(start))
            + ", "
            + (unsigned ? Long.toUnsignedString(end) : Long.toString(end))
            + ", "
            + (unsigned ? Long.toUnsignedString(step) : Long.toString(step))
            + ") has more than "
            + Limits.MAX_VECTOR_CAPACITY
            + " elements.");
  }

  /** {@link #rangeCount} over {@code UINT64} values, whose step is never negative. */
  static long unsignedRangeCount(long start, long end, long step) {
    if (step == 0) {
      return -1;
    }
    if (Long.compareUnsigned(end, start) < 0) {
      return 0;
    }
    long steps = Long.divideUnsigned(end - start, step);
    if (Long.compareUnsigned(steps, Limits.MAX_VECTOR_CAPACITY - 1L) > 0) {
      return -1;
    }
    return steps + 1;
  }

  /**
   * The exact element count of a range, or -1 for step zero or a count beyond the vector capacity
   * limit. Native computes the count in floating point; for every range a list can hold the exact
   * count is the native one, and the unsigned arithmetic here cannot overflow.
   */
  static long rangeCount(long start, long end, long step) {
    if (step == 0) {
      return -1;
    }
    long distance;
    long magnitude;
    if (step > 0) {
      if (end < start) {
        return 0;
      }
      distance = end - start;
      magnitude = step;
    } else {
      if (end > start) {
        return 0;
      }
      distance = start - end;
      magnitude = -step;
    }
    // distance and magnitude are exact as unsigned values: the difference of two longs in order
    // is below 2^64, and -Long.MIN_VALUE is 2^63 as an unsigned value.
    long steps = Long.divideUnsigned(distance, magnitude);
    if (Long.compareUnsigned(steps, Limits.MAX_VECTOR_CAPACITY - 1L) > 0) {
      return -1;
    }
    return steps + 1;
  }

  // ---------------------------------------------------------------------------------------------
  // Whole-value comparisons.

  public static int compare(
      ValueAccess left, int leftRow, ValueAccess right, int rightRow, NestedComparator comparator) {
    return comparator.compare(left, leftRow, right, rightRow);
  }

  public static boolean equal(
      ValueAccess left, int leftRow, ValueAccess right, int rightRow, NestedComparator comparator) {
    return comparator.equal(left, leftRow, right, rightRow);
  }
}
