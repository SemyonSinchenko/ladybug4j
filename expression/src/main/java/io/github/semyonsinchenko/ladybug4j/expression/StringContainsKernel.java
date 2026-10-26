package io.github.semyonsinchenko.ladybug4j.expression;

import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.string.StringKernels;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;

/**
 * Native {@code CONTAINS} through the stage-08 scalar segment kernel {@link
 * StringKernels#contains(MemorySegment, long, int, MemorySegment, long, int,
 * io.github.semyonsinchenko.ladybug4j.function.string.StringKernelMetrics)}: an empty needle or a
 * needle longer than the value is not contained, and a null argument gives a null result. No Vector
 * API path is used, so this kernel stays the oracle of the SIMD string kernels.
 */
final class StringContainsKernel implements Kernel {

  private static final ValueLayout.OfInt INT_LE =
      ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
  private static final ValueLayout.OfLong LONG_LE =
      ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

  @Override
  public void execute(
      Operand[] operands, SelectionVector selection, VectorView out, SourceRef source) {
    Operand haystack = operands[0];
    Operand needle = operands[1];
    switch (selection.form()) {
      case ALL -> {
        int end = selection.start() + selection.count();
        for (int position = selection.start(); position < end; position++) {
          containsAt(position, haystack, needle, out);
        }
      }
      case INDEXED -> {
        MemorySegment positions = selection.positionsSegment();
        int count = (int) selection.selectedCount();
        for (int i = 0; i < count; i++) {
          containsAt(positions.get(INT_LE, (long) i << 2), haystack, needle, out);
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
            containsAt(position, haystack, needle, out);
          }
        }
      }
    }
  }

  private static void containsAt(int position, Operand haystack, Operand needle, VectorView out) {
    int h = haystack.row(position);
    int n = needle.row(position);
    if (haystack.isNull(h) || needle.isNull(n)) {
      out.setNull(position);
      return;
    }
    long haystackStart = haystack.utf8Start(h);
    long needleStart = needle.utf8Start(n);
    out.setBoolean(
        position,
        StringKernels.contains(
            haystack.data,
            haystackStart,
            haystack.utf8Length(h, haystackStart),
            needle.data,
            needleStart,
            needle.utf8Length(n, needleStart),
            null));
  }
}
