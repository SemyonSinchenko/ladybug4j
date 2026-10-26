package io.github.semyonsinchenko.ladybug4j.expression;

import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionWriter;
import io.github.semyonsinchenko.ladybug4j.common.vector.Validity;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;

/**
 * Native {@code updateSelectedPos}: keeps the valid {@code true} positions of an evaluated Boolean
 * result. A flat result reports its single truth value and touches no selection; an unflat result
 * refines its chunk's selection through the chunk's {@link SelectionWriter}, which publishes only
 * after the whole batch was written.
 */
final class Selections {

  private static final ValueLayout.OfInt INT_LE =
      ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
  private static final ValueLayout.OfLong LONG_LE =
      ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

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
        long selected = selectedWords.get(LONG_LE, (long) w << 3);
        if (selected == 0) {
          continue;
        }
        long bit = base + ((long) w << 6);
        long valid = nullable ? Validity.loadWord(validity, bit) : -1L;
        survivors.set(LONG_LE, (long) w << 3, selected & valid & Validity.loadWord(values, bit));
      }
      writer.publishBitmask();
      return chunk.state().selection().selectedCount() > 0;
    }
    MemorySegment survivors = writer.beginIndexed(domain, (int) selection.selectedCount());
    int kept = 0;
    if (selection.form() == SelectionForm.ALL) {
      int end = selection.start() + selection.count();
      for (int position = selection.start(); position < end; position++) {
        if (passes(nullable, validity, values, base + position)) {
          survivors.set(INT_LE, (long) kept++ << 2, position);
        }
      }
    } else {
      MemorySegment positions = selection.positionsSegment();
      int count = (int) selection.selectedCount();
      for (int i = 0; i < count; i++) {
        int position = positions.get(INT_LE, (long) i << 2);
        if (passes(nullable, validity, values, base + position)) {
          survivors.set(INT_LE, (long) kept++ << 2, position);
        }
      }
    }
    writer.publishIndexed(kept);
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
