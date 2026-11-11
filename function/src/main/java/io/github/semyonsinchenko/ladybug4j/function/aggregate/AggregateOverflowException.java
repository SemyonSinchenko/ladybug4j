package io.github.semyonsinchenko.ladybug4j.function.aggregate;

/**
 * An aggregate result left its range: a {@code SUM} or {@code AVG} sum outside {@code INT128} or
 * {@code UINT128}, with native's message, or a count outside the signed 64-bit range, which
 * native's wrapping {@code uint64} counts cannot report. The operator maps it to its stable
 * diagnostic.
 */
public final class AggregateOverflowException extends RuntimeException {

  /** Native {@code Int128_t::Add}'s message, prefixed as native {@code OverflowException} does. */
  public static final String INT128_ADD = "Overflow exception: INT128 is out of range: cannot add.";

  /** Native {@code UInt128_t::Add}'s message, for an unsigned sum (change 123). */
  public static final String UINT128_ADD =
      "Overflow exception: UINT128 is out of range: cannot add.";

  public AggregateOverflowException(String message) {
    super(message);
  }
}
