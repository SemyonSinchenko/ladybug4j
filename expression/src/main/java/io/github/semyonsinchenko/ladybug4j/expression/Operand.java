package io.github.semyonsinchenko.ladybug4j.expression;

import io.github.semyonsinchenko.ladybug4j.common.vector.Validity;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ValueAccess;
import java.lang.foreign.MemorySegment;

/**
 * One kernel input for the current batch: the child's result view, the row a flat child is read at,
 * and the hoisted null state. A function evaluator owns one operand per child and rebinds it once
 * per batch, so kernels read no ownership or flatness state per row.
 *
 * <p>Lifetime: worker-local, reused for every batch; the view it holds is valid for one batch.
 */
final class Operand {

  final ExpressionEvaluator child;
  final boolean flat;

  /** The structural access of a structural kernel's operand, rebound per batch; else null. */
  final ValueAccess access;

  VectorView view;
  MemorySegment data;
  MemorySegment validity;
  int base;
  boolean mayHaveNulls;

  /**
   * The input row of result position {@code p} is {@code (p & rowMask) | fixedRow}: an unflat child
   * has mask {@code -1} and fixed row 0, a flat child mask 0 and its single selected row. The
   * mapping is branch-free, so per-row code does not test flatness.
   */
  int rowMask;

  int fixedRow;

  Operand(ExpressionEvaluator child, ValueAccess access) {
    this.child = child;
    this.flat = child.isResultFlat();
    this.access = access;
  }

  /**
   * Takes the child's result view for this batch and checks that every row the batch reads lies
   * inside it: the flat row, or every result position up to {@code lastPosition}, the last position
   * of the result domain's selection.
   */
  void bind(int lastPosition) {
    ValueVector vector = child.resultVector();
    view = vector.view();
    data = view.data();
    validity = view.validity();
    base = view.base();
    mayHaveNulls = view.mayHaveNulls();
    int lastRow;
    if (flat) {
      fixedRow = vector.state().selection().lastPosition();
      if (fixedRow < 0) {
        throw new IllegalStateException("a flat input selects no row");
      }
      rowMask = 0;
      lastRow = fixedRow;
    } else {
      fixedRow = 0;
      rowMask = -1;
      lastRow = lastPosition;
    }
    if (lastRow >= view.count()) {
      throw new IllegalStateException(
          "row " + lastRow + " is outside the input's " + view.count() + " rows");
    }
    if (access != null) {
      access.bind(view);
    }
  }

  /** The input row read for result position {@code position}. */
  int row(int position) {
    return (position & rowMask) | fixedRow;
  }

  boolean isNull(int row) {
    return mayHaveNulls && !Validity.isValid(validity, (long) base + row);
  }

  /**
   * The start of a UTF-8 value inside {@link #data}, checked against its end, the region, and the
   * {@code int} length range.
   */
  long utf8Start(int row) {
    long start = view.utf8Start(row);
    long end = view.utf8End(row);
    if (start > end || end > data.byteSize() || end - start > Integer.MAX_VALUE) {
      throw new IllegalStateException(
          "UTF-8 offsets ["
              + start
              + ", "
              + end
              + ") of row "
              + row
              + " leave the "
              + data.byteSize()
              + "-byte data region");
    }
    return start;
  }

  /** The length of a UTF-8 value whose start {@link #utf8Start} has checked. */
  int utf8Length(int row, long start) {
    return (int) (view.utf8End(row) - start);
  }
}
