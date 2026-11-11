package io.github.semyonsinchenko.ladybug4j.processor.testing;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import java.math.BigInteger;

/**
 * The row oracle's casts among {@code DATE} and the timestamp types (change 124, design D7),
 * computed with {@link BigInteger} and explicit truncation, floor and range checks, independent of
 * the cast definitions and of the timestamp text library.
 *
 * <p>Native's rules at {@code v0.22.1}: every cast goes through µs; µs → s, µs → ms and ns → µs
 * truncate toward zero; µs → {@code DATE} floors by day; {@code TIMESTAMP} and {@code TIMESTAMP_TZ}
 * are both µs. Each multiplying step whose product leaves the {@code INT64} range fails with
 * native's checked multiplication message, beyond native, which wraps (design I3).
 */
final class TemporalReference {

  private static final BigInteger MICROS_PER_DAY = BigInteger.valueOf(86_400_000_000L);
  private static final BigInteger MICROS_PER_SECOND = BigInteger.valueOf(1_000_000L);
  private static final BigInteger MICROS_PER_MILLI = BigInteger.valueOf(1000L);
  private static final BigInteger NANOS_PER_MICRO = BigInteger.valueOf(1000L);
  private static final BigInteger MIN = BigInteger.valueOf(Long.MIN_VALUE);
  private static final BigInteger MAX = BigInteger.valueOf(Long.MAX_VALUE);

  private TemporalReference() {}

  /**
   * The cast of a {@link RowReferenceEvaluator.Date} or {@link RowReferenceEvaluator.Timestamp} to
   * {@code target}, {@code DATE} or a timestamp type.
   */
  static Object cast(Object operand, LogicalTypeId target) {
    BigInteger micros =
        switch (operand) {
          case RowReferenceEvaluator.Date date ->
              multiply(BigInteger.valueOf(date.days()), MICROS_PER_DAY);
          case RowReferenceEvaluator.Timestamp timestamp -> toMicros(timestamp);
          default -> throw new AssertionError("not a temporal value: " + operand);
        };
    if (target == LogicalTypeId.DATE) {
      BigInteger[] division = micros.divideAndRemainder(MICROS_PER_DAY);
      BigInteger days =
          division[1].signum() < 0 ? division[0].subtract(BigInteger.ONE) : division[0];
      return new RowReferenceEvaluator.Date(days.intValueExact());
    }
    BigInteger value;
    if (target == LogicalTypeId.TIMESTAMP || target == LogicalTypeId.TIMESTAMP_TZ) {
      value = micros;
    } else if (target == LogicalTypeId.TIMESTAMP_SEC) {
      // BigInteger.divide truncates toward zero.
      value = micros.divide(MICROS_PER_SECOND);
    } else if (target == LogicalTypeId.TIMESTAMP_MS) {
      value = micros.divide(MICROS_PER_MILLI);
    } else if (target == LogicalTypeId.TIMESTAMP_NS) {
      value = multiply(micros, NANOS_PER_MICRO);
    } else {
      throw new AssertionError("not a temporal target: " + target);
    }
    return new RowReferenceEvaluator.Timestamp(target, value.longValueExact());
  }

  private static BigInteger toMicros(RowReferenceEvaluator.Timestamp timestamp) {
    BigInteger value = BigInteger.valueOf(timestamp.value());
    LogicalTypeId type = timestamp.type();
    if (type == LogicalTypeId.TIMESTAMP || type == LogicalTypeId.TIMESTAMP_TZ) {
      return value;
    }
    if (type == LogicalTypeId.TIMESTAMP_SEC) {
      return multiply(value, MICROS_PER_SECOND);
    }
    if (type == LogicalTypeId.TIMESTAMP_MS) {
      return multiply(value, MICROS_PER_MILLI);
    }
    if (type == LogicalTypeId.TIMESTAMP_NS) {
      return value.divide(NANOS_PER_MICRO);
    }
    throw new AssertionError("not a timestamp type: " + type);
  }

  /** The exact product, or native's checked {@code INT64} multiplication error. */
  private static BigInteger multiply(BigInteger left, BigInteger right) {
    BigInteger product = left.multiply(right);
    if (product.compareTo(MIN) < 0 || product.compareTo(MAX) > 0) {
      throw FunctionValueException.overflow(
          "Value " + left + " * " + right + " is not within INT64 range.");
    }
    return product;
  }
}
