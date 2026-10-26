package io.github.semyonsinchenko.ladybug4j.expression;

/**
 * The native three-valued {@code AND} over 64 lanes at once, on Arrow-polarity bits: a set validity
 * bit means valid. A lane is a valid false when either side is a valid false, otherwise null when
 * either side is null, otherwise a valid true. Single lanes use the same functions with values 0 or
 * 1, so word and per-position evaluation cannot disagree.
 */
final class BooleanAlgebra {

  private BooleanAlgebra() {}

  /** The value lanes of {@code AND}; meaningful only where {@link #andValidity} is set. */
  static long andValues(long left, long right) {
    return left & right;
  }

  /** The validity lanes of {@code AND}: both valid, or either side a valid false. */
  static long andValidity(long left, long leftValid, long right, long rightValid) {
    return (leftValid & rightValid) | (leftValid & ~left) | (rightValid & ~right);
  }
}
