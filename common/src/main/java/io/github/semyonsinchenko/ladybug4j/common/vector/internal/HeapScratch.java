package io.github.semyonsinchenko.ladybug4j.common.vector.internal;

import java.util.Arrays;

/**
 * Growth rule for worker-local heap scratch whose size has a batch-capacity bound but whose need
 * follows the rows actually served: a scratch array starts empty (or at {@link #MIN_LENGTH}) and
 * grows to the next power of two of the largest need, capped at the caller's capacity. States call
 * it once per batch at the batch boundary, before their inner loops, so an execution that only ever
 * serves a few rows never pays for a full-capacity array.
 *
 * <p>Growth copies the existing prefix, so values published before a growth stay readable.
 * Lifetime: stateless.
 */
public final class HeapScratch {

  /** The smallest non-empty scratch length. */
  public static final int MIN_LENGTH = 16;

  private static final int[] EMPTY_INTS = new int[0];
  private static final long[] EMPTY_LONGS = new long[0];

  private HeapScratch() {}

  /** The shared empty {@code int} scratch every lazy state starts from. */
  public static int[] emptyInts() {
    return EMPTY_INTS;
  }

  /** The shared empty {@code long} scratch every lazy state starts from. */
  public static long[] emptyLongs() {
    return EMPTY_LONGS;
  }

  /**
   * The length that serves {@code needed} entries: the next power of two at least {@code needed}
   * and at least {@link #MIN_LENGTH}, capped at {@code capacity}.
   *
   * @throws IllegalArgumentException if {@code needed} is negative or exceeds {@code capacity}
   */
  public static int lengthFor(int needed, int capacity) {
    if (needed < 0 || needed > capacity) {
      throw new IllegalArgumentException(
          "scratch need " + needed + " outside capacity " + capacity);
    }
    if (needed <= MIN_LENGTH) {
      return Math.min(MIN_LENGTH, capacity);
    }
    long rounded = Long.highestOneBit(needed - 1L) << 1;
    return (int) Math.min(rounded, capacity);
  }

  /**
   * {@code array} if it holds {@code needed} entries, else a grown copy; see {@link #lengthFor}.
   */
  public static int[] ensure(int[] array, int needed, int capacity) {
    return array.length >= needed ? array : Arrays.copyOf(array, lengthFor(needed, capacity));
  }

  /**
   * {@code array} if it holds {@code needed} entries, else a grown copy; see {@link #lengthFor}.
   */
  public static long[] ensure(long[] array, int needed, int capacity) {
    return array.length >= needed ? array : Arrays.copyOf(array, lengthFor(needed, capacity));
  }
}
