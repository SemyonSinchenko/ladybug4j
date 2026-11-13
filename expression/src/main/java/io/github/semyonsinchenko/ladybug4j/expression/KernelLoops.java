package io.github.semyonsinchenko.ladybug4j.expression;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.Validity;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import java.lang.foreign.MemorySegment;

/**
 * The operation-free parts of the generated kernels' dense loops (change 124.9, design D1-D5): the
 * per-batch choice of a dense loop from exact batch facts, the lanes of one 64-row word, and the
 * word-at-a-time stores of a word's results.
 *
 * <p>A dense loop walks the result positions {@code [from, to)} one 64-row word at a time: an outer
 * loop over words, and a counted inner loop over the word's lanes that reads every operand at
 * {@code base + (position << k)} and accumulates Boolean results in a register. It reads every lane
 * of the range, so it runs only when that reads nothing a per-row loop would not: over an {@code
 * ALL} selection when the definition is total or no operand may hold a null, and over a {@code
 * BITMASK} selection only when the definition is total. Words without a selected lane are skipped;
 * the results of unselected lanes are discarded.
 *
 * <p>Lifetime: stateless.
 */
final class KernelLoops {

  /** The result is written into the output vector. */
  static final int RESULT = 0;

  /** The surviving positions are appended to an indexed selection. */
  static final int INDEXED = 1;

  /** The surviving positions are stored as the words of a bitmask selection. */
  static final int BITMASK = 2;

  private KernelLoops() {}

  /**
   * Whether the batch runs a dense loop: the selection form and the definition's totality allow
   * reading every lane of the range, and a result output sits at base zero, so its words are the
   * result positions' words.
   */
  static boolean dense(
      SelectionVector selection, boolean total, boolean mayHaveNulls, VectorView out) {
    if (out != null && out.base() != 0) {
      return false;
    }
    return switch (selection.form()) {
      case ALL -> total || !mayHaveNulls;
      case BITMASK -> total;
      case INDEXED -> false;
    };
  }

  /** The first position of a dense loop over {@code selection}. */
  static int denseFrom(SelectionVector selection) {
    return selection.form() == SelectionForm.ALL ? selection.start() : 0;
  }

  /** The end of a dense loop: one past the last selected position, inside every bound input. */
  static int denseTo(SelectionVector selection) {
    return selection.form() == SelectionForm.ALL
        ? selection.start() + selection.count()
        : selection.lastPosition() + 1;
  }

  /** The selection's words for a {@code BITMASK} selection, else {@code null}. */
  static MemorySegment selectedWords(SelectionVector selection) {
    return selection.form() == SelectionForm.BITMASK ? selection.bitmaskWords() : null;
  }

  /** The lanes {@code [lo, hi)} of one word, as bits {@code lo & 63} to {@code (hi - 1) & 63}. */
  static long lanes(int lo, int hi) {
    return (-1L >>> (64 - (hi - lo))) << lo;
  }

  /** The selected lanes among {@code lanes} of word {@code word}. */
  static long selected(MemorySegment words, int word, long lanes) {
    return words == null ? lanes : lanes & words.get(NativeLayouts.LE_LONG, (long) word << 3);
  }

  /**
   * The 64 bits of a bitmap - validity or Boolean values - for the positions of word {@code word},
   * starting at buffer bit {@code base + 64 * word}, which may be unaligned.
   */
  static long word(MemorySegment bitmap, long base, int word) {
    return Validity.loadWord(bitmap, base + ((long) word << 6));
  }

  /** The validity bits of word {@code word}, or all ones when the operand has no nulls. */
  static long validityWord(MemorySegment validity, long base, boolean mayHaveNulls, int word) {
    return mayHaveNulls ? word(validity, base, word) : -1L;
  }

  /**
   * Stores one word's results: in {@link #RESULT} mode the validity bits of its selected lanes when
   * one is null (the output starts all valid) and its Boolean values when {@code values} is not
   * {@code null}; in a filter mode the selected lanes whose result is a valid {@code true}. Returns
   * the new indexed survivor count.
   */
  static int finishWord(
      int mode,
      int kept,
      int word,
      int lo,
      int hi,
      long selected,
      long bits,
      long valid,
      MemorySegment values,
      MemorySegment validity,
      MemorySegment survivors) {
    switch (mode) {
      case RESULT -> {
        if ((selected & ~valid) != 0) {
          Validity.storeWord(validity, word, selected, valid);
        }
        if (values != null) {
          Validity.storeWord(values, word, selected, bits);
        }
        return kept;
      }
      case BITMASK -> {
        survivors.set(NativeLayouts.LE_LONG, (long) word << 3, bits & valid & selected);
        return kept;
      }
      default -> {
        return appendPositions(survivors, kept, bits & valid & selected, lo, hi);
      }
    }
  }

  /**
   * Appends the positions {@code p} in {@code [lo, hi)} whose bit {@code p & 63} is set,
   * branch-free: every position is stored at the next index and the index advances by the bit. The
   * buffer holds a row domain of positions, so the store one past the last survivor stays inside
   * it.
   */
  static int appendPositions(MemorySegment survivors, int kept, long bits, int lo, int hi) {
    int index = kept;
    for (int position = lo; position < hi; position++) {
      survivors.set(NativeLayouts.LE_INT, (long) index << 2, position);
      index += (int) ((bits >>> position) & 1L);
    }
    return index;
  }
}
