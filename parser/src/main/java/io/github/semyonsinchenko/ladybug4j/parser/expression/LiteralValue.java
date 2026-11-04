package io.github.semyonsinchenko.ladybug4j.parser.expression;

import java.math.BigInteger;
import java.util.Objects;

/**
 * A typed literal value as the native transformer builds it into a {@code common::Value}.
 *
 * <p>Integer literals take the first native type that holds them: INT64, then INT128, then UINT128.
 * Values are typed constants for later stages; the literal's source text is available only through
 * the expression's raw name and span.
 */
public sealed interface LiteralValue {

  BigInteger INT128_MIN = BigInteger.ONE.shiftLeft(127).negate();
  BigInteger INT128_MAX = BigInteger.ONE.shiftLeft(127).subtract(BigInteger.ONE);
  BigInteger UINT128_MAX = BigInteger.ONE.shiftLeft(128).subtract(BigInteger.ONE);

  /** The SQL {@code NULL} literal. */
  record NullValue() implements LiteralValue {}

  /** A {@code BOOL} literal. */
  record BooleanValue(boolean value) implements LiteralValue {}

  /**
   * An {@code INT32} literal. The transformer never reads one from query text; it is the type of
   * native's default slice endpoints {@code Value(1)} and {@code Value(-1)}.
   */
  record Int32Value(int value) implements LiteralValue {}

  /** An {@code INT64} literal. */
  record Int64Value(long value) implements LiteralValue {}

  /** An {@code INT128} literal outside the INT64 range. */
  record Int128Value(BigInteger value) implements LiteralValue {
    public Int128Value {
      if (value.compareTo(INT128_MIN) < 0 || value.compareTo(INT128_MAX) > 0) {
        throw new IllegalArgumentException("INT128 literal out of range: " + value);
      }
    }
  }

  /** A {@code UINT128} literal outside the INT128 range. */
  record Uint128Value(BigInteger value) implements LiteralValue {
    public Uint128Value {
      if (value.signum() < 0 || value.compareTo(UINT128_MAX) > 0) {
        throw new IllegalArgumentException("UINT128 literal out of range: " + value);
      }
    }
  }

  /** A {@code DOUBLE} literal. */
  record DoubleValue(double value) implements LiteralValue {}

  /** A {@code STRING} literal after native escape processing. */
  record StringValue(String value) implements LiteralValue {
    public StringValue {
      Objects.requireNonNull(value, "value");
    }
  }
}
