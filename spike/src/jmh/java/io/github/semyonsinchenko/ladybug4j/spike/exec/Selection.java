package io.github.semyonsinchenko.ladybug4j.spike.exec;

/**
 * A batch selection in one of the three forms: {@link #ALL} rows {@code [0, rowCount)}, ordered
 * unique {@link #INDEXED} positions, or a {@link #BITMASK} of 64-row words. The arrays are reused
 * scratch, sized for the batch capacity once.
 */
public final class Selection {
  public static final int ALL = 0;
  public static final int INDEXED = 1;
  public static final int BITMASK = 2;

  int kind;
  int count;
  final int[] positions;
  final long[] words;

  public Selection(int capacity) {
    positions = new int[capacity];
    words = new long[(capacity + 63) / 64];
  }

  /** A selection over existing scratch arrays, such as a stage output's positions. */
  Selection(int[] positions, long[] words) {
    this.positions = positions;
    this.words = words;
  }

  public static Selection all(int capacity, int rowCount) {
    Selection selection = new Selection(capacity);
    selection.setAll(rowCount);
    return selection;
  }

  public void setAll(int rowCount) {
    kind = ALL;
    count = rowCount;
  }

  /** Sets ordered unique positions; copies them into the reused array. */
  public void setIndexed(int[] source, int length) {
    for (int i = 0; i < length; i++) {
      if (i > 0 && source[i] <= source[i - 1]) {
        throw new IllegalArgumentException("positions must be ordered and unique");
      }
      positions[i] = source[i];
    }
    kind = INDEXED;
    count = length;
  }

  /** Sets the bitmask of the given rows (ordered unique positions). */
  public void setBitmask(int[] source, int length, int rowCount) {
    java.util.Arrays.fill(words, 0, (rowCount + 63) / 64, 0L);
    for (int i = 0; i < length; i++) {
      words[source[i] >>> 6] |= 1L << source[i];
    }
    kind = BITMASK;
    count = length;
  }

  public int kind() {
    return kind;
  }

  public int count() {
    return count;
  }

  /** Whether row {@code row} of a batch with {@code rowCount} rows is selected. */
  public boolean contains(int row, int rowCount) {
    return switch (kind) {
      case ALL -> row < rowCount;
      case INDEXED -> java.util.Arrays.binarySearch(positions, 0, count, row) >= 0;
      case BITMASK -> (words[row >>> 6] >>> row & 1L) != 0;
      default -> throw new IllegalStateException("selection kind " + kind);
    };
  }
}
