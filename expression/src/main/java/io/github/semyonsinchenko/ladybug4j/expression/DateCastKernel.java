package io.github.semyonsinchenko.ladybug4j.expression;

import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.scalar.DateParser;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionConversionException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;

/**
 * Native string-to-date conversion ({@code Date::fromCString}) through {@link
 * DateParser#parse(MemorySegment, long, int)}. Selected positions are visited in ascending order
 * for every selection form; a null input gives a null result and raises nothing, and the first
 * unparsable value aborts the batch with its native message and position.
 */
final class DateCastKernel implements Kernel {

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
          castAt(position, input, out, source);
        }
      }
      case INDEXED -> {
        MemorySegment positions = selection.positionsSegment();
        int count = (int) selection.selectedCount();
        for (int i = 0; i < count; i++) {
          castAt(positions.get(INT_LE, (long) i << 2), input, out, source);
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
            castAt(position, input, out, source);
          }
        }
      }
    }
  }

  private static void castAt(int position, Operand input, VectorView out, SourceRef source) {
    int row = input.row(position);
    if (input.isNull(row)) {
      out.setNull(position);
      return;
    }
    long start = input.utf8Start(row);
    try {
      out.setInt(position, DateParser.parse(input.data, start, input.utf8Length(row, start)));
    } catch (FunctionConversionException failure) {
      throw new ExpressionEvaluationException(source, position, failure);
    }
  }
}
