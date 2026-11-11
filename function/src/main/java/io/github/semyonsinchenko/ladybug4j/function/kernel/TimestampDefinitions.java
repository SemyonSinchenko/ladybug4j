package io.github.semyonsinchenko.ladybug4j.function.kernel;

import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import io.github.semyonsinchenko.ladybug4j.function.scalar.TimestampText;

/**
 * The casts among {@code DATE} and the timestamp types of native {@code CastDateToTimestamp},
 * {@code CastToDate} and {@code CastBetweenTimestamp} ({@code cast_functions.h}). A {@code DATE} is
 * an {@code int} day count; a timestamp a {@code long} count in its unit: µs for {@code TIMESTAMP}
 * and {@code TIMESTAMP_TZ}, which convert to each other unchanged through {@link
 * CastDefinitions#castInt64ToInt64}, s, ms or ns for the others.
 *
 * <p>Every cast goes through µs as native's does. The unit steps are definitions of their own, and
 * each {@code cast<From>To<To>} definition composes them. Divisions truncate toward zero, and µs →
 * {@code DATE} floors by day. Native's multiplications wrap silently at {@code v0.22.1}; here each
 * one that leaves the {@code INT64} range fails with native's checked multiplication message
 * (change 124, design I3). A composite's failure method names the first step that overflows.
 *
 * <p>Comparisons, hashes and order keys of the timestamp types are the {@code INT64} definitions,
 * because native compares, hashes and orders the stored value.
 *
 * <p>Shape rule: see {@link ComparisonDefinitions}.
 */
public final class TimestampDefinitions {

  private TimestampDefinitions() {}

  // Unit steps.

  public static long dateToMicros(int days, ErrorSink errors) {
    long micros = days * 86_400_000_000L;
    if (Math.multiplyHigh(days, 86_400_000_000L) != (micros >> 63)) {
      errors.fail();
    }
    return micros;
  }

  public static long secondsToMicros(long seconds, ErrorSink errors) {
    long micros = seconds * 1_000_000L;
    if (Math.multiplyHigh(seconds, 1_000_000L) != (micros >> 63)) {
      errors.fail();
    }
    return micros;
  }

  public static long millisToMicros(long millis, ErrorSink errors) {
    long micros = millis * 1000L;
    if (Math.multiplyHigh(millis, 1000L) != (micros >> 63)) {
      errors.fail();
    }
    return micros;
  }

  public static long microsToNanos(long micros, ErrorSink errors) {
    long nanos = micros * 1000L;
    if (Math.multiplyHigh(micros, 1000L) != (nanos >> 63)) {
      errors.fail();
    }
    return nanos;
  }

  public static long nanosToMicros(long nanos) {
    return nanos / 1000L;
  }

  public static long microsToSeconds(long micros) {
    return micros / 1_000_000L;
  }

  public static long microsToMillis(long micros) {
    return micros / 1000L;
  }

  public static int microsToDate(long micros) {
    return (int) Math.floorDiv(micros, 86_400_000_000L);
  }

  // Casts from DATE.

  public static long castDateToMicros(int days, ErrorSink errors) {
    return TimestampDefinitions.dateToMicros(days, errors);
  }

  public static long castDateToSeconds(int days, ErrorSink errors) {
    return TimestampDefinitions.microsToSeconds(TimestampDefinitions.dateToMicros(days, errors));
  }

  public static long castDateToMillis(int days, ErrorSink errors) {
    return TimestampDefinitions.microsToMillis(TimestampDefinitions.dateToMicros(days, errors));
  }

  public static long castDateToNanos(int days, ErrorSink errors) {
    return TimestampDefinitions.microsToNanos(
        TimestampDefinitions.dateToMicros(days, errors), errors);
  }

  // Casts from TIMESTAMP and TIMESTAMP_TZ.

  public static int castMicrosToDate(long micros) {
    return TimestampDefinitions.microsToDate(micros);
  }

  public static long castMicrosToSeconds(long micros) {
    return TimestampDefinitions.microsToSeconds(micros);
  }

  public static long castMicrosToMillis(long micros) {
    return TimestampDefinitions.microsToMillis(micros);
  }

  public static long castMicrosToNanos(long micros, ErrorSink errors) {
    return TimestampDefinitions.microsToNanos(micros, errors);
  }

  // Casts from TIMESTAMP_SEC.

  public static int castSecondsToDate(long seconds, ErrorSink errors) {
    return TimestampDefinitions.microsToDate(TimestampDefinitions.secondsToMicros(seconds, errors));
  }

  public static long castSecondsToMicros(long seconds, ErrorSink errors) {
    return TimestampDefinitions.secondsToMicros(seconds, errors);
  }

  public static long castSecondsToMillis(long seconds, ErrorSink errors) {
    return TimestampDefinitions.microsToMillis(
        TimestampDefinitions.secondsToMicros(seconds, errors));
  }

  public static long castSecondsToNanos(long seconds, ErrorSink errors) {
    return TimestampDefinitions.microsToNanos(
        TimestampDefinitions.secondsToMicros(seconds, errors), errors);
  }

  // Casts from TIMESTAMP_MS.

  public static int castMillisToDate(long millis, ErrorSink errors) {
    return TimestampDefinitions.microsToDate(TimestampDefinitions.millisToMicros(millis, errors));
  }

  public static long castMillisToMicros(long millis, ErrorSink errors) {
    return TimestampDefinitions.millisToMicros(millis, errors);
  }

  public static long castMillisToSeconds(long millis, ErrorSink errors) {
    return TimestampDefinitions.microsToSeconds(
        TimestampDefinitions.millisToMicros(millis, errors));
  }

  public static long castMillisToNanos(long millis, ErrorSink errors) {
    return TimestampDefinitions.microsToNanos(
        TimestampDefinitions.millisToMicros(millis, errors), errors);
  }

  // Casts from TIMESTAMP_NS.

  public static int castNanosToDate(long nanos) {
    return TimestampDefinitions.microsToDate(TimestampDefinitions.nanosToMicros(nanos));
  }

  public static long castNanosToMicros(long nanos) {
    return TimestampDefinitions.nanosToMicros(nanos);
  }

  public static long castNanosToSeconds(long nanos) {
    return TimestampDefinitions.microsToSeconds(TimestampDefinitions.nanosToMicros(nanos));
  }

  public static long castNanosToMillis(long nanos) {
    return TimestampDefinitions.microsToMillis(TimestampDefinitions.nanosToMicros(nanos));
  }

  // Failure methods: native's checked multiplication message for the first step that overflows.

  public static FunctionValueException dateToMicrosFailure(int days) {
    return TimestampText.multiplicationOverflow(days, 86_400_000_000L);
  }

  public static FunctionValueException secondsToMicrosFailure(long seconds) {
    return TimestampText.multiplicationOverflow(seconds, 1_000_000L);
  }

  public static FunctionValueException millisToMicrosFailure(long millis) {
    return TimestampText.multiplicationOverflow(millis, 1000L);
  }

  public static FunctionValueException microsToNanosFailure(long micros) {
    return TimestampText.multiplicationOverflow(micros, 1000L);
  }

  public static FunctionValueException castDateToMicrosFailure(int days) {
    return TimestampDefinitions.dateToMicrosFailure(days);
  }

  public static FunctionValueException castDateToSecondsFailure(int days) {
    return TimestampDefinitions.dateToMicrosFailure(days);
  }

  public static FunctionValueException castDateToMillisFailure(int days) {
    return TimestampDefinitions.dateToMicrosFailure(days);
  }

  public static FunctionValueException castDateToNanosFailure(int days) {
    long micros = days * 86_400_000_000L;
    return Math.multiplyHigh(days, 86_400_000_000L) != (micros >> 63)
        ? TimestampDefinitions.dateToMicrosFailure(days)
        : TimestampDefinitions.microsToNanosFailure(micros);
  }

  public static FunctionValueException castMicrosToNanosFailure(long micros) {
    return TimestampDefinitions.microsToNanosFailure(micros);
  }

  public static FunctionValueException castSecondsToDateFailure(long seconds) {
    return TimestampDefinitions.secondsToMicrosFailure(seconds);
  }

  public static FunctionValueException castSecondsToMicrosFailure(long seconds) {
    return TimestampDefinitions.secondsToMicrosFailure(seconds);
  }

  public static FunctionValueException castSecondsToMillisFailure(long seconds) {
    return TimestampDefinitions.secondsToMicrosFailure(seconds);
  }

  public static FunctionValueException castSecondsToNanosFailure(long seconds) {
    long micros = seconds * 1_000_000L;
    return Math.multiplyHigh(seconds, 1_000_000L) != (micros >> 63)
        ? TimestampDefinitions.secondsToMicrosFailure(seconds)
        : TimestampDefinitions.microsToNanosFailure(micros);
  }

  public static FunctionValueException castMillisToDateFailure(long millis) {
    return TimestampDefinitions.millisToMicrosFailure(millis);
  }

  public static FunctionValueException castMillisToMicrosFailure(long millis) {
    return TimestampDefinitions.millisToMicrosFailure(millis);
  }

  public static FunctionValueException castMillisToSecondsFailure(long millis) {
    return TimestampDefinitions.millisToMicrosFailure(millis);
  }

  public static FunctionValueException castMillisToNanosFailure(long millis) {
    long micros = millis * 1000L;
    return Math.multiplyHigh(millis, 1000L) != (micros >> 63)
        ? TimestampDefinitions.millisToMicrosFailure(millis)
        : TimestampDefinitions.microsToNanosFailure(micros);
  }
}
