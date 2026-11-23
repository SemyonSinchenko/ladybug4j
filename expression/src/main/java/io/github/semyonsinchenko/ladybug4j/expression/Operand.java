package io.github.semyonsinchenko.ladybug4j.expression;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.vector.Validity;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ValueAccess;
import java.lang.foreign.MemorySegment;

/**
 * One kernel input for the current batch: the child's result view, the row a flat child is read at,
 * and the hoisted null state. A function evaluator owns one operand per child and rebinds it once
 * per batch; a generated kernel reads these facts once per batch, chooses its loop from them, and
 * passes the segments, bases, and flat values into the loop as final locals (change 135.18: every
 * loop, the per-row loops included, reads operands only through those locals).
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

  /** UTF-8 offsets of a string operand; empty for other layouts. */
  MemorySegment offsets;

  /** The table-ID and offset components of an internal-ID operand; empty for other layouts. */
  MemorySegment tableIds;

  MemorySegment idOffsets;

  int base;
  boolean mayHaveNulls;

  /** The single selected row of a flat child; zero for an unflat child. */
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
    offsets = view.offsets();
    tableIds = view.tableIds();
    idOffsets = view.idOffsets();
    base = view.base();
    mayHaveNulls = view.mayHaveNulls();
    int lastRow;
    if (flat) {
      fixedRow = vector.state().selection().lastPosition();
      if (fixedRow < 0) {
        throw new IllegalStateException("a flat input selects no row");
      }
      lastRow = fixedRow;
    } else {
      fixedRow = 0;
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

  boolean isNull(int row) {
    return mayHaveNulls && !Validity.isValid(validity, (long) base + row);
  }

  /**
   * The UTF-8 range of view row {@code row}, buffer row {@code base + row}, of a string operand,
   * packed as its start in the low 32 bits and its length in the high 32 bits, so a per-row loop
   * reads both offsets once per value. The range is checked against the data region and the {@code
   * int} length range per value: the view checks only the window's first and terminal offsets, and
   * interior offsets are monotonic only as long as nobody writes the offsets segment directly,
   * which some producers do (change 135.18).
   */
  static long utf8Range(MemorySegment data, MemorySegment offsets, long base, int row) {
    long index = base + row;
    long start = offsets.get(NativeLayouts.LE_INT, index << 2) & 0xFFFFFFFFL;
    long end = offsets.get(NativeLayouts.LE_INT, (index + 1) << 2) & 0xFFFFFFFFL;
    if (start > end || end > data.byteSize() || end - start > Integer.MAX_VALUE) {
      throw outsideData(start, end, row, data.byteSize());
    }
    return start | ((end - start) << 32);
  }

  private static IllegalStateException outsideData(long start, long end, int row, long dataBytes) {
    return new IllegalStateException(
        "UTF-8 offsets ["
            + start
            + ", "
            + end
            + ") of row "
            + row
            + " leave the "
            + dataBytes
            + "-byte data region");
  }
}
