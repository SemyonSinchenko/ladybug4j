package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;

/** Checked sizing for rebuilt index arrays. */
final class IndexSizes {

  private IndexSizes() {}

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
