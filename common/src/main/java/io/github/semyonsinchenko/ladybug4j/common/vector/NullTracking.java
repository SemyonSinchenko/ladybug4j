package io.github.semyonsinchenko.ladybug4j.common.vector;

/**
 * The conservative null state of one allocating {@link ValueVector}, shared by its slices and pool
 * borrow shells because they share its validity buffer. Batch access is single-threaded by
 * contract, and cross-thread publication supplies the happens-before edge, so plain fields suffice.
 *
 * <p>{@link #mayHaveNulls} is set by every path that can write a null bit and cleared only when the
 * whole validity buffer is reset to all-valid. While it is clear, validity bits {@code [0,
 * allValidEnd)} (absolute buffer rows) are known to be one; bits at or above it may be zero, for
 * example after a batch reset cleared the publication tail. Publishing a window that reaches past
 * {@code allValidEnd} therefore sets the flag, unless the producer first extended the all-valid
 * prefix by writing those bits valid.
 *
 * <p>{@link #dirtyEnd} bounds the validity bits that may be one: every bit at or above it, up to
 * the end of the buffer, is zero (change 124.12, design D1). Every path that may set a bit to one
 * raises it - a row setter to the row, a write or read view to its window end, a raw segment
 * accessor to the whole buffer - so a batch reset rewrites only the bits below it.
 *
 * <p>It also carries the vector's immutable layout, so a {@link VectorView} reads it through the
 * state it already references.
 */
final class NullTracking {

  final VectorLayout layout;
  boolean mayHaveNulls;
  long allValidEnd;

  /** Validity bits at or above it are zero; unknown (every bit may be one) until allocation. */
  long dirtyEnd = Long.MAX_VALUE;

  NullTracking(VectorLayout layout, boolean mayHaveNulls) {
    this.layout = layout;
    this.mayHaveNulls = mayHaveNulls;
  }

  /** Records that bits {@code [from, to)} were written valid. */
  void markValid(long from, long to) {
    if (from <= allValidEnd && to > allValidEnd) {
      allValidEnd = to;
    }
  }

  /** Records that bits from {@code from} upward may now be zero. */
  void truncateValid(long from) {
    if (from < allValidEnd) {
      allValidEnd = from;
    }
  }

  /** Records that bits below {@code end} may have been set to one. */
  void markWritten(long end) {
    if (end > dirtyEnd) {
      dirtyEnd = end;
    }
  }

  /** Called when rows {@code [0, end)} are published: zero bits there would be nulls. */
  void publishWindow(long end) {
    if (end > allValidEnd) {
      mayHaveNulls = true;
    }
  }
}
