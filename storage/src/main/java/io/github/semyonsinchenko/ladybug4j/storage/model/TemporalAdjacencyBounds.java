package io.github.semyonsinchenko.ladybug4j.storage.model;

/**
 * The window of one range-bounded extend over a temporal adjacency, normalized to inclusive
 * physical values in the property column's own unit: {@code low <= value <= high}. A missing bound
 * is the extreme of the {@code long} range, an exclusive bound moves by one, and a window that
 * admits no value has {@code low > high}. Values of {@code INT32} and {@code DATE} columns compare
 * widened to {@code long}. A null value is outside every window.
 *
 * <p>Lifetime: immutable plan value ({@code IMMUTABLE_PLAN}); parameter bounds are converted once
 * per execution.
 */
public record TemporalAdjacencyBounds(long low, long high) {

  /** The window admitting every non-null value. */
  public static final TemporalAdjacencyBounds ALL =
      new TemporalAdjacencyBounds(Long.MIN_VALUE, Long.MAX_VALUE);

  /** A window admitting no value. */
  public static final TemporalAdjacencyBounds EMPTY =
      new TemporalAdjacencyBounds(Long.MAX_VALUE, Long.MIN_VALUE);

  /**
   * The window of the conjunction of an optional lower and an optional upper bound; an absent side
   * ignores its value and inclusiveness.
   */
  public static TemporalAdjacencyBounds of(
      boolean hasLower,
      long lower,
      boolean lowerInclusive,
      boolean hasUpper,
      long upper,
      boolean upperInclusive) {
    long low = Long.MIN_VALUE;
    long high = Long.MAX_VALUE;
    if (hasLower) {
      if (!lowerInclusive && lower == Long.MAX_VALUE) {
        return EMPTY;
      }
      low = lowerInclusive ? lower : lower + 1;
    }
    if (hasUpper) {
      if (!upperInclusive && upper == Long.MIN_VALUE) {
        return EMPTY;
      }
      high = upperInclusive ? upper : upper - 1;
    }
    return low > high ? EMPTY : new TemporalAdjacencyBounds(low, high);
  }

  /** The window of the conjunction of this window and {@code other}. */
  public TemporalAdjacencyBounds intersect(TemporalAdjacencyBounds other) {
    long low = Math.max(this.low, other.low);
    long high = Math.min(this.high, other.high);
    return low > high ? EMPTY : new TemporalAdjacencyBounds(low, high);
  }

  /** Whether no value lies inside the window. */
  public boolean isEmpty() {
    return low > high;
  }

  /** Whether the non-null {@code value} lies inside the window. */
  public boolean contains(long value) {
    return value >= low && value <= high;
  }
}
