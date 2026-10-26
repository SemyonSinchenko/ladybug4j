package io.github.semyonsinchenko.ladybug4j.expression;

import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.Validity;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;

/**
 * The native three-valued {@code AND} through {@link BooleanAlgebra}. Both children were evaluated
 * eagerly before this kernel runs. A contiguous selection over two unflat inputs is combined 64
 * lanes at a time between unaligned edges; every other case is combined per position with the same
 * word functions on single lanes.
 */
final class BooleanKernels implements Kernel {

  private static final ValueLayout.OfInt INT_LE =
      ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
  private static final ValueLayout.OfLong LONG_LE =
      ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

  @Override
  public void execute(
      Operand[] operands, SelectionVector selection, VectorView out, SourceRef source) {
    Operand left = operands[0];
    Operand right = operands[1];
    switch (selection.form()) {
      case ALL -> {
        int start = selection.start();
        int end = start + selection.count();
        if (!left.flat && !right.flat && (out.base() & 63) == 0) {
          andWords(left, right, start, end, out);
        } else {
          for (int position = start; position < end; position++) {
            andAt(position, left, right, out);
          }
        }
      }
      case INDEXED -> {
        MemorySegment positions = selection.positionsSegment();
        int count = (int) selection.selectedCount();
        for (int i = 0; i < count; i++) {
          andAt(positions.get(INT_LE, (long) i << 2), left, right, out);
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
            andAt(position, left, right, out);
          }
        }
      }
    }
  }

  /** Positions {@code [start, end)} of two unflat inputs; whole output words at once. */
  static void andWords(Operand left, Operand right, int start, int end, VectorView out) {
    int position = start;
    for (; position < end && (position & 63) != 0; position++) {
      andAt(position, left, right, out);
    }
    MemorySegment values = out.data();
    MemorySegment validity = out.validity();
    for (; position + 64 <= end; position += 64) {
      long leftValues = Validity.loadWord(left.data, (long) left.base + position);
      long rightValues = Validity.loadWord(right.data, (long) right.base + position);
      long leftValid =
          left.mayHaveNulls ? Validity.loadWord(left.validity, (long) left.base + position) : -1L;
      long rightValid =
          right.mayHaveNulls
              ? Validity.loadWord(right.validity, (long) right.base + position)
              : -1L;
      long valid = BooleanAlgebra.andValidity(leftValues, leftValid, rightValues, rightValid);
      long byteOffset = ((long) out.base() + position) >>> 3;
      values.set(LONG_LE, byteOffset, BooleanAlgebra.andValues(leftValues, rightValues));
      validity.set(LONG_LE, byteOffset, valid);
      if (valid != -1L) {
        out.declareMayHaveNulls();
      }
    }
    for (; position < end; position++) {
      andAt(position, left, right, out);
    }
  }

  static void andAt(int position, Operand left, Operand right, VectorView out) {
    int l = left.row(position);
    int r = right.row(position);
    long leftValue = Validity.isValid(left.data, (long) left.base + l) ? 1 : 0;
    long rightValue = Validity.isValid(right.data, (long) right.base + r) ? 1 : 0;
    long leftValid = left.isNull(l) ? 0 : 1;
    long rightValid = right.isNull(r) ? 0 : 1;
    out.setBoolean(position, (BooleanAlgebra.andValues(leftValue, rightValue) & 1) != 0);
    if ((BooleanAlgebra.andValidity(leftValue, leftValid, rightValue, rightValid) & 1) == 0) {
      out.setNull(position);
    }
  }
}
