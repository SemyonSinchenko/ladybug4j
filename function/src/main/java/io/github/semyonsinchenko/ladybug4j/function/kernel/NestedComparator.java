package io.github.semyonsinchenko.ladybug4j.function.kernel;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyShape;
import io.github.semyonsinchenko.ladybug4j.function.row.NestedValues;

/**
 * Borrowed nested equality and ordering for structural kernels: the shared {@link NestedValues}
 * semantics over one complete, admitted shape, resolved once at evaluator setup. Whole-value
 * comparisons read two operands of the shape; element searches compare a list's element with a
 * value of the element shape. Leaf semantics are the {@code *Definitions} kernels that {@code
 * NestedValues} composes, so no comparison exists twice.
 *
 * <p>Lifetime: worker-local ({@code WORKER_LOCAL}): one comparator per evaluator, closed with it.
 * It retains no view beyond a call. Not thread-safe.
 */
public final class NestedComparator implements AutoCloseable {

  private final KeyShape shape;
  private final NestedValues values;

  /** Comparisons over values of {@code shape}, a nested shape. */
  public NestedComparator(KeyShape shape, MemoryGovernor governor) {
    this.shape = shape;
    this.values = new NestedValues(shape, governor);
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

  /** Whether {@code list}'s element row {@code element} equals {@code value}'s row {@code row}. */
  public boolean elementEquals(ValueAccess list, int element, ValueAccess value, int row) {
    return values.equalAt(shape, list.elements(), element, shape, value.view(), row);
  }

  @Override
  public void close() {
    values.close();
  }
}
