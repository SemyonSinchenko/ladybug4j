package io.github.semyonsinchenko.ladybug4j.expression;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionWriter;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.Validity;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ErrorSink;
import java.lang.foreign.MemorySegment;

/**
 * Native {@code updateSelectedPos}: keeps the valid {@code true} positions of an evaluated Boolean
 * result. A flat result reports its single truth value and touches no selection; an unflat result
 * refines its chunk's selection through the chunk's {@link SelectionWriter}, which publishes only
 * after the whole batch was written. {@link #filter} does the same for a generated Boolean kernel
 * that writes the survivors in the pass that computes them.
 */
final class Selections {

  private Selections() {}

  static boolean select(ValueVector result, boolean flat, DataChunk chunk, SourceRef source) {
    DataChunkState state = result.state();
    VectorView view = result.view();
    boolean nullable = view.mayHaveNulls();
    MemorySegment values = view.data();
    MemorySegment validity = view.validity();
    long base = view.base();
    SelectionVector selection = state.selection();
    int lastPosition = selection.lastPosition();
    if (flat) {
      if (lastPosition < 0 || lastPosition >= view.count()) {
        throw outsideResult(lastPosition, view);
      }
      return (!nullable || Validity.isValid(validity, base + lastPosition))
          && Validity.isValid(values, base + lastPosition);
    }
    if (chunk.state() != state) {
      throw new IllegalStateException(
          "planner invariant violated: the filter "
              + source.renderedText()
              + " is applied to a chunk that does not own its row domain");
    }
    if (lastPosition >= view.count()) {
      throw outsideResult(lastPosition, view);
    }
    SelectionWriter writer = chunk.selectionWriter();
    int domain = selection.domainCount();
    if (selection.form() == SelectionForm.BITMASK) {
      MemorySegment selectedWords = selection.bitmaskWords();
      MemorySegment survivors = writer.beginBitmask(domain);
      int wordCount = (domain + 63) >>> 6;
      for (int w = 0; w < wordCount; w++) {
        long selected = selectedWords.get(NativeLayouts.LE_LONG, (long) w << 3);
        if (selected == 0) {
          continue;
        }
        long bit = base + ((long) w << 6);
        long valid = nullable ? Validity.loadWord(validity, bit) : -1L;
        survivors.set(
            NativeLayouts.LE_LONG,
            (long) w << 3,
            selected & valid & Validity.loadWord(values, bit));
      }
      writer.publishBitmask();
      return chunk.state().selection().selectedCount() > 0;
    }
    MemorySegment survivors = writer.beginIndexed(domain, (int) selection.selectedCount());
    int kept = 0;
    // Branch-free: every visited position is stored at the next index, which advances only for a
    // survivor; the buffer holds a whole row domain, so the store past the last survivor fits.
    if (selection.form() == SelectionForm.ALL) {
      int end = selection.start() + selection.count();
      for (int position = selection.start(); position < end; position++) {
        survivors.set(NativeLayouts.LE_INT, (long) kept << 2, position);
        kept += passes(nullable, validity, values, base + position) ? 1 : 0;
      }
    } else {
      MemorySegment positions = selection.positionsSegment();
      int count = (int) selection.selectedCount();
      for (int i = 0; i < count; i++) {
        int position = positions.get(NativeLayouts.LE_INT, (long) i << 2);
        survivors.set(NativeLayouts.LE_INT, (long) kept << 2, position);
        kept += passes(nullable, validity, values, base + position) ? 1 : 0;
      }
    }
    writer.publishIndexed(kept);
    return kept > 0;
  }

  /**
   * Runs {@code kernel} as a one-pass filter over the selection of {@code state}, the result row
   * domain, and publishes its survivors as {@code chunk}'s selection. The generated loop writes
   * ascending in-domain positions by construction, so the indexed publication is trusted.
   */
  static boolean filter(
      Kernel kernel,
      Operand[] operands,
      DataChunkState state,
      DataChunk chunk,
      RowOutput rows,
      StructuralContext context,
      SourceRef source,
      ErrorSink errors) {
    if (chunk.state() != state) {
      throw new IllegalStateException(
          "planner invariant violated: the filter "
              + source.renderedText()
              + " is applied to a chunk that does not own its row domain");
    }
    SelectionVector selection = state.selection();
    SelectionWriter writer = chunk.selectionWriter();
    int domain = selection.domainCount();
    if (selection.form() == SelectionForm.BITMASK) {
      MemorySegment survivors = writer.beginBitmask(domain);
      kernel.run(
          operands, selection, null, survivors, KernelLoops.BITMASK, rows, context, source, errors);
      writer.publishBitmask();
      return chunk.state().selection().selectedCount() > 0;
    }
    MemorySegment survivors = writer.beginIndexed(domain, (int) selection.selectedCount());
    int kept =
        kernel.run(
            operands,
            selection,
            null,
            survivors,
            KernelLoops.INDEXED,
            rows,
            context,
            source,
            errors);
    writer.publishTrusted(kept);
    return kept > 0;
  }

  private static IllegalStateException outsideResult(int lastPosition, VectorView view) {
    return new IllegalStateException(
        "the selection reaches row "
            + lastPosition
            + " outside the result's "
            + view.count()
            + " rows");
  }

  private static boolean passes(
      boolean nullable, MemorySegment validity, MemorySegment values, long bit) {
    return (!nullable || Validity.isValid(validity, bit)) && Validity.isValid(values, bit);
  }
}
