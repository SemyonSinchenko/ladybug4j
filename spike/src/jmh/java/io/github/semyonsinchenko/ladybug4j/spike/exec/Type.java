package io.github.semyonsinchenko.ladybug4j.spike.exec;

/**
 * The value types of the spike grid. Decimals carry their scale on the expression node; {@code
 * DEC64} is {@code DECIMAL(18, s)} stored in a little-endian {@code INT64}, {@code DEC128} is
 * {@code DECIMAL(38, s)} stored as Arrow's 16-byte little-endian two's complement (low word first).
 * {@code TIMESTAMP} is microseconds since the epoch; {@code INTERVAL} is a duration in microseconds
 * (the spike's interval literals have no month part, so Ladybug's {@code interval_t} normalizes to
 * this). {@code BOOL} exists only as a predicate result: a filter keeps a row, or a {@code CASE}
 * takes a branch, exactly when the predicate is TRUE.
 */
public enum Type {
  INT64(8),
  DOUBLE(8),
  DEC64(8),
  DEC128(16),
  TIMESTAMP(8),
  INTERVAL(8),
  BOOL(0);

  final int width;

  Type(int width) {
    this.width = width;
  }

  /** Whether values of this type are one {@code long} in registers. */
  boolean isLong() {
    return this == INT64 || this == DEC64 || this == TIMESTAMP || this == INTERVAL;
  }
}
