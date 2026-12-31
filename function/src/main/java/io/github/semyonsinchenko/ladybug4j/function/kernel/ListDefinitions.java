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

  // The quantifiers over a parent's counts of true and null bodies and its list size, three-valued
  // beyond native (upstream #1769): each value holds when its {@code ...Known} is true, and the
  // result is null otherwise. Native counts a null body as false.

  /** {@code ALL}: true when every body is true. */
  public static boolean all(long trues, long nulls, long size) {
    return trues == size;
  }

  /** Whether {@code ALL} is known: no body is null, or one is false. */
  public static boolean allKnown(long trues, long nulls, long size) {
    return nulls == 0 || trues + nulls < size;
  }

  /** {@code ANY}: true when a body is true. */
  public static boolean any(long trues, long nulls, long size) {
    return trues > 0;
  }

  /** Whether {@code ANY} is known: a body is true, or none is null. */
  public static boolean anyKnown(long trues, long nulls, long size) {
    return trues > 0 || nulls == 0;
  }

  /** {@code NONE}: true when no body is true. */
  public static boolean none(long trues, long nulls, long size) {
    return trues == 0;
  }

  /** Whether {@code NONE} is known: a body is true, or none is null. */
  public static boolean noneKnown(long trues, long nulls, long size) {
    return trues > 0 || nulls == 0;
  }

  /** {@code SINGLE}: true when exactly one body is true. */
  public static boolean single(long trues, long nulls, long size) {
    return trues == 1;
  }

  /** Whether {@code SINGLE} is known: two bodies are true, or none is null. */
  public static boolean singleKnown(long trues, long nulls, long size) {
    return trues > 1 || nulls == 0;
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

  // LIST_CONTAINS and IN, beyond native (upstream #1816, #1217): true when a non-null element
  // equals the value, null when none does and the list holds a null element, else false. Each
  // writes its valid value and returns whether the value is valid.

  public static boolean containsBool(
      ValueAccess list, int row, boolean value, ValueWriter out, int position) {
    return ListKernels.membership(
        list, row, ListKernels.positionBool(list, row, value) != 0, out, position);
  }

  public static boolean containsInt64(
      ValueAccess list, int row, long value, ValueWriter out, int position) {
    return ListKernels.membership(
        list, row, ListKernels.positionInt64(list, row, value) != 0, out, position);
  }

  public static boolean containsInt32(
      ValueAccess list, int row, int value, ValueWriter out, int position) {
    return ListKernels.membership(
        list, row, ListKernels.positionInt32(list, row, value) != 0, out, position);
  }

  public static boolean containsString(
      ValueAccess list,
      int row,
      MemorySegment data,
      long offset,
      int length,
      ValueWriter out,
      int position) {
    return ListKernels.membership(
        list, row, ListKernels.positionString(list, row, data, offset, length) != 0, out, position);
  }

  public static boolean containsInternalId(
      ValueAccess list, int row, long tableId, long offset, ValueWriter out, int position) {
    return ListKernels.membership(
        list, row, ListKernels.positionInternalId(list, row, tableId, offset) != 0, out, position);
  }

  public static boolean containsInterval(
      ValueAccess list, int row, long word0, long micros, ValueWriter out, int position) {
    return ListKernels.membership(
        list, row, ListKernels.positionInterval(list, row, word0, micros) != 0, out, position);
  }

  public static boolean containsNested(
      ValueAccess list,
      int row,
      ValueAccess value,
      int valueRow,
      NestedComparator comparator,
      ValueWriter out,
      int position) {
    return ListKernels.membership(
        list,
        row,
        ListKernels.positionNested(list, row, value, valueRow, comparator) != 0,
        out,
        position);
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

  // Ranges over the other integer widths: the values are widened to long, and the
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

  // Ordering, deduplication and searches over one list's own elements.

  public static boolean sort(
      ValueAccess list, int row, NestedComparator comparator, ListWriter out, int position) {
    return ListKernels.sort(list, row, false, true, comparator, out, position);
  }

  public static boolean sortWithOrder(
      ValueAccess list,
      int row,
      MemorySegment orderData,
      long orderOffset,
      int orderLength,
      NestedComparator comparator,
      ListWriter out,
      int position,
      ErrorSink errors) {
    return ListKernels.sortByTexts(
        list,
        row,
        false,
        orderData,
        orderOffset,
        orderLength,
        null,
        0L,
        0,
        comparator,
        out,
        position,
        errors);
  }

  public static FunctionValueException sortWithOrderFailure(
      ValueAccess list,
      int row,
      MemorySegment orderData,
      long orderOffset,
      int orderLength,
      NestedComparator comparator,
      ListWriter out,
      int position) {
    return ListKernels.sortOrderFailure();
  }

  public static boolean sortWithOrders(
      ValueAccess list,
      int row,
      MemorySegment orderData,
      long orderOffset,
      int orderLength,
      MemorySegment nullsData,
      long nullsOffset,
      int nullsLength,
      NestedComparator comparator,
      ListWriter out,
      int position,
      ErrorSink errors) {
    return ListKernels.sortByTexts(
        list,
        row,
        false,
        orderData,
        orderOffset,
        orderLength,
        nullsData,
        nullsOffset,
        nullsLength,
        comparator,
        out,
        position,
        errors);
  }

  /** Native checks the sort order before the null order. */
  public static FunctionValueException sortWithOrdersFailure(
      ValueAccess list,
      int row,
      MemorySegment orderData,
      long orderOffset,
      int orderLength,
      MemorySegment nullsData,
      long nullsOffset,
      int nullsLength,
      NestedComparator comparator,
      ListWriter out,
      int position) {
    return ListKernels.sortOrder(orderData, orderOffset, orderLength) < 0
        ? ListKernels.sortOrderFailure()
        : ListKernels.nullOrderFailure();
  }

  public static boolean reverseSort(
      ValueAccess list, int row, NestedComparator comparator, ListWriter out, int position) {
    return ListKernels.sort(list, row, true, true, comparator, out, position);
  }

  public static boolean reverseSortWithNullOrder(
      ValueAccess list,
      int row,
      MemorySegment nullsData,
      long nullsOffset,
      int nullsLength,
      NestedComparator comparator,
      ListWriter out,
      int position,
      ErrorSink errors) {
    return ListKernels.sortByTexts(
        list,
        row,
        true,
        null,
        0L,
        0,
        nullsData,
        nullsOffset,
        nullsLength,
        comparator,
        out,
        position,
        errors);
  }

  public static FunctionValueException reverseSortWithNullOrderFailure(
      ValueAccess list,
      int row,
      MemorySegment nullsData,
      long nullsOffset,
      int nullsLength,
      NestedComparator comparator,
      ListWriter out,
      int position) {
    return ListKernels.nullOrderFailure();
  }

  public static boolean distinct(
      ValueAccess list, int row, NestedComparator comparator, ListWriter out, int position) {
    return ListKernels.distinct(list, row, comparator, out, position);
  }

  public static long unique(ValueAccess list, int row, NestedComparator comparator) {
    return ListKernels.unique(list, row, comparator);
  }

  public static boolean anyValue(ValueAccess list, int row, ValueWriter out, int position) {
    return ListKernels.anyValue(list, row, out, position);
  }

  public static boolean hasAll(
      ValueAccess left, int leftRow, ValueAccess right, int rightRow, NestedComparator comparator) {
    return ListKernels.hasElements(left, leftRow, right, rightRow, comparator, true);
  }

  public static boolean hasAny(
      ValueAccess left, int leftRow, ValueAccess right, int rightRow, NestedComparator comparator) {
    return ListKernels.hasElements(left, leftRow, right, rightRow, comparator, false);
  }

  public static boolean min(
      ValueAccess list, int row, NestedComparator comparator, ValueWriter out, int position) {
    return ListKernels.extreme(list, row, false, comparator, out, position);
  }

  public static boolean max(
      ValueAccess list, int row, NestedComparator comparator, ValueWriter out, int position) {
    return ListKernels.extreme(list, row, true, comparator, out, position);
  }

  public static boolean toText(
      MemorySegment separator,
      long separatorOffset,
      int separatorLength,
      ValueAccess list,
      int row,
      ValueWriter out,
      int position,
      ErrorSink errors) {
    return ListKernels.toText(
        separator, separatorOffset, separatorLength, list, row, out, position, errors);
  }

  public static FunctionValueException toTextFailure(
      MemorySegment separator,
      long separatorOffset,
      int separatorLength,
      ValueAccess list,
      int row,
      ValueWriter out,
      int position) {
    return ListKernels.toTextFailure();
  }

  // Sums and products, one per element type, chosen by the call's result type.

  public static long sumInt64(ValueAccess list, int row, ErrorSink errors) {
    return ListKernels.sumInt64(list, row, errors);
  }

  public static FunctionValueException sumInt64Failure(ValueAccess list, int row) {
    return ListKernels.sumInt64Failure(list, row);
  }

  public static long productInt64(ValueAccess list, int row, ErrorSink errors) {
    return ListKernels.productInt64(list, row, errors);
  }

  public static FunctionValueException productInt64Failure(ValueAccess list, int row) {
    return ListKernels.productInt64Failure(list, row);
  }

  public static int sumInt32(ValueAccess list, int row, ErrorSink errors) {
    return ListKernels.sumInt32(list, row, errors);
  }

  public static FunctionValueException sumInt32Failure(ValueAccess list, int row) {
    return ListKernels.sumInt32Failure(list, row);
  }

  public static int productInt32(ValueAccess list, int row, ErrorSink errors) {
    return ListKernels.productInt32(list, row, errors);
  }

  public static FunctionValueException productInt32Failure(ValueAccess list, int row) {
    return ListKernels.productInt32Failure(list, row);
  }

  public static short sumInt16(ValueAccess list, int row, ErrorSink errors) {
    return ListKernels.sumInt16(list, row, errors);
  }

  public static FunctionValueException sumInt16Failure(ValueAccess list, int row) {
    return ListKernels.sumInt16Failure(list, row);
  }

  public static short productInt16(ValueAccess list, int row, ErrorSink errors) {
    return ListKernels.productInt16(list, row, errors);
  }

  public static FunctionValueException productInt16Failure(ValueAccess list, int row) {
    return ListKernels.productInt16Failure(list, row);
  }

  public static byte sumInt8(ValueAccess list, int row, ErrorSink errors) {
    return ListKernels.sumInt8(list, row, errors);
  }

  public static FunctionValueException sumInt8Failure(ValueAccess list, int row) {
    return ListKernels.sumInt8Failure(list, row);
  }

  public static byte productInt8(ValueAccess list, int row, ErrorSink errors) {
    return ListKernels.productInt8(list, row, errors);
  }

  public static FunctionValueException productInt8Failure(ValueAccess list, int row) {
    return ListKernels.productInt8Failure(list, row);
  }

  public static long sumUInt64(ValueAccess list, int row, ErrorSink errors) {
    return ListKernels.sumUInt64(list, row, errors);
  }

  public static FunctionValueException sumUInt64Failure(ValueAccess list, int row) {
    return ListKernels.sumUInt64Failure(list, row);
  }

  public static long productUInt64(ValueAccess list, int row, ErrorSink errors) {
    return ListKernels.productUInt64(list, row, errors);
  }

  public static FunctionValueException productUInt64Failure(ValueAccess list, int row) {
    return ListKernels.productUInt64Failure(list, row);
  }

  public static int sumUInt32(ValueAccess list, int row, ErrorSink errors) {
    return ListKernels.sumUInt32(list, row, errors);
  }

  public static FunctionValueException sumUInt32Failure(ValueAccess list, int row) {
    return ListKernels.sumUInt32Failure(list, row);
  }

  public static int productUInt32(ValueAccess list, int row, ErrorSink errors) {
    return ListKernels.productUInt32(list, row, errors);
  }

  public static FunctionValueException productUInt32Failure(ValueAccess list, int row) {
    return ListKernels.productUInt32Failure(list, row);
  }

  public static short sumUInt16(ValueAccess list, int row, ErrorSink errors) {
    return ListKernels.sumUInt16(list, row, errors);
  }

  public static FunctionValueException sumUInt16Failure(ValueAccess list, int row) {
    return ListKernels.sumUInt16Failure(list, row);
  }

  public static short productUInt16(ValueAccess list, int row, ErrorSink errors) {
    return ListKernels.productUInt16(list, row, errors);
  }

  public static FunctionValueException productUInt16Failure(ValueAccess list, int row) {
    return ListKernels.productUInt16Failure(list, row);
  }

  public static byte sumUInt8(ValueAccess list, int row, ErrorSink errors) {
    return ListKernels.sumUInt8(list, row, errors);
  }

  public static FunctionValueException sumUInt8Failure(ValueAccess list, int row) {
    return ListKernels.sumUInt8Failure(list, row);
  }

  public static byte productUInt8(ValueAccess list, int row, ErrorSink errors) {
    return ListKernels.productUInt8(list, row, errors);
  }

  public static FunctionValueException productUInt8Failure(ValueAccess list, int row) {
    return ListKernels.productUInt8Failure(list, row);
  }

  public static float sumFloat(ValueAccess list, int row) {
    return ListKernels.sumFloat(list, row);
  }

  public static float productFloat(ValueAccess list, int row) {
    return ListKernels.productFloat(list, row);
  }

  public static double sumDouble(ValueAccess list, int row) {
    return ListKernels.sumDouble(list, row);
  }

  public static double productDouble(ValueAccess list, int row) {
    return ListKernels.productDouble(list, row);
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
