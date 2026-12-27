package io.github.semyonsinchenko.ladybug4j.expression;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.Validity;
import java.lang.foreign.MemorySegment;

/**
 * The operation-free parts of the generated kernels' dense loops: the per-batch choice of a dense
 * loop from exact batch facts, the lanes of one 64-row word, and the word-at-a-time stores of a
 * word's results.
 *
 * <p>A dense loop walks the result positions {@code [from, to)} one 64-row word at a time: an outer
 * loop over words, and a counted inner loop over the word's lanes that reads every operand at
 * {@code base + (position << k)} and accumulates Boolean results in a register. It reads every lane
 * of the range, so it runs over unselected and null lanes only when evaluating them is harmless:
 * the definition is total, or it is throw-free and the loop checks its error sink once per word and
 * re-runs a word that recorded a failure over its selected valid lanes, raising exactly the per-row
 * loop's error. Otherwise it runs only over an {@code ALL} selection when no operand may hold a
 * null. It runs only when every bitmap it loads or stores a word at a time is padded through the
 * range ({@link #wordsReadable}), so no helper inside the loop has an end-of-buffer path. Words
 * without a selected lane are skipped; the results of unselected lanes are discarded.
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

  /**
   * The selected rows from which a signed division or remainder by a flat divisor computes the
   * divisor's reciprocal for the batch: below it the per-batch reciprocal costs more than the
   * hardware divisions it saves.
   */
  static final int RECIPROCAL_MIN_ROWS = 64;

  private KernelLoops() {}

  /**
   * Whether the batch runs a dense loop: the selection form and whether the kernel may evaluate
   * every lane ({@code everyLane}: a total definition, or a fallible one checked per word) allow
   * reading every lane of the range, and a result output sits at base zero, so its words are the
   * result positions' words.
   */
  static boolean dense(
      SelectionVector selection, boolean everyLane, boolean mayHaveNulls, VectorView out) {
    if (out != null && out.base() != 0) {
      return false;
    }
    return switch (selection.form()) {
      case ALL -> everyLane || !mayHaveNulls;
      case BITMASK -> everyLane;
      case INDEXED -> false;
    };
  }

  /**
   * Whether every bitmap the dense loop reads or writes a word at a time is padded through the
   * loop's last position, so its word loads and stores need no end-of-buffer path: the validity of
   * every unflat operand that may hold a null, the values of every unflat Boolean operand (bit
   * {@code i} of {@code booleanOperands} for operand {@code i}), and in result mode the output's
   * validity and Boolean values. Every bitmap the engine allocates passes; a foreign or sliced one
   * may not, and its batch runs the per-row loops instead. Checked once per batch, before the loop.
   */
  static boolean wordsReadable(
      Operand[] operands,
      int booleanOperands,
      SelectionVector selection,
      VectorView out,
      boolean booleanResult) {
    int to = denseTo(selection);
    for (int i = 0; i < operands.length; i++) {
      Operand operand = operands[i];
      if (operand.flat) {
        continue;
      }
      long end = (long) operand.base + to;
      if (operand.mayHaveNulls && !Validity.wordsReadable(operand.validity, end)) {
        return false;
      }
      if ((booleanOperands >>> i & 1) != 0 && !Validity.wordsReadable(operand.data, end)) {
        return false;
      }
    }
    return out == null
        || (Validity.wordsReadable(out.validity(), to)
            && (!booleanResult || Validity.wordsReadable(out.data(), to)));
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
   * starting at buffer bit {@code base + 64 * word}, which may be unaligned; {@link #wordsReadable}
   * has proven the load in range.
   */
  static long word(MemorySegment bitmap, long base, int word) {
    return Validity.loadPaddedWord(bitmap, base + ((long) word << 6));
  }

  /** The validity bits of word {@code word}, or all ones when the operand has no nulls. */
  static long validityWord(MemorySegment validity, long base, boolean mayHaveNulls, int word) {
    return mayHaveNulls ? word(validity, base, word) : -1L;
  }

  /**
   * Stores one word's results: in {@link #RESULT} mode the validity bits of its selected lanes and
   * its Boolean values when {@code values} is not {@code null}; in a filter mode the selected lanes
   * whose result is a valid {@code true}. Returns the new indexed survivor count. The validity word
   * is stored even when every lane is valid: the output starts all valid, so the store changes
   * nothing then, and the loop keeps no branch on whether a word holds a null.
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
        Validity.storePaddedWord(validity, word, selected, valid);
        if (values != null) {
          Validity.storePaddedWord(values, word, selected, bits);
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
