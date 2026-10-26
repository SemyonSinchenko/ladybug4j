package io.github.semyonsinchenko.ladybug4j.expression;

import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;

/**
 * Native {@code IS_NOT_NULL} over any input type: never null, {@code false} exactly where the input
 * is null. Only the input's validity is read.
 */
final class NullKernels implements Kernel {

  private static final ValueLayout.OfInt INT_LE =
      ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
  private static final ValueLayout.OfLong LONG_LE =
      ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

  @Override
  public void execute(
      Operand[] operands, SelectionVector selection, VectorView out, SourceRef source) {
    Operand input = operands[0];
    switch (selection.form()) {
      case ALL -> {
        int end = selection.start() + selection.count();
        for (int position = selection.start(); position < end; position++) {
          out.setBoolean(position, !input.isNull(input.row(position)));
        }
      }
      case INDEXED -> {
        MemorySegment positions = selection.positionsSegment();
        int count = (int) selection.selectedCount();
        for (int i = 0; i < count; i++) {
          int position = positions.get(INT_LE, (long) i << 2);
          out.setBoolean(position, !input.isNull(input.row(position)));
        }
      }
      case BITMASK -> {
        MemorySegment words = selection.bitmaskWords();
        int wordCount = (int) ((selection.domainCount() + 63L) >>> 6);
        for (int w = 0; w < wordCount; w++) {
          long word = words.get(LONG_LE, (long) w << 3);
          while (word != 0) {
            int position = (w << 6) + Long.numberOfTrailingZeros(word);
            word &= word - 1;
            out.setBoolean(position, !input.isNull(input.row(position)));
          }
        }
      }
    }
  }
}
