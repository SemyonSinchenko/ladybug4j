package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;

/** Checked sizing for rebuilt index arrays and governed read scratch. */
final class IndexSizes {

  private IndexSizes() {}

  /**
   * Doubles a rebuild array capacity. Exceeding the Java array limit is a rebuild admission
   * failure, not corruption: the slot discloses a SCAN fallback.
   */
  static int grownCapacity(int current, String what) {
    if (current <= 0) {
      throw new IllegalStateException("cannot grow " + what + " from " + current + " elements");
    }
    if (current > Integer.MAX_VALUE / 2) {
      throw new IndexRebuildDeniedException(
          "cannot grow " + what + " beyond " + current + " elements", null);
    }
    return current * 2;
  }

  static long multiply(long count, long width, String what) {
    if (count < 0 || width < 0) {
      throw new FormatException("negative size for " + what);
    }
    try {
      return Math.multiplyExact(count, width);
    } catch (ArithmeticException overflow) {
      throw new FormatException("size overflow for " + what);
    }
  }
}
