package io.github.semyonsinchenko.ladybug4j.common.vector.internal;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.memory.CopyReason;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import java.lang.foreign.MemorySegment;

/**
 * The explicit compaction path: copies the selected rows of a sparse vector into the dense window
 * {@code [0, selectedCount)} of a target vector, in selection order, and records the copy under
 * {@link CopyReason#COMPACT} with its row count and copied value bytes. Kernels and operators never
 * compact implicitly; a consumer that needs a dense row domain calls this and pays a counted copy.
 *
 * <p>The selection is read once per form, and maximal runs of consecutive selected rows are copied
 * in bulk: fixed-width values and internal-ID components as one segment copy per run, Boolean
 * values and validity as one bit-range copy per run. UTF-8 values are appended per row, growing
 * under the governor like any appending producer. Nothing is allocated per row.
 */
public final class Compaction {

  private Compaction() {}

  /**
   * Resets {@code target} and fills its rows {@code [0, n)} with the values and validity of the
   * {@code n} rows {@code selection} selects in {@code source}, then publishes that window. Returns
   * {@code n}.
   *
   * @throws IllegalArgumentException if the layouts differ, the target is too small, or the
   *     selection reaches past the source's rows
   * @throws IllegalStateException if the target is a slice
   * @throws IllegalArgumentException for nested layouts, whose explicit materialization gathers
   *     whole child trees through the shared nested value operations instead
   */
  public static int compact(
      ValueVector source, SelectionVector selection, ValueVector target, MemoryMetrics metrics) {
    if (source == null || selection == null || target == null || metrics == null) {
      throw new IllegalArgumentException("compaction arguments must be non-null");
    }
    VectorLayout layout = source.layout();
    if (layout.isNested()) {
      throw new IllegalArgumentException(
          "compaction does not copy nested child trees: " + layout.form());
    }
    if (!layout.equals(target.layout())) {
      throw new IllegalArgumentException(
          "compaction target layout " + target.layout() + " differs from source " + layout);
    }
    long selected = selection.selectedCount();
    if (selected > target.capacity()) {
      throw new IllegalArgumentException(
          "compacting " + selected + " rows into a target of capacity " + target.capacity());
    }
    VectorView in = source.view();
    target.resetForReuse();
    VectorView out = target.openWriteView(0, (int) selected);
    int dense = 0;
    long bytes = 0;
    switch (selection.form()) {
      case ALL -> {
        int count = selection.count();
        if (count > 0) {
          bytes += copyRun(in, out, target, selection.start(), dense, count);
          dense += count;
        }
      }
      case INDEXED -> {
        MemorySegment positions = selection.positionsSegment();
        int n = (int) selected;
        int i = 0;
        while (i < n) {
          int runStart = positions.get(NativeLayouts.LE_INT, (long) i << 2);
          int runLength = 1;
          while (i + runLength < n
              && positions.get(NativeLayouts.LE_INT, (long) (i + runLength) << 2)
                  == runStart + runLength) {
            runLength++;
          }
          bytes += copyRun(in, out, target, runStart, dense, runLength);
          dense += runLength;
          i += runLength;
        }
      }
      case BITMASK -> {
        MemorySegment words = selection.bitmaskWords();
        int wordCount = (int) ((selection.domainCount() + 63L) >>> 6);
        int runStart = -1;
        int runLength = 0;
        for (int w = 0; w < wordCount; w++) {
          long word = words.get(NativeLayouts.LE_LONG, (long) w << 3);
          while (word != 0) {
            int row = (w << 6) + Long.numberOfTrailingZeros(word);
            word &= word - 1;
            if (runLength > 0 && row == runStart + runLength) {
              runLength++;
              continue;
            }
            if (runLength > 0) {
              bytes += copyRun(in, out, target, runStart, dense, runLength);
              dense += runLength;
            }
            runStart = row;
            runLength = 1;
          }
        }
        if (runLength > 0) {
          bytes += copyRun(in, out, target, runStart, dense, runLength);
          dense += runLength;
        }
      }
    }
    if (layout.form() == VectorLayout.Form.BOOLEAN) {
      bytes = (dense + 7L) >>> 3;
    }
    target.setBaseAndCount(0, dense);
    metrics.recordCompaction(dense, bytes);
    return dense;
  }

  /**
   * Copies source view rows {@code [from, from + length)} to target rows starting at {@code dense}
   * and returns the copied value bytes; Boolean bytes are counted by the caller.
   */
  private static long copyRun(
      VectorView in, VectorView out, ValueVector target, int from, int dense, int length) {
    if ((long) from + length > in.count()) {
      throw new IllegalArgumentException(
          "selected row "
              + ((long) from + length - 1)
              + " is outside the source's "
              + in.count()
              + " rows");
    }
    long sourceRow = (long) in.base() + from;
    long targetRow = (long) out.base() + dense;
    if (in.layout().nullable() && in.mayHaveNulls()) {
      Validity.copyRange(in.validity(), sourceRow, out.validity(), targetRow, length);
      out.declareMayHaveNulls();
    }
    VectorLayout layout = in.layout();
    return switch (layout.form()) {
      case FIXED_WIDTH -> {
        long width = layout.byteWidth();
        long runBytes = length * width;
        MemorySegment.copy(in.data(), sourceRow * width, out.data(), targetRow * width, runBytes);
        yield runBytes;
      }
      case BOOLEAN -> {
        Validity.copyRange(in.data(), sourceRow, out.data(), targetRow, length);
        yield 0;
      }
      case UTF8 -> {
        long runBytes = 0;
        for (int i = 0; i < length; i++) {
          long start = in.utf8Start(from + i);
          long valueLength = in.utf8End(from + i) - start;
          target.appendUtf8(dense + i, in.data(), start, valueLength);
          runBytes += valueLength;
        }
        yield runBytes;
      }
      case INTERNAL_ID -> {
        long runBytes = (long) length << 3;
        MemorySegment.copy(in.tableIds(), sourceRow << 3, out.tableIds(), targetRow << 3, runBytes);
        MemorySegment.copy(
            in.idOffsets(), sourceRow << 3, out.idOffsets(), targetRow << 3, runBytes);
        yield runBytes << 1;
      }
      case LIST, FIXED_LIST, STRUCT, DENSE_UNION ->
          throw new AssertionError("nested layouts are rejected before compaction");
      case UNSUPPORTED -> throw new AssertionError("unsupported layouts are never constructed");
    };
  }
}
