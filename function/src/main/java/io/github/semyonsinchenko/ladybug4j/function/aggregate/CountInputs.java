package io.github.semyonsinchenko.ladybug4j.function.aggregate;

import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.Validity;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;

/**
 * Native {@code COUNT_STAR} and {@code COUNT} batch inputs of Ladybug {@code v0.21.1}: {@code
 * COUNT(*)} adds the multiplicity per selected row, and {@code COUNT(x)} adds the multiplicity per
 * selected row where {@code x} is valid. The caller supplies the multiplicity - for a sink, the
 * selected counts of the other unflat domains times the result-set multiplicity - so a flat counted
 * vector inside a factorized tuple needs no flattening. The aggregate state stays with the caller.
 *
 * <p>The product is checked once per batch and never wraps.
 *
 * <p>Lifetime: stateless utility.
 */
public final class CountInputs {

  private static final ValueLayout.OfInt INT_LE =
      ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
  private static final ValueLayout.OfLong LONG_LE =
      ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

  private CountInputs() {}

  /**
   * {@code COUNT(*)} of one batch: the selected row count times {@code multiplicity}.
   *
   * @throws IllegalArgumentException for a negative multiplicity
   * @throws ArithmeticException if the count exceeds the signed 64-bit range
   */
  public static long countStar(SelectionVector selection, long multiplicity) {
    return times(selection.selectedCount(), multiplicity);
  }

  /**
   * {@code COUNT(x)} of one batch: the number of selected rows where {@code vector} is valid, times
   * {@code multiplicity}. A vector without nulls counts every selected row without reading its
   * validity.
   *
   * @throws IllegalArgumentException for a negative multiplicity or a selection reaching past the
   *     vector's rows
   * @throws ArithmeticException if the count exceeds the signed 64-bit range
   */
  public static long countValid(ValueVector vector, SelectionVector selection, long multiplicity) {
    VectorView view = vector.view();
    if (selection.lastPosition() >= view.count()) {
      throw new IllegalArgumentException(
          "selection reaches row "
              + selection.lastPosition()
              + " past the vector's "
              + view.count()
              + " rows");
    }
    long valid =
        view.mayHaveNulls()
            ? countValidSelected(view.validity(), view.base(), selection)
            : selection.selectedCount();
    return times(valid, multiplicity);
  }

  private static long countValidSelected(
      MemorySegment validity, int base, SelectionVector selection) {
    switch (selection.form()) {
      case ALL -> {
        long from = (long) base + selection.start();
        return Validity.countSetBits(validity, from, from + selection.count());
      }
      case INDEXED -> {
        MemorySegment positions = selection.positionsSegment();
        int count = (int) selection.selectedCount();
        long valid = 0;
        for (int i = 0; i < count; i++) {
          int row = positions.get(INT_LE, (long) i << 2);
          valid += Validity.isValid(validity, (long) base + row) ? 1 : 0;
        }
        return valid;
      }
      case BITMASK -> {
        MemorySegment words = selection.bitmaskWords();
        int wordCount = (int) ((selection.domainCount() + 63L) >>> 6);
        long valid = 0;
        for (int w = 0; w < wordCount; w++) {
          long selected = words.get(LONG_LE, (long) w << 3);
          if (selected != 0) {
            valid += Long.bitCount(selected & Validity.loadWord(validity, base + ((long) w << 6)));
          }
        }
        return valid;
      }
    }
    throw new AssertionError("unreachable selection form");
  }

  private static long times(long rows, long multiplicity) {
    if (multiplicity < 0) {
      throw new IllegalArgumentException("negative multiplicity " + multiplicity);
    }
    try {
      return Math.multiplyExact(rows, multiplicity);
    } catch (ArithmeticException overflow) {
      throw new ArithmeticException(
          "count overflow: " + rows + " rows times multiplicity " + multiplicity);
    }
  }
}
