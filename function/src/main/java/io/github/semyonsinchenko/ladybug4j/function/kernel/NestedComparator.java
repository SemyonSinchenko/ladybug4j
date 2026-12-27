package io.github.semyonsinchenko.ladybug4j.function.kernel;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyShape;
import io.github.semyonsinchenko.ladybug4j.function.row.NestedValues;

/**
 * Borrowed nested equality and ordering for structural kernels: the shared {@link NestedValues}
 * semantics over one complete, admitted shape, resolved once at evaluator setup. Whole-value
 * comparisons read two operands of the shape; element searches compare a list's element with a
 * value of the element shape. Leaf semantics are the {@code *Definitions} kernels that {@code
 * NestedValues} composes, so no comparison exists twice.
 *
 * <p>Native {@code Equals} over two structs or unions also requires equal field names, while {@code
 * GreaterThan} compares values only. When the compared operand types differ only in their own field
 * or member names ({@link #namesDiffer}), {@link #nativeEqual} is therefore false for every pair of
 * values, and the right operand is read under the left operand's shape.
 *
 * <p>Over a {@code LIST} shape it also compares, tests and hashes single elements of lists of that
 * shape, for the list functions that order, deduplicate or search a list's own elements, and lends
 * them reusable primitive scratch, grown geometrically and accounted under the governor.
 *
 * <p>Lifetime: worker-local ({@code WORKER_LOCAL}): one comparator per evaluator, closed with it.
 * It retains no view beyond a call. Not thread-safe.
 */
public final class NestedComparator implements AutoCloseable {

  private final KeyShape shape;
  private final NestedValues values;
  private final boolean namesDiffer;
  private final MemoryGovernor governor;
  private int[] rows = new int[0];
  private int[] merge = new int[0];
  private int[] table = new int[0];
  private long[] hashes = new long[0];
  private long[] otherHashes = new long[0];
  private long accountedBytes;

  /** Comparisons over values of {@code shape}, a nested shape. */
  public NestedComparator(KeyShape shape, MemoryGovernor governor) {
    this(shape, false, governor);
  }

  /**
   * Comparisons over values of {@code shape}; {@code namesDiffer} when the right operand's type
   * differs from {@code shape}'s only in its own field or member names.
   */
  public NestedComparator(KeyShape shape, boolean namesDiffer, MemoryGovernor governor) {
    this.shape = shape;
    this.values = new NestedValues(shape, governor);
    this.namesDiffer = namesDiffer;
    this.governor = governor;
  }

  /** Whether the compared operand types differ in their own field or member names. */
  public boolean namesDiffer() {
    return namesDiffer;
  }

  /**
   * Native {@code Equals} of two struct or union values: equal values under equal field names, so
   * always false when the operand types' names differ.
   */
  public boolean nativeEqual(ValueAccess left, int leftRow, ValueAccess right, int rightRow) {
    return !namesDiffer && equal(left, leftRow, right, rightRow);
  }

  /** The compared shape. */
  public KeyShape shape() {
    return shape;
  }

  /**
   * Native nested equality of {@code left} row {@code leftRow} and {@code right} row {@code
   * rightRow}.
   */
  public boolean equal(ValueAccess left, int leftRow, ValueAccess right, int rightRow) {
    return values.equalAt(shape, left.view(), leftRow, shape, right.view(), rightRow);
  }

  /** Native lexicographic comparison of two values; negative, zero, or positive. */
  public int compare(ValueAccess left, int leftRow, ValueAccess right, int rightRow) {
    return values.compareAt(shape, left.view(), leftRow, shape, right.view(), rightRow);
  }

  /** Whether row {@code row} of {@code view}, a view of the shape, equals {@code value}'s row. */
  public boolean equalAt(
      io.github.semyonsinchenko.ladybug4j.common.vector.VectorView view,
      int row,
      ValueAccess value,
      int valueRow) {
    return values.equalAt(shape, view, row, shape, value.view(), valueRow);
  }

  /** Whether {@code list}'s element row {@code element} equals {@code value}'s row {@code row}. */
  public boolean elementEquals(ValueAccess list, int element, ValueAccess value, int row) {
    return values.equalAt(shape, list.elements(), element, shape, value.view(), row);
  }

  /** Native order of element rows {@code left} and {@code right} of {@code elements}. */
  public int compareElements(VectorView elements, int left, int right) {
    return values.compareElementsAt(elements, left, elements, right);
  }

  /** Native equality of an element row of {@code leftElements} and one of {@code rightElements}. */
  public boolean equalElements(
      VectorView leftElements, int left, VectorView rightElements, int right) {
    return values.equalElementsAt(leftElements, left, rightElements, right);
  }

  /** The native hashes of element rows {@code rows[0..count)} into {@code out[0..count)}. */
  public void hashElements(VectorView elements, int[] rows, int count, long[] out) {
    values.hashElements(elements, rows, count, out);
  }

  /** Element-row scratch of at least {@code count} entries, valid until the next call. */
  public int[] rowScratch(int count) {
    if (rows.length < count) {
      rows = new int[grow(rows.length, count, Integer.BYTES)];
    }
    return rows;
  }

  /** A second element-row scratch, for a merge pass beside {@link #rowScratch}. */
  public int[] mergeScratch(int count) {
    if (merge.length < count) {
      merge = new int[grow(merge.length, count, Integer.BYTES)];
    }
    return merge;
  }

  /** Hash-table slot scratch of at least {@code count} entries. */
  public int[] tableScratch(int count) {
    if (table.length < count) {
      table = new int[grow(table.length, count, Integer.BYTES)];
    }
    return table;
  }

  /** Element-hash scratch of at least {@code count} entries. */
  public long[] hashScratch(int count) {
    if (hashes.length < count) {
      hashes = new long[grow(hashes.length, count, Long.BYTES)];
    }
    return hashes;
  }

  /** A second element-hash scratch, for the probing list beside {@link #hashScratch}. */
  public long[] otherHashScratch(int count) {
    if (otherHashes.length < count) {
      otherHashes = new long[grow(otherHashes.length, count, Long.BYTES)];
    }
    return otherHashes;
  }

  /** The grown length for {@code count} entries, its added bytes reserved under the governor. */
  private int grow(int length, int count, int entryBytes) {
    int size = Math.max(count, (int) Math.min(Integer.MAX_VALUE - 8L, 2L * length));
    long delta = ((long) size - length) * entryBytes;
    governor.reserve(delta);
    governor.commitReservation(delta);
    accountedBytes += delta;
    return size;
  }

  @Override
  public void close() {
    values.close();
    if (accountedBytes > 0) {
      governor.releaseAllocation(accountedBytes);
      accountedBytes = 0;
    }
    rows = merge = table = new int[0];
    hashes = otherHashes = new long[0];
  }
}
