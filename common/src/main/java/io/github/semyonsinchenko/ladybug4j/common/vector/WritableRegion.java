package io.github.semyonsinchenko.ladybug4j.common.vector;

/**
 * One checked writable-region token over a {@link ValueVector} window. A vector admits a single
 * live token unless the caller explicitly declares pairwise disjoint ranges through {@link
 * ValueVector#openWrite(int, int)}; opening an overlapping token is rejected before any state
 * changes. Closing a token releases its claim, so a new token can be opened afterwards, and close
 * is idempotent.
 *
 * <p>The token is the checked single-writer discipline, not an enforcement of every setter: a
 * writer calls {@link #checkWrite(int)} before touching a row of its declared range.
 *
 * <p>Lifetime: owned by one worker for one write phase ({@code WORKER_LOCAL}); a closed token
 * rejects every write deterministically.
 */
public final class WritableRegion implements AutoCloseable {

  private final ValueVector vector;
  private final int fromRow;
  private final int toRowExclusive;
  private boolean closed;

  WritableRegion(ValueVector vector, int fromRow, int toRowExclusive) {
    this.vector = vector;
    this.fromRow = fromRow;
    this.toRowExclusive = toRowExclusive;
  }

  /** The first row of the declared writable range. */
  public int fromRow() {
    return fromRow;
  }

  /** The row after the last writable row. */
  public int toRowExclusive() {
    return toRowExclusive;
  }

  /** Whether {@code row} lies inside the declared writable range. */
  public boolean contains(int row) {
    return row >= fromRow && row < toRowExclusive;
  }

  /**
   * Checks that {@code row} may be written under this token.
   *
   * @throws IllegalStateException if the token has closed
   * @throws IndexOutOfBoundsException if {@code row} lies outside the declared range
   */
  public synchronized void checkWrite(int row) {
    if (closed) {
      throw new IllegalStateException("writable region is closed");
    }
    if (!contains(row)) {
      throw new IndexOutOfBoundsException(
          "row " + row + " outside the writable region [" + fromRow + ", " + toRowExclusive + ")");
    }
  }

  /** Releases the claim; idempotent. The vector accepts new tokens afterwards. */
  @Override
  public void close() {
    synchronized (this) {
      if (closed) {
        return;
      }
      closed = true;
    }
    vector.releaseWriteToken(this);
  }
}
