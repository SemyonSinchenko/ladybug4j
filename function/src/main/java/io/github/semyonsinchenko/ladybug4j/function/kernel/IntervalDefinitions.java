package io.github.semyonsinchenko.ladybug4j.function.kernel;

import io.github.semyonsinchenko.ladybug4j.common.types.internal.IntervalMath;
import io.github.semyonsinchenko.ladybug4j.function.scalar.DateParser;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import io.github.semyonsinchenko.ladybug4j.function.scalar.IntervalText;
import io.github.semyonsinchenko.ladybug4j.function.string.StringKernels;

/**
 * The per-value {@code INTERVAL} comparisons, arithmetic and key normalization. An interval operand
 * is two {@code long} words: {@code word0} holds {@code months} and {@code days}, the second word
 * {@code micros}. An operation with an {@code INTERVAL} result is a {@code ...Low} and a {@code
 * ...High} definition over the same operands. The low body has no error sink, so the high body
 * detects the failure of all three fields, including one that only the low word holds, and its
 * failure method names the error for the same operands. A failing row's words are unspecified, and
 * a zero divisor is replaced before dividing, so no definition traps.
 *
 * <p>Comparison and key normalization follow {@link IntervalMath}: one month is 30 days and one day
 * is 24 hours, a recorded divergence from native's contradictory order. Subtraction negates
 * exactly, so a field minimum does not fail on its own.
 *
 * <p>Shape rule: see {@link ComparisonDefinitions}.
 */
public final class IntervalDefinitions {

  private IntervalDefinitions() {}

  // Comparisons.

  public static boolean equalsInterval(
      long leftWord0, long leftMicros, long rightWord0, long rightMicros) {
    return IntervalMath.equal(leftWord0, leftMicros, rightWord0, rightMicros);
  }

  public static boolean notEqualsInterval(
      long leftWord0, long leftMicros, long rightWord0, long rightMicros) {
    return !IntervalMath.equal(leftWord0, leftMicros, rightWord0, rightMicros);
  }

  public static boolean lessThanInterval(
      long leftWord0, long leftMicros, long rightWord0, long rightMicros) {
    return IntervalMath.compare(leftWord0, leftMicros, rightWord0, rightMicros) < 0;
  }

  public static boolean lessThanEqualsInterval(
      long leftWord0, long leftMicros, long rightWord0, long rightMicros) {
    return IntervalMath.compare(leftWord0, leftMicros, rightWord0, rightMicros) <= 0;
  }

  public static boolean greaterThanInterval(
      long leftWord0, long leftMicros, long rightWord0, long rightMicros) {
    return IntervalMath.compare(leftWord0, leftMicros, rightWord0, rightMicros) > 0;
  }

  public static boolean greaterThanEqualsInterval(
      long leftWord0, long leftMicros, long rightWord0, long rightMicros) {
    return IntervalMath.compare(leftWord0, leftMicros, rightWord0, rightMicros) >= 0;
  }

  // INTERVAL + INTERVAL and INTERVAL - INTERVAL.

  public static long addIntervalLow(
      long leftWord0, long leftMicros, long rightWord0, long rightMicros) {
    return IntervalMath.addWord0(leftWord0, rightWord0);
  }

  public static long addIntervalHigh(
      long leftWord0, long leftMicros, long rightWord0, long rightMicros, ErrorSink errors) {
    if (IntervalMath.addOverflows(leftWord0, leftMicros, rightWord0, rightMicros)) {
      errors.fail();
    }
    return IntervalMath.addMicros(leftMicros, rightMicros);
  }

  public static FunctionValueException addIntervalHighFailure(
      long leftWord0, long leftMicros, long rightWord0, long rightMicros) {
    return IntervalText.rangeFailure(
        IntervalText.format(leftWord0, leftMicros),
        "+",
        IntervalText.format(rightWord0, rightMicros),
        "INTERVAL");
  }

  public static long subtractIntervalLow(
      long leftWord0, long leftMicros, long rightWord0, long rightMicros) {
    return IntervalMath.subtractWord0(leftWord0, rightWord0);
  }

  public static long subtractIntervalHigh(
      long leftWord0, long leftMicros, long rightWord0, long rightMicros, ErrorSink errors) {
    if (IntervalMath.subtractOverflows(leftWord0, leftMicros, rightWord0, rightMicros)) {
      errors.fail();
    }
    return IntervalMath.subtractMicros(leftMicros, rightMicros);
  }

  public static FunctionValueException subtractIntervalHighFailure(
      long leftWord0, long leftMicros, long rightWord0, long rightMicros) {
    return IntervalText.rangeFailure(
        IntervalText.format(leftWord0, leftMicros),
        "-",
        IntervalText.format(rightWord0, rightMicros),
        "INTERVAL");
  }

  // INTERVAL * INT64 and INT64 * INTERVAL, beyond native.

  public static long multiplyIntervalLow(long word0, long micros, long factor) {
    return IntervalMath.multiplyWord0(word0, factor);
  }

  public static long multiplyIntervalHigh(long word0, long micros, long factor, ErrorSink errors) {
    if (IntervalMath.multiplyOverflows(word0, micros, factor)) {
      errors.fail();
    }
    return IntervalMath.multiplyMicros(micros, factor);
  }

  public static FunctionValueException multiplyIntervalHighFailure(
      long word0, long micros, long factor) {
    return IntervalText.rangeFailure(
        IntervalText.format(word0, micros), "*", Long.toString(factor), "INTERVAL");
  }

  public static long multiplyInt64IntervalLow(long factor, long word0, long micros) {
    return IntervalMath.multiplyWord0(word0, factor);
  }

  public static long multiplyInt64IntervalHigh(
      long factor, long word0, long micros, ErrorSink errors) {
    if (IntervalMath.multiplyOverflows(word0, micros, factor)) {
      errors.fail();
    }
    return IntervalMath.multiplyMicros(micros, factor);
  }

  public static FunctionValueException multiplyInt64IntervalHighFailure(
      long factor, long word0, long micros) {
    return IntervalText.rangeFailure(
        Long.toString(factor), "*", IntervalText.format(word0, micros), "INTERVAL");
  }

  // INTERVAL / INT64.

  public static long divideIntervalLow(long word0, long micros, long divisor) {
    return IntervalMath.divideWord0(word0, micros, divisor);
  }

  public static long divideIntervalHigh(long word0, long micros, long divisor, ErrorSink errors) {
    if (divisor == 0 || IntervalMath.divideOverflows(word0, micros, divisor)) {
      errors.fail();
    }
    return IntervalMath.divideMicros(word0, micros, divisor);
  }

  public static FunctionValueException divideIntervalHighFailure(
      long word0, long micros, long divisor) {
    return divisor == 0
        ? FunctionValueException.runtime("Divide by zero.")
        : IntervalText.rangeFailure(
            IntervalText.format(word0, micros), "/", Long.toString(divisor), "INTERVAL");
  }

  // DATE and INTERVAL.

  public static int addDateInterval(int date, long word0, long micros, ErrorSink errors) {
    long result = IntervalMath.dateAdd(date, word0, micros);
    if (IntervalMath.dateFails(result)) {
      errors.fail();
    }
    return (int) result;
  }

  public static FunctionValueException addDateIntervalFailure(int date, long word0, long micros) {
    return IntervalText.dateStepFailure(
        date,
        IntervalMath.months(word0),
        DateParser.format(date),
        "+",
        IntervalText.format(word0, micros),
        "DATE");
  }

  public static int addIntervalDate(long word0, long micros, int date, ErrorSink errors) {
    long result = IntervalMath.dateAdd(date, word0, micros);
    if (IntervalMath.dateFails(result)) {
      errors.fail();
    }
    return (int) result;
  }

  public static FunctionValueException addIntervalDateFailure(long word0, long micros, int date) {
    return IntervalText.dateStepFailure(
        date,
        IntervalMath.months(word0),
        IntervalText.format(word0, micros),
        "+",
        DateParser.format(date),
        "DATE");
  }

  public static int subtractDateInterval(int date, long word0, long micros, ErrorSink errors) {
    long result = IntervalMath.dateSubtract(date, word0, micros);
    if (IntervalMath.dateFails(result)) {
      errors.fail();
    }
    return (int) result;
  }

  public static FunctionValueException subtractDateIntervalFailure(
      int date, long word0, long micros) {
    return IntervalText.dateStepFailure(
        date,
        -(long) IntervalMath.months(word0),
        DateParser.format(date),
        "-",
        IntervalText.format(word0, micros),
        "DATE");
  }

  // TIMESTAMP and INTERVAL.

  public static long addTimestampInterval(
      long timestamp, long word0, long micros, ErrorSink errors) {
    if (IntervalMath.timestampAddFails(timestamp, word0, micros)) {
      errors.fail();
    }
    return IntervalMath.timestampAdd(timestamp, word0, micros);
  }

  public static FunctionValueException addTimestampIntervalFailure(
      long timestamp, long word0, long micros) {
    return IntervalText.dateStepFailure(
        IntervalMath.timestampDate(timestamp),
        IntervalMath.months(word0),
        IntervalText.formatTimestamp(timestamp),
        "+",
        IntervalText.format(word0, micros),
        "TIMESTAMP");
  }

  public static long addIntervalTimestamp(
      long word0, long micros, long timestamp, ErrorSink errors) {
    if (IntervalMath.timestampAddFails(timestamp, word0, micros)) {
      errors.fail();
    }
    return IntervalMath.timestampAdd(timestamp, word0, micros);
  }

  public static FunctionValueException addIntervalTimestampFailure(
      long word0, long micros, long timestamp) {
    return IntervalText.dateStepFailure(
        IntervalMath.timestampDate(timestamp),
        IntervalMath.months(word0),
        IntervalText.format(word0, micros),
        "+",
        IntervalText.formatTimestamp(timestamp),
        "TIMESTAMP");
  }

  public static long subtractTimestampInterval(
      long timestamp, long word0, long micros, ErrorSink errors) {
    if (IntervalMath.timestampSubtractFails(timestamp, word0, micros)) {
      errors.fail();
    }
    return IntervalMath.timestampSubtract(timestamp, word0, micros);
  }

  public static FunctionValueException subtractTimestampIntervalFailure(
      long timestamp, long word0, long micros) {
    return IntervalText.dateStepFailure(
        IntervalMath.timestampDate(timestamp),
        -(long) IntervalMath.months(word0),
        IntervalText.formatTimestamp(timestamp),
        "-",
        IntervalText.format(word0, micros),
        "TIMESTAMP");
  }

  // Differences, which never fail.

  public static long subtractDates(int left, int right) {
    return IntervalMath.dateDifference(left, right);
  }

  public static long subtractTimestampsLow(long left, long right) {
    return IntervalMath.timestampDifferenceWord0(left, right);
  }

  public static long subtractTimestampsHigh(long left, long right) {
    return IntervalMath.timestampDifferenceMicros(left, right);
  }

  // Key normalization.

  /** {@code murmurhash64(keyDays) ^ murmurhash64(keyMicro)}, a divergence from native. */
  public static long hashInterval(long word0, long micros) {
    return StringKernels.murmurHash64(IntervalMath.keyDays(word0, micros))
        ^ StringKernels.murmurHash64(IntervalMath.keyMicro(micros));
  }

  /** The first order-key word: {@code keyDays}, sign flipped, then inverted by {@code mask}. */
  public static long orderKeyDays(long word0, long micros, long mask) {
    return (IntervalMath.keyDays(word0, micros) ^ Long.MIN_VALUE) ^ mask;
  }

  /** The second order-key word: the non-negative {@code keyMicro}, inverted by {@code mask}. */
  public static long orderKeyMicro(long micros, long mask) {
    return IntervalMath.keyMicro(micros) ^ mask;
  }
}
