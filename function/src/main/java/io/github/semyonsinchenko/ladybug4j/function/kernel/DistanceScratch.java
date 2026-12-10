package io.github.semyonsinchenko.ladybug4j.function.kernel;

/**
 * The two rows of {@code LEVENSHTEIN}'s dynamic programme for one evaluator (change 156.2), grown
 * geometrically to the longest second operand seen, so no array is allocated per value.
 *
 * <p>Lifetime: worker-local ({@code WORKER_LOCAL}), one per evaluator. Not thread-safe.
 */
public final class DistanceScratch {

  private int[] previous = new int[64];
  private int[] current = new int[64];

  /** The previous row, at least {@code length} entries. */
  public int[] previous(int length) {
    if (previous.length < length) {
      int grown = (int) Math.min(Integer.MAX_VALUE - 16L, Math.max(length, previous.length * 2L));
      previous = new int[grown];
      current = new int[grown];
    }
    return previous;
  }

  /** The current row, as long as {@link #previous}. */
  public int[] current() {
    return current;
  }

  /** Swaps the two rows after a row is complete. */
  public void swap() {
    int[] done = current;
    current = previous;
    previous = done;
  }
}
