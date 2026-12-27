package io.github.semyonsinchenko.ladybug4j.function.row;

import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.Validity;
import java.lang.foreign.MemorySegment;

/**
 * The validity half of a row-buffer copy: Arrow polarity, one bit per row. The value-form owners
 * call it after copying their values, so the null handling of every form is written once.
 *
 * <p>Lifetime: stateless utility.
 */
final class RowValidity {

  private RowValidity() {}

  /**
   * Copies the validity of rows {@code [start, start + count)} into {@code out} rows {@code [0,
   * count)}.
   */
  static void copyRange(MemorySegment validity, long start, int count, VectorView out) {
    if (!out.layout().nullable()) {
      return;
    }
    out.fillAllValid();
    for (int i = 0; i < count; i++) {
      if (!Validity.isValid(validity, start + i)) {
        out.setNull(i);
      }
    }
  }

  /**
   * Copies the validity of {@code rows[from..from + count)} into {@code out} rows {@code [0,
   * count)}.
   */
  static void copyGather(MemorySegment validity, long[] rows, int from, int count, VectorView out) {
    if (!out.layout().nullable()) {
      return;
    }
    out.fillAllValid();
    for (int i = 0; i < count; i++) {
      if (!Validity.isValid(validity, rows[from + i])) {
        out.setNull(i);
      }
    }
  }
}
