package io.github.semyonsinchenko.ladybug4j.function.kernel;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import io.github.semyonsinchenko.ladybug4j.function.string.TextFunctions;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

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

  /**
   * The three-valued membership of a list at {@code row}: writes {@code true} when {@code found},
   * else {@code false} unless the list holds a null element, and returns whether a value was
   * written; a list with a null element and no match is null.
   */
  public static boolean membership(
      ValueAccess list, int row, boolean found, ValueWriter out, int position) {
    if (!found && hasNullElement(list, row)) {
      return false;
    }
    out.setBoolean(position, found);
    return true;
  }

  /** Whether the list at {@code row} holds a null element. */
  public static boolean hasNullElement(ValueAccess list, int row) {
    int start = list.start(row);
    int end = start + list.size(row);
    for (int element = start; element < end; element++) {
      if (!list.elementValid(element)) {
        return true;
      }
    }
    return false;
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
  // Ordering, deduplication and searches over one list's own elements. Element order, equality
  // and hashes are the comparator's native nested rules, started at the list shape's element, so
  // every element type, leaf or nested, has one definition of each.

  /**
   * The {@code LIST_SORT} order text: 0 for {@code ASC}, 1 for {@code DESC}, ASCII case-insensitive
   * as native {@code StringUtils::getUpper}; -1 for anything else.
   */
  public static int sortOrder(MemorySegment data, long offset, int length) {
    if (equalsUpperAscii(data, offset, length, ASC)) {
      return 0;
    }
    return equalsUpperAscii(data, offset, length, DESC) ? 1 : -1;
  }

  /** The {@code LIST_SORT} null-order text: 0 for {@code NULLS FIRST}, 1 for {@code NULLS LAST}. */
  public static int nullOrder(MemorySegment data, long offset, int length) {
    if (equalsUpperAscii(data, offset, length, NULLS_FIRST)) {
      return 0;
    }
    return equalsUpperAscii(data, offset, length, NULLS_LAST) ? 1 : -1;
  }

  private static final byte[] ASC = {'A', 'S', 'C'};
  private static final byte[] DESC = {'D', 'E', 'S', 'C'};
  private static final byte[] NULLS_FIRST = {'N', 'U', 'L', 'L', 'S', ' ', 'F', 'I', 'R', 'S', 'T'};
  private static final byte[] NULLS_LAST = {'N', 'U', 'L', 'L', 'S', ' ', 'L', 'A', 'S', 'T'};

  private static boolean equalsUpperAscii(
      MemorySegment data, long offset, int length, byte[] upper) {
    if (length != upper.length) {
      return false;
    }
    for (int i = 0; i < length; i++) {
      byte b = data.get(ValueLayout.JAVA_BYTE, offset + i);
      if (b >= 'a' && b <= 'z') {
        b = (byte) (b - ('a' - 'A'));
      }
      if (b != upper[i]) {
        return false;
      }
    }
    return true;
  }

  /** The native error of an order text {@link #sortOrder} rejects. */
  public static FunctionValueException sortOrderFailure() {
    return FunctionValueException.runtime("Invalid sortOrder");
  }

  /** The native error of a null-order text {@link #nullOrder} rejects. */
  public static FunctionValueException nullOrderFailure() {
    return FunctionValueException.runtime("Invalid nullOrder");
  }

  /**
   * {@link #sort} with the order and null order given as texts; without an order text ({@code
   * null}) the order is {@code descending}, without a null-order text nulls come first. A text
   * native rejects is a failure that sorts nothing; the order text is checked first.
   */
  public static boolean sortByTexts(
      ValueAccess list,
      int row,
      boolean descending,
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
    int order =
        orderData == null ? (descending ? 1 : 0) : sortOrder(orderData, orderOffset, orderLength);
    int nulls = nullsData == null ? 0 : nullOrder(nullsData, nullsOffset, nullsLength);
    if (order < 0 || nulls < 0) {
      errors.fail();
      return false;
    }
    return sort(list, row, order == 1, nulls == 0, comparator, out, position);
  }

  /**
   * The list at {@code row} sorted as native {@code BaseListSortOperation::sortValues}: its null
   * elements first or last, the others ascending or descending. Equal elements keep their order (a
   * stable merge sort; native's {@code std::sort} leaves their order unspecified).
   */
  public static boolean sort(
      ValueAccess list,
      int row,
      boolean descending,
      boolean nullsFirst,
      NestedComparator comparator,
      ListWriter out,
      int position) {
    VectorView elements = list.elements();
    int start = list.start(row);
    int size = list.size(row);
    int[] order = out.positionScratch(size);
    int nulls = 0;
    for (int i = 0; i < size; i++) {
      if (!elements.isValid(start + i)) {
        nulls++;
      }
    }
    int valid = size - nulls;
    int validAt = nullsFirst ? nulls : 0;
    int nullAt = nullsFirst ? 0 : valid;
    for (int i = 0; i < size; i++) {
      int element = start + i;
      if (elements.isValid(element)) {
        order[validAt++] = element;
      } else {
        order[nullAt++] = element;
      }
    }
    sortRows(elements, order, nullsFirst ? nulls : 0, valid, descending, comparator);
    out.begin(position);
    out.appendPositions(elements, order, size);
    out.end(position);
    return true;
  }

  /**
   * Sorts {@code rows[from..from + count)}, element rows of {@code elements}, by a stable bottom-up
   * merge sort; a later row moves before an earlier one only when it orders strictly before it.
   */
  private static void sortRows(
      VectorView elements,
      int[] rows,
      int from,
      int count,
      boolean descending,
      NestedComparator comparator) {
    if (count < 2) {
      return;
    }
    int[] buffer = comparator.mergeScratch(count);
    int[] source = rows;
    int sourceFrom = from;
    int[] target = buffer;
    int targetFrom = 0;
    for (int width = 1; width < count; width <<= 1) {
      for (int low = 0; low < count; low += width << 1) {
        int middle = Math.min(low + width, count);
        int high = Math.min(low + (width << 1), count);
        int i = low;
        int j = middle;
        int k = low;
        while (i < middle && j < high) {
          int order =
              comparator.compareElements(elements, source[sourceFrom + j], source[sourceFrom + i]);
          if (descending ? order > 0 : order < 0) {
            target[targetFrom + k++] = source[sourceFrom + j++];
          } else {
            target[targetFrom + k++] = source[sourceFrom + i++];
          }
        }
        while (i < middle) {
          target[targetFrom + k++] = source[sourceFrom + i++];
        }
        while (j < high) {
          target[targetFrom + k++] = source[sourceFrom + j++];
        }
      }
      int[] swapped = source;
      source = target;
      target = swapped;
      int swappedFrom = sourceFrom;
      sourceFrom = targetFrom;
      targetFrom = swappedFrom;
    }
    if (source != rows) {
      System.arraycopy(source, sourceFrom, rows, from, count);
    }
  }

  /**
   * The first occurrence of each distinct non-null element of the list at {@code row}, in list
   * order, as native {@code ListDistinct}'s value set keeps them.
   */
  public static boolean distinct(
      ValueAccess list, int row, NestedComparator comparator, ListWriter out, int position) {
    VectorView elements = list.elements();
    int size = list.size(row);
    int[] kept = out.positionScratch(size);
    int count = distinctRows(elements, list.start(row), size, comparator, kept);
    out.begin(position);
    out.appendPositions(elements, kept, count);
    out.end(position);
    return true;
  }

  /** The number of distinct non-null elements, as native {@code ListUnique}. */
  public static long unique(ValueAccess list, int row, NestedComparator comparator) {
    int size = list.size(row);
    return distinctRows(
        list.elements(), list.start(row), size, comparator, comparator.mergeScratch(size));
  }

  /**
   * Writes the first occurrence of each distinct non-null element row of {@code [start, start +
   * size)} to {@code kept}, in order, and returns their count: one hash pass over the valid rows,
   * then an open-addressing table of their indexes with linear probing.
   */
  private static int distinctRows(
      VectorView elements, int start, int size, NestedComparator comparator, int[] kept) {
    int[] rows = comparator.rowScratch(size);
    int valid = validRows(elements, start, size, rows);
    if (valid == 0) {
      return 0;
    }
    long[] hashes = comparator.hashScratch(valid);
    comparator.hashElements(elements, rows, valid, hashes);
    int capacity = tableCapacity(valid);
    int[] table = comparator.tableScratch(capacity);
    java.util.Arrays.fill(table, 0, capacity, -1);
    int mask = capacity - 1;
    int count = 0;
    for (int i = 0; i < valid; i++) {
      int slot = slot(hashes[i], mask);
      boolean duplicate = false;
      for (int other = table[slot]; other >= 0; other = table[slot]) {
        if (hashes[other] == hashes[i]
            && comparator.equalElements(elements, rows[other], elements, rows[i])) {
          duplicate = true;
          break;
        }
        slot = (slot + 1) & mask;
      }
      if (!duplicate) {
        table[slot] = i;
        kept[count++] = rows[i];
      }
    }
    return count;
  }

  /**
   * {@code LIST_HAS_ALL} with {@code all}, else {@code LIST_HAS_ANY}: whether every, or some,
   * non-null element of the right list equals a non-null element of the left one, as native's
   * {@code ListPosition} search per right element. A right list without non-null elements gives
   * true for all and false for any.
   */
  public static boolean hasElements(
      ValueAccess left,
      int leftRow,
      ValueAccess right,
      int rightRow,
      NestedComparator comparator,
      boolean all) {
    VectorView leftElements = left.elements();
    VectorView rightElements = right.elements();
    int leftSize = left.size(leftRow);
    int rightSize = right.size(rightRow);
    int[] probes = comparator.mergeScratch(rightSize);
    int probeCount = validRows(rightElements, right.start(rightRow), rightSize, probes);
    if (probeCount == 0) {
      return all;
    }
    int[] rows = comparator.rowScratch(leftSize);
    int valid = validRows(leftElements, left.start(leftRow), leftSize, rows);
    if (valid == 0) {
      return false;
    }
    long[] hashes = comparator.hashScratch(valid);
    comparator.hashElements(leftElements, rows, valid, hashes);
    int capacity = tableCapacity(valid);
    int[] table = comparator.tableScratch(capacity);
    java.util.Arrays.fill(table, 0, capacity, -1);
    int mask = capacity - 1;
    for (int i = 0; i < valid; i++) {
      int slot = slot(hashes[i], mask);
      while (table[slot] >= 0) {
        slot = (slot + 1) & mask;
      }
      table[slot] = i;
    }
    long[] probeHashes = comparator.otherHashScratch(probeCount);
    comparator.hashElements(rightElements, probes, probeCount, probeHashes);
    for (int p = 0; p < probeCount; p++) {
      boolean found = false;
      int slot = slot(probeHashes[p], mask);
      for (int at = table[slot]; at >= 0; at = table[slot]) {
        if (hashes[at] == probeHashes[p]
            && comparator.equalElements(leftElements, rows[at], rightElements, probes[p])) {
          found = true;
          break;
        }
        slot = (slot + 1) & mask;
      }
      if (found != all) {
        return found;
      }
    }
    return all;
  }

  /** Writes the valid element rows of {@code [start, start + size)} to {@code rows}; the count. */
  private static int validRows(VectorView elements, int start, int size, int[] rows) {
    int valid = 0;
    for (int i = 0; i < size; i++) {
      int element = start + i;
      if (elements.isValid(element)) {
        rows[valid++] = element;
      }
    }
    return valid;
  }

  /** The power-of-two slot count of a table of {@code entries}, at most half full. */
  private static int tableCapacity(int entries) {
    int capacity = 2;
    while (capacity < 2L * entries) {
      capacity <<= 1;
    }
    return capacity;
  }

  /** The home slot of a hash: its high product bits, since native hashes vary in the low ones. */
  private static int slot(long hash, int mask) {
    return (int) ((hash * 0x9E3779B97F4A7C15L) >>> 32) & mask;
  }

  /**
   * Copies the least ({@code max} false) or greatest non-null element of the list at {@code row} to
   * {@code position}, the first of equal ones as native {@code ListMinMax}; false, writing nothing,
   * when the list has no non-null element.
   */
  public static boolean extreme(
      ValueAccess list,
      int row,
      boolean max,
      NestedComparator comparator,
      ValueWriter out,
      int position) {
    VectorView elements = list.elements();
    int start = list.start(row);
    int end = start + list.size(row);
    int best = -1;
    for (int element = start; element < end; element++) {
      if (!elements.isValid(element)) {
        continue;
      }
      if (best < 0) {
        best = element;
        continue;
      }
      int order = comparator.compareElements(elements, element, best);
      if (max ? order > 0 : order < 0) {
        best = element;
      }
    }
    if (best < 0) {
      return false;
    }
    out.copy(elements, best, position);
    return true;
  }

  /**
   * Copies the first non-null element of the list at {@code row} to {@code position}; false,
   * writing nothing, when there is none (native returns the element type's default value then).
   */
  public static boolean anyValue(ValueAccess list, int row, ValueWriter out, int position) {
    VectorView elements = list.elements();
    int start = list.start(row);
    int end = start + list.size(row);
    for (int element = start; element < end; element++) {
      if (elements.isValid(element)) {
        out.copy(elements, element, position);
        return true;
      }
    }
    return false;
  }

  /**
   * The non-null {@code STRING} elements of the list at {@code row} joined by the separator, as
   * native {@code ListToString}; a failure when the result would exceed the maximum string size.
   */
  public static boolean toText(
      MemorySegment separator,
      long separatorOffset,
      int separatorLength,
      ValueAccess list,
      int row,
      ValueWriter out,
      int position,
      ErrorSink errors) {
    VectorView elements = list.elements();
    MemorySegment bytes = elements.data();
    int start = list.start(row);
    int end = start + list.size(row);
    long length = 0;
    int joined = 0;
    for (int element = start; element < end; element++) {
      if (elements.isValid(element)) {
        length += elements.utf8End(element) - elements.utf8Start(element);
        joined++;
      }
    }
    if (joined > 1) {
      length += (long) separatorLength * (joined - 1);
    }
    if (length > TextFunctions.MAX_LENGTH) {
      errors.fail();
      return false;
    }
    out.beginText();
    boolean first = true;
    for (int element = start; element < end; element++) {
      if (!elements.isValid(element)) {
        continue;
      }
      if (!first) {
        out.appendBytes(separator, separatorOffset, separatorLength);
      }
      first = false;
      long elementStart = elements.utf8Start(element);
      out.appendBytes(bytes, elementStart, (int) (elements.utf8End(element) - elementStart));
    }
    out.endText(position);
    return true;
  }

  /** The error of a joined text longer than the maximum string size. */
  public static FunctionValueException toTextFailure() {
    return FunctionValueException.runtime(
        "list_to_string(): the result would exceed the maximum string size of "
            + TextFunctions.MAX_LENGTH
            + " bytes.");
  }

  // ---------------------------------------------------------------------------------------------
  // Sums and products of the non-null elements, checked like the scalar operators: an integer
  // result outside its type fails with the operator's overflow error (native wraps).

  public static long sumInt64(ValueAccess list, int row, ErrorSink errors) {
    VectorView elements = list.elements();
    int start = list.start(row);
    int end = start + list.size(row);
    long result = 0L;
    for (int element = start; element < end; element++) {
      if (elements.isValid(element)) {
        result = ArithmeticDefinitions.add(result, elements.getLong(element), errors);
      }
    }
    return result;
  }

  /**
   * The overflow error of the first failing step of {@link #sumInt64}, built on the failure path.
   */
  public static FunctionValueException sumInt64Failure(ValueAccess list, int row) {
    VectorView elements = list.elements();
    int start = list.start(row);
    int end = start + list.size(row);
    ErrorSink step = new ErrorSink();
    long result = 0L;
    for (int element = start; element < end; element++) {
      if (elements.isValid(element)) {
        long value = elements.getLong(element);
        long next = ArithmeticDefinitions.add(result, value, step);
        if (step.takeFailure()) {
          return ArithmeticDefinitions.addFailure(result, value);
        }
        result = next;
      }
    }
    throw new IllegalStateException("sumInt64 reported a failure that does not recur");
  }

  public static long productInt64(ValueAccess list, int row, ErrorSink errors) {
    VectorView elements = list.elements();
    int start = list.start(row);
    int end = start + list.size(row);
    long result = 1L;
    for (int element = start; element < end; element++) {
      if (elements.isValid(element)) {
        result = ArithmeticDefinitions.multiply(result, elements.getLong(element), errors);
      }
    }
    return result;
  }

  /**
   * The overflow error of the first failing step of {@link #productInt64}, built on the failure
   * path.
   */
  public static FunctionValueException productInt64Failure(ValueAccess list, int row) {
    VectorView elements = list.elements();
    int start = list.start(row);
    int end = start + list.size(row);
    ErrorSink step = new ErrorSink();
    long result = 1L;
    for (int element = start; element < end; element++) {
      if (elements.isValid(element)) {
        long value = elements.getLong(element);
        long next = ArithmeticDefinitions.multiply(result, value, step);
        if (step.takeFailure()) {
          return ArithmeticDefinitions.multiplyFailure(result, value);
        }
        result = next;
      }
    }
    throw new IllegalStateException("productInt64 reported a failure that does not recur");
  }

  public static int sumInt32(ValueAccess list, int row, ErrorSink errors) {
    VectorView elements = list.elements();
    int start = list.start(row);
    int end = start + list.size(row);
    int result = 0;
    for (int element = start; element < end; element++) {
      if (elements.isValid(element)) {
        result = ArithmeticDefinitions.addInt32(result, elements.getInt(element), errors);
      }
    }
    return result;
  }

  /**
   * The overflow error of the first failing step of {@link #sumInt32}, built on the failure path.
   */
  public static FunctionValueException sumInt32Failure(ValueAccess list, int row) {
    VectorView elements = list.elements();
    int start = list.start(row);
    int end = start + list.size(row);
    ErrorSink step = new ErrorSink();
    int result = 0;
    for (int element = start; element < end; element++) {
      if (elements.isValid(element)) {
        int value = elements.getInt(element);
        int next = ArithmeticDefinitions.addInt32(result, value, step);
        if (step.takeFailure()) {
          return ArithmeticDefinitions.addInt32Failure(result, value);
        }
        result = next;
      }
    }
    throw new IllegalStateException("sumInt32 reported a failure that does not recur");
  }

  public static int productInt32(ValueAccess list, int row, ErrorSink errors) {
    VectorView elements = list.elements();
    int start = list.start(row);
    int end = start + list.size(row);
    int result = 1;
    for (int element = start; element < end; element++) {
      if (elements.isValid(element)) {
        result = ArithmeticDefinitions.multiplyInt32(result, elements.getInt(element), errors);
      }
    }
    return result;
  }

  /**
   * The overflow error of the first failing step of {@link #productInt32}, built on the failure
   * path.
   */
  public static FunctionValueException productInt32Failure(ValueAccess list, int row) {
    VectorView elements = list.elements();
    int start = list.start(row);
    int end = start + list.size(row);
    ErrorSink step = new ErrorSink();
    int result = 1;
    for (int element = start; element < end; element++) {
      if (elements.isValid(element)) {
        int value = elements.getInt(element);
        int next = ArithmeticDefinitions.multiplyInt32(result, value, step);
        if (step.takeFailure()) {
          return ArithmeticDefinitions.multiplyInt32Failure(result, value);
        }
        result = next;
      }
    }
    throw new IllegalStateException("productInt32 reported a failure that does not recur");
  }

  public static short sumInt16(ValueAccess list, int row, ErrorSink errors) {
    VectorView elements = list.elements();
    int start = list.start(row);
    int end = start + list.size(row);
    short result = (short) 0;
    for (int element = start; element < end; element++) {
      if (elements.isValid(element)) {
        result = ArithmeticDefinitions.addInt16(result, elements.getShort(element), errors);
      }
    }
    return result;
  }

  /**
   * The overflow error of the first failing step of {@link #sumInt16}, built on the failure path.
   */
  public static FunctionValueException sumInt16Failure(ValueAccess list, int row) {
    VectorView elements = list.elements();
    int start = list.start(row);
    int end = start + list.size(row);
    ErrorSink step = new ErrorSink();
    short result = (short) 0;
    for (int element = start; element < end; element++) {
      if (elements.isValid(element)) {
        short value = elements.getShort(element);
        short next = ArithmeticDefinitions.addInt16(result, value, step);
        if (step.takeFailure()) {
          return ArithmeticDefinitions.addInt16Failure(result, value);
        }
        result = next;
      }
    }
    throw new IllegalStateException("sumInt16 reported a failure that does not recur");
  }

  public static short productInt16(ValueAccess list, int row, ErrorSink errors) {
    VectorView elements = list.elements();
    int start = list.start(row);
    int end = start + list.size(row);
    short result = (short) 1;
    for (int element = start; element < end; element++) {
      if (elements.isValid(element)) {
        result = ArithmeticDefinitions.multiplyInt16(result, elements.getShort(element), errors);
      }
    }
    return result;
  }

  /**
   * The overflow error of the first failing step of {@link #productInt16}, built on the failure
   * path.
   */
  public static FunctionValueException productInt16Failure(ValueAccess list, int row) {
    VectorView elements = list.elements();
    int start = list.start(row);
    int end = start + list.size(row);
    ErrorSink step = new ErrorSink();
    short result = (short) 1;
    for (int element = start; element < end; element++) {
      if (elements.isValid(element)) {
        short value = elements.getShort(element);
        short next = ArithmeticDefinitions.multiplyInt16(result, value, step);
        if (step.takeFailure()) {
          return ArithmeticDefinitions.multiplyInt16Failure(result, value);
        }
        result = next;
      }
    }
    throw new IllegalStateException("productInt16 reported a failure that does not recur");
  }

  public static byte sumInt8(ValueAccess list, int row, ErrorSink errors) {
    VectorView elements = list.elements();
    int start = list.start(row);
    int end = start + list.size(row);
    byte result = (byte) 0;
    for (int element = start; element < end; element++) {
      if (elements.isValid(element)) {
        result = ArithmeticDefinitions.addInt8(result, elements.getByte(element), errors);
      }
    }
    return result;
  }

  /**
   * The overflow error of the first failing step of {@link #sumInt8}, built on the failure path.
   */
  public static FunctionValueException sumInt8Failure(ValueAccess list, int row) {
    VectorView elements = list.elements();
    int start = list.start(row);
    int end = start + list.size(row);
    ErrorSink step = new ErrorSink();
    byte result = (byte) 0;
    for (int element = start; element < end; element++) {
      if (elements.isValid(element)) {
        byte value = elements.getByte(element);
        byte next = ArithmeticDefinitions.addInt8(result, value, step);
        if (step.takeFailure()) {
          return ArithmeticDefinitions.addInt8Failure(result, value);
        }
        result = next;
      }
    }
    throw new IllegalStateException("sumInt8 reported a failure that does not recur");
  }

  public static byte productInt8(ValueAccess list, int row, ErrorSink errors) {
    VectorView elements = list.elements();
    int start = list.start(row);
    int end = start + list.size(row);
    byte result = (byte) 1;
    for (int element = start; element < end; element++) {
      if (elements.isValid(element)) {
        result = ArithmeticDefinitions.multiplyInt8(result, elements.getByte(element), errors);
      }
    }
    return result;
  }

  /**
   * The overflow error of the first failing step of {@link #productInt8}, built on the failure
   * path.
   */
  public static FunctionValueException productInt8Failure(ValueAccess list, int row) {
    VectorView elements = list.elements();
    int start = list.start(row);
    int end = start + list.size(row);
    ErrorSink step = new ErrorSink();
    byte result = (byte) 1;
    for (int element = start; element < end; element++) {
      if (elements.isValid(element)) {
        byte value = elements.getByte(element);
        byte next = ArithmeticDefinitions.multiplyInt8(result, value, step);
        if (step.takeFailure()) {
          return ArithmeticDefinitions.multiplyInt8Failure(result, value);
        }
        result = next;
      }
    }
    throw new IllegalStateException("productInt8 reported a failure that does not recur");
  }

  public static long sumUInt64(ValueAccess list, int row, ErrorSink errors) {
    VectorView elements = list.elements();
    int start = list.start(row);
    int end = start + list.size(row);
    long result = 0L;
    for (int element = start; element < end; element++) {
      if (elements.isValid(element)) {
        result = ArithmeticDefinitions.addUInt64(result, elements.getLong(element), errors);
      }
    }
    return result;
  }

  /**
   * The overflow error of the first failing step of {@link #sumUInt64}, built on the failure path.
   */
  public static FunctionValueException sumUInt64Failure(ValueAccess list, int row) {
    VectorView elements = list.elements();
    int start = list.start(row);
    int end = start + list.size(row);
    ErrorSink step = new ErrorSink();
    long result = 0L;
    for (int element = start; element < end; element++) {
      if (elements.isValid(element)) {
        long value = elements.getLong(element);
        long next = ArithmeticDefinitions.addUInt64(result, value, step);
        if (step.takeFailure()) {
          return ArithmeticDefinitions.addUInt64Failure(result, value);
        }
        result = next;
      }
    }
    throw new IllegalStateException("sumUInt64 reported a failure that does not recur");
  }

  public static long productUInt64(ValueAccess list, int row, ErrorSink errors) {
    VectorView elements = list.elements();
    int start = list.start(row);
    int end = start + list.size(row);
    long result = 1L;
    for (int element = start; element < end; element++) {
      if (elements.isValid(element)) {
        result = ArithmeticDefinitions.multiplyUInt64(result, elements.getLong(element), errors);
      }
    }
    return result;
  }

  /**
   * The overflow error of the first failing step of {@link #productUInt64}, built on the failure
   * path.
   */
  public static FunctionValueException productUInt64Failure(ValueAccess list, int row) {
    VectorView elements = list.elements();
    int start = list.start(row);
    int end = start + list.size(row);
    ErrorSink step = new ErrorSink();
    long result = 1L;
    for (int element = start; element < end; element++) {
      if (elements.isValid(element)) {
        long value = elements.getLong(element);
        long next = ArithmeticDefinitions.multiplyUInt64(result, value, step);
        if (step.takeFailure()) {
          return ArithmeticDefinitions.multiplyUInt64Failure(result, value);
        }
        result = next;
      }
    }
    throw new IllegalStateException("productUInt64 reported a failure that does not recur");
  }

  public static int sumUInt32(ValueAccess list, int row, ErrorSink errors) {
    VectorView elements = list.elements();
    int start = list.start(row);
    int end = start + list.size(row);
    int result = 0;
    for (int element = start; element < end; element++) {
      if (elements.isValid(element)) {
        result = ArithmeticDefinitions.addUInt32(result, elements.getInt(element), errors);
      }
    }
    return result;
  }

  /**
   * The overflow error of the first failing step of {@link #sumUInt32}, built on the failure path.
   */
  public static FunctionValueException sumUInt32Failure(ValueAccess list, int row) {
    VectorView elements = list.elements();
    int start = list.start(row);
    int end = start + list.size(row);
    ErrorSink step = new ErrorSink();
    int result = 0;
    for (int element = start; element < end; element++) {
      if (elements.isValid(element)) {
        int value = elements.getInt(element);
        int next = ArithmeticDefinitions.addUInt32(result, value, step);
        if (step.takeFailure()) {
          return ArithmeticDefinitions.addUInt32Failure(result, value);
        }
        result = next;
      }
    }
    throw new IllegalStateException("sumUInt32 reported a failure that does not recur");
  }

  public static int productUInt32(ValueAccess list, int row, ErrorSink errors) {
    VectorView elements = list.elements();
    int start = list.start(row);
    int end = start + list.size(row);
    int result = 1;
    for (int element = start; element < end; element++) {
      if (elements.isValid(element)) {
        result = ArithmeticDefinitions.multiplyUInt32(result, elements.getInt(element), errors);
      }
    }
    return result;
  }

  /**
   * The overflow error of the first failing step of {@link #productUInt32}, built on the failure
   * path.
   */
  public static FunctionValueException productUInt32Failure(ValueAccess list, int row) {
    VectorView elements = list.elements();
    int start = list.start(row);
    int end = start + list.size(row);
    ErrorSink step = new ErrorSink();
    int result = 1;
    for (int element = start; element < end; element++) {
      if (elements.isValid(element)) {
        int value = elements.getInt(element);
        int next = ArithmeticDefinitions.multiplyUInt32(result, value, step);
        if (step.takeFailure()) {
          return ArithmeticDefinitions.multiplyUInt32Failure(result, value);
        }
        result = next;
      }
    }
    throw new IllegalStateException("productUInt32 reported a failure that does not recur");
  }

  public static short sumUInt16(ValueAccess list, int row, ErrorSink errors) {
    VectorView elements = list.elements();
    int start = list.start(row);
    int end = start + list.size(row);
    short result = (short) 0;
    for (int element = start; element < end; element++) {
      if (elements.isValid(element)) {
        result = ArithmeticDefinitions.addUInt16(result, elements.getShort(element), errors);
      }
    }
    return result;
  }

  /**
   * The overflow error of the first failing step of {@link #sumUInt16}, built on the failure path.
   */
  public static FunctionValueException sumUInt16Failure(ValueAccess list, int row) {
    VectorView elements = list.elements();
    int start = list.start(row);
    int end = start + list.size(row);
    ErrorSink step = new ErrorSink();
    short result = (short) 0;
    for (int element = start; element < end; element++) {
      if (elements.isValid(element)) {
        short value = elements.getShort(element);
        short next = ArithmeticDefinitions.addUInt16(result, value, step);
        if (step.takeFailure()) {
          return ArithmeticDefinitions.addUInt16Failure(result, value);
        }
        result = next;
      }
    }
    throw new IllegalStateException("sumUInt16 reported a failure that does not recur");
  }

  public static short productUInt16(ValueAccess list, int row, ErrorSink errors) {
    VectorView elements = list.elements();
    int start = list.start(row);
    int end = start + list.size(row);
    short result = (short) 1;
    for (int element = start; element < end; element++) {
      if (elements.isValid(element)) {
        result = ArithmeticDefinitions.multiplyUInt16(result, elements.getShort(element), errors);
      }
    }
    return result;
  }

  /**
   * The overflow error of the first failing step of {@link #productUInt16}, built on the failure
   * path.
   */
  public static FunctionValueException productUInt16Failure(ValueAccess list, int row) {
    VectorView elements = list.elements();
    int start = list.start(row);
    int end = start + list.size(row);
    ErrorSink step = new ErrorSink();
    short result = (short) 1;
    for (int element = start; element < end; element++) {
      if (elements.isValid(element)) {
        short value = elements.getShort(element);
        short next = ArithmeticDefinitions.multiplyUInt16(result, value, step);
        if (step.takeFailure()) {
          return ArithmeticDefinitions.multiplyUInt16Failure(result, value);
        }
        result = next;
      }
    }
    throw new IllegalStateException("productUInt16 reported a failure that does not recur");
  }

  public static byte sumUInt8(ValueAccess list, int row, ErrorSink errors) {
    VectorView elements = list.elements();
    int start = list.start(row);
    int end = start + list.size(row);
    byte result = (byte) 0;
    for (int element = start; element < end; element++) {
      if (elements.isValid(element)) {
        result = ArithmeticDefinitions.addUInt8(result, elements.getByte(element), errors);
      }
    }
    return result;
  }

  /**
   * The overflow error of the first failing step of {@link #sumUInt8}, built on the failure path.
   */
  public static FunctionValueException sumUInt8Failure(ValueAccess list, int row) {
    VectorView elements = list.elements();
    int start = list.start(row);
    int end = start + list.size(row);
    ErrorSink step = new ErrorSink();
    byte result = (byte) 0;
    for (int element = start; element < end; element++) {
      if (elements.isValid(element)) {
        byte value = elements.getByte(element);
        byte next = ArithmeticDefinitions.addUInt8(result, value, step);
        if (step.takeFailure()) {
          return ArithmeticDefinitions.addUInt8Failure(result, value);
        }
        result = next;
      }
    }
    throw new IllegalStateException("sumUInt8 reported a failure that does not recur");
  }

  public static byte productUInt8(ValueAccess list, int row, ErrorSink errors) {
    VectorView elements = list.elements();
    int start = list.start(row);
    int end = start + list.size(row);
    byte result = (byte) 1;
    for (int element = start; element < end; element++) {
      if (elements.isValid(element)) {
        result = ArithmeticDefinitions.multiplyUInt8(result, elements.getByte(element), errors);
      }
    }
    return result;
  }

  /**
   * The overflow error of the first failing step of {@link #productUInt8}, built on the failure
   * path.
   */
  public static FunctionValueException productUInt8Failure(ValueAccess list, int row) {
    VectorView elements = list.elements();
    int start = list.start(row);
    int end = start + list.size(row);
    ErrorSink step = new ErrorSink();
    byte result = (byte) 1;
    for (int element = start; element < end; element++) {
      if (elements.isValid(element)) {
        byte value = elements.getByte(element);
        byte next = ArithmeticDefinitions.multiplyUInt8(result, value, step);
        if (step.takeFailure()) {
          return ArithmeticDefinitions.multiplyUInt8Failure(result, value);
        }
        result = next;
      }
    }
    throw new IllegalStateException("productUInt8 reported a failure that does not recur");
  }

  public static float sumFloat(ValueAccess list, int row) {
    VectorView elements = list.elements();
    int start = list.start(row);
    int end = start + list.size(row);
    float result = 0.0f;
    for (int element = start; element < end; element++) {
      if (elements.isValid(element)) {
        result = ArithmeticDefinitions.addFloat(result, elements.getFloat(element));
      }
    }
    return result;
  }

  public static float productFloat(ValueAccess list, int row) {
    VectorView elements = list.elements();
    int start = list.start(row);
    int end = start + list.size(row);
    float result = 1.0f;
    for (int element = start; element < end; element++) {
      if (elements.isValid(element)) {
        result = ArithmeticDefinitions.multiplyFloat(result, elements.getFloat(element));
      }
    }
    return result;
  }

  public static double sumDouble(ValueAccess list, int row) {
    VectorView elements = list.elements();
    int start = list.start(row);
    int end = start + list.size(row);
    double result = 0.0;
    for (int element = start; element < end; element++) {
      if (elements.isValid(element)) {
        result = ArithmeticDefinitions.addDouble(result, elements.getDouble(element));
      }
    }
    return result;
  }

  public static double productDouble(ValueAccess list, int row) {
    VectorView elements = list.elements();
    int start = list.start(row);
    int end = start + list.size(row);
    double result = 1.0;
    for (int element = start; element < end; element++) {
      if (elements.isValid(element)) {
        result = ArithmeticDefinitions.multiplyDouble(result, elements.getDouble(element));
      }
    }
    return result;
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
