package io.github.semyonsinchenko.ladybug4j.expression;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.Validity;
import java.lang.foreign.MemorySegment;

/**
 * The word-at-a-time output of a generated kernel's per-row loops, which visit the selected
 * positions in ascending order: each row reports a code (bit 0 valid, bit 1 the Boolean value) and
 * the output collects the bits of one 64-row word in {@code long} fields and stores each word once,
 * when the loop leaves it; the output starts all valid, so validity is stored only for a word with
 * a null. In {@link KernelLoops#RESULT} mode it writes the result's validity and, for a Boolean
 * result, its value bits; in a filter mode it writes the valid {@code true} positions, appended
 * branch-free to an indexed buffer or as bitmask words. Fixed-width values are written by the
 * kernel itself.
 *
 * <p>Lifetime: worker-local, one per function evaluator, reused for every batch; it holds the
 * batch's view and buffers only between {@link #begin} and {@link #finish}.
 */
final class RowOutput {

  private int mode;
  private boolean booleanResult;
  private VectorView out;
  private MemorySegment survivors;
  private long base;
  private int word = -1;
  private long lanes;
  private long valid;
  private long bits;
  private long nulls;
  private int kept;

  /**
   * Begins one batch: a result into {@code out} in {@link KernelLoops#RESULT} mode, or survivors
   * into {@code survivors} in a filter mode.
   */
  void begin(int mode, VectorView out, MemorySegment survivors, boolean booleanResult) {
    this.mode = mode;
    this.out = out;
    this.survivors = survivors;
    this.booleanResult = booleanResult;
    this.base = out == null ? 0 : out.base();
    word = -1;
    lanes = 0;
    valid = 0;
    bits = 0;
    nulls = 0;
    kept = 0;
  }

  /** Records the code of result position {@code position}, the next ascending selected one. */
  void add(int position, int code) {
    if (mode == KernelLoops.INDEXED) {
      survivors.set(NativeLayouts.LE_INT, (long) kept << 2, position);
      kept += code & (code >>> 1) & 1;
      return;
    }
    long bit = base + position;
    int current = (int) (bit >>> 6);
    if (current != word) {
      flush();
      word = current;
    }
    lanes |= 1L << bit;
    valid |= (long) (code & 1) << bit;
    bits |= (long) ((code >>> 1) & 1) << bit;
  }

  /**
   * Records that result position {@code position}, the next ascending null one, is null: a
   * fixed-width result needs nothing for its valid rows, because the output starts all valid.
   */
  void addNull(int position) {
    add(position, 0);
  }

  /**
   * Stores the last word, declares the result's nulls, and returns the indexed survivor count;
   * releases the batch's view and buffers.
   */
  int finish() {
    flush();
    if (mode == KernelLoops.RESULT && nulls != 0) {
      out.declareMayHaveNulls();
    }
    out = null;
    survivors = null;
    word = -1;
    return kept;
  }

  private void flush() {
    if (lanes == 0) {
      return;
    }
    if (mode == KernelLoops.BITMASK) {
      survivors.set(NativeLayouts.LE_LONG, (long) word << 3, valid & bits);
    } else {
      if ((lanes & ~valid) != 0) {
        Validity.storeWord(out.validity(), word, lanes, valid);
        nulls |= lanes & ~valid;
      }
      if (booleanResult) {
        Validity.storeWord(out.data(), word, lanes, bits);
      }
    }
    lanes = 0;
    valid = 0;
    bits = 0;
  }
}
