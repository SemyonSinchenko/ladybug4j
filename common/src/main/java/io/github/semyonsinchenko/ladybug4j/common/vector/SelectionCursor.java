package io.github.semyonsinchenko.ladybug4j.common.vector;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import java.lang.foreign.MemorySegment;

/**
 * A reusable forward iterator over one {@link SelectionVector}, advancing in amortized constant
 * time for every form: {@code ALL} increments, {@code INDEXED} reads the next stored position, and
 * {@code BITMASK} keeps the current word and strips its lowest set bit. {@link #reset} reads the
 * form, bounds, and buffer once; {@link #next()} allocates nothing and performs no ownership check.
 *
 * <p>Kernels that specialize per form loop the raw segments directly; the cursor serves paths that
 * do not.
 *
 * <p>Lifetime: owned by one operator or kernel instance and reused across batches; the selection it
 * was reset to must stay open and unchanged while iterating.
 */
public final class SelectionCursor {

  private SelectionForm form;
  private MemorySegment buffer;
  private int next;
  private int end;
  private long word;
  private int wordIndex;
  private int words;

  /** Starts iterating {@code selection} from its first position. */
  public void reset(SelectionVector selection) {
    form = selection.form();
    switch (form) {
      case ALL -> {
        next = selection.start();
        end = next + selection.count();
      }
      case INDEXED -> {
        buffer = selection.representation();
        next = 0;
        end = (int) selection.selectedCount();
      }
      case BITMASK -> {
        buffer = selection.representation();
        words = (int) ((selection.domainCount() + 63L) >>> 6);
        wordIndex = 0;
        word = words == 0 ? 0 : readWord(0);
      }
    }
  }

  /** The next selected position in ascending order, or {@code -1} when the selection is done. */
  public int next() {
    switch (form) {
      case ALL -> {
        return next < end ? next++ : -1;
      }
      case INDEXED -> {
        return next < end ? buffer.get(NativeLayouts.LE_INT, (long) next++ << 2) : -1;
      }
      case BITMASK -> {
        while (word == 0) {
          if (++wordIndex >= words) {
            wordIndex = words;
            return -1;
          }
          word = readWord(wordIndex);
        }
        int position = (wordIndex << 6) + Long.numberOfTrailingZeros(word);
        word &= word - 1;
        return position;
      }
    }
    throw new IllegalStateException("cursor was never reset");
  }

  /**
   * Writes the positions of {@code selection} in ascending order into {@code into[0, n)} and
   * returns {@code n}, its selected count: one counted loop per form ({@code ALL} a ramp, {@code
   * INDEXED} one bulk copy, {@code BITMASK} a word loop), for consumers that need a position array
   * rather than an iterator. Allocates nothing.
   *
   * @throws IndexOutOfBoundsException if {@code into} is shorter than the selected count
   */
  public static int fillPositions(SelectionVector selection, int[] into) {
    int selected = (int) selection.selectedCount();
    if (into.length < selected) {
      throw new IndexOutOfBoundsException(
          "position array of " + into.length + " cannot hold " + selected + " positions");
    }
    switch (selection.form()) {
      case ALL -> {
        int start = selection.start();
        for (int i = 0; i < selected; i++) {
          into[i] = start + i;
        }
      }
      case INDEXED ->
          MemorySegment.copy(
              selection.representation(), NativeLayouts.LE_INT, 0, into, 0, selected);
      case BITMASK -> {
        MemorySegment words = selection.representation();
        int wordCount = (int) ((selection.domainCount() + 63L) >>> 6);
        int n = 0;
        for (int w = 0; w < wordCount && n < selected; w++) {
          long bits = words.get(NativeLayouts.LE_LONG, (long) w << 3);
          int base = w << 6;
          while (bits != 0) {
            into[n++] = base + Long.numberOfTrailingZeros(bits);
            bits &= bits - 1;
          }
        }
      }
    }
    return selected;
  }

  private long readWord(int index) {
    return buffer.get(NativeLayouts.LE_LONG, (long) index << 3);
  }
}
