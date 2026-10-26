package io.github.semyonsinchenko.ladybug4j.common.vector;

import io.github.semyonsinchenko.ladybug4j.common.memory.CopyReason;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import java.lang.foreign.MemorySegment;

/**
 * The explicit compaction path: copies the selected rows of a sparse vector into the dense window
 * {@code [0, selectedCount)} of a target vector, in selection order, and records the copy under
 * {@link CopyReason#COMPACT} with its row count and copied value bytes. Kernels and operators never
 * compact implicitly; a consumer that needs a dense row domain calls this and pays a counted copy.
 *
 * <p>A cold, per-row path: it uses the checked accessors and allocates nothing data-sized on the
 * heap. UTF-8 targets grow under the governor like any appending producer.
 */
public final class Compaction {

  private Compaction() {}

  /**
   * Resets {@code target} and fills its rows {@code [0, n)} with the values and validity of the
   * {@code n} rows {@code selection} selects in {@code source}, then publishes that window. Returns
   * {@code n}.
   *
   * @throws IllegalArgumentException if the layouts differ, the target is a slice or too small, or
   *     the selection reaches past the source's rows
   */
  public static int compact(
      ValueVector source, SelectionVector selection, ValueVector target, MemoryMetrics metrics) {
    if (source == null || selection == null || target == null || metrics == null) {
      throw new IllegalArgumentException("compaction arguments must be non-null");
    }
    VectorLayout layout = source.layout();
    if (!layout.equals(target.layout())) {
      throw new IllegalArgumentException(
          "compaction target layout " + target.layout() + " differs from source " + layout);
    }
    long selected = selection.selectedCount();
    if (selected > target.capacity()) {
      throw new IllegalArgumentException(
          "compacting " + selected + " rows into a target of capacity " + target.capacity());
    }
    VectorView view = source.view();
    target.resetForReuse();
    SelectionCursor cursor = new SelectionCursor();
    cursor.reset(selection);
    int dense = 0;
    long bytes = 0;
    for (int row = cursor.next(); row >= 0; row = cursor.next()) {
      if (row >= view.count()) {
        throw new IllegalArgumentException(
            "selected row " + row + " is outside the source's " + view.count() + " rows");
      }
      bytes += copyRow(source, view, row, target, dense);
      if (!view.isValid(row)) {
        target.setNull(dense);
      }
      dense++;
    }
    if (layout.form() == VectorLayout.Form.BOOLEAN) {
      bytes = (dense + 7L) >>> 3;
    }
    target.setBaseAndCount(0, dense);
    metrics.recordCompaction(dense, bytes);
    return dense;
  }

  private static long copyRow(
      ValueVector source, VectorView view, int row, ValueVector target, int dense) {
    VectorLayout layout = view.layout();
    return switch (layout.form()) {
      case FIXED_WIDTH -> {
        int width = layout.byteWidth();
        MemorySegment.copy(
            view.data(),
            ((long) view.base() + row) * width,
            target.dataSnapshot(),
            (long) dense * width,
            width);
        yield width;
      }
      case BOOLEAN -> {
        // Bit-packed values: counted once per dense byte after the loop.
        target.setBoolean(dense, view.getBoolean(row));
        yield 0;
      }
      case UTF8 -> {
        long start = view.utf8Start(row);
        long length = view.utf8End(row) - start;
        target.appendUtf8(dense, view.data(), start, length);
        yield length;
      }
      case INTERNAL_ID -> {
        ValueVector.copyIds(source, row, target, dense, 1);
        yield 16;
      }
      case UNSUPPORTED -> throw new AssertionError("unsupported layouts are never constructed");
    };
  }
}
