package io.github.semyonsinchenko.ladybug4j.function.kernel;

import io.github.semyonsinchenko.ladybug4j.common.types.internal.TemporalMath;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.TimeZones;
import io.github.semyonsinchenko.ladybug4j.function.scalar.DatetimePattern;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import io.github.semyonsinchenko.ladybug4j.function.scalar.TimestampText;
import java.lang.foreign.MemorySegment;

/**
 * The per-value temporal functions over fixed-width values. A unit is an {@code int} of {@link
 * TemporalMath}, bound once from a constant. Semantics follow Spark 4.0.1 in ANSI mode, with the
 * divergences of the change's design. Definitions over a timestamp read wall-clock microseconds: a
 * {@code TIMESTAMP_TZ} operand reaches them through the session zone's conversion.
 *
 * <p>Shape rule: see {@link ComparisonDefinitions}.
 */
public final class TemporalDefinitions {

  private TemporalDefinitions() {}

  // Parts.

  public static int datePart(int unit, int days) {
    return TemporalMath.part(unit, days);
  }

  public static int timestampPart(int unit, long micros) {
    return TemporalMath.partOfTimestamp(unit, micros);
  }

  /** The seconds with their fraction, as the scaled {@code DECIMAL(8,6)}. */
  public static int timestampSeconds(long micros) {
    return TemporalMath.secondMicros(micros);
  }

  /** A part of an interval, carried as Spark carries it. */
  public static int intervalPart(int unit, long word0, long micros, ErrorSink errors) {
    if (unit == TemporalMath.DAY && TemporalMath.intervalDayOverflows(word0, micros)) {
      errors.fail();
    }
    return TemporalMath.intervalPart(unit, word0, micros);
  }

  public static FunctionValueException intervalPartFailure(int unit, long word0, long micros) {
    return FunctionValueException.overflow("Interval day part is not within INT32 range.");
  }

  /** The seconds of an interval with their fraction, as the scaled {@code DECIMAL(8,6)}. */
  public static int intervalSeconds(long word0, long micros) {
    return TemporalMath.intervalSecondMicros(micros);
  }

  // Truncation.

  public static int truncateDate(int unit, int days, ErrorSink errors) {
    long result = TemporalMath.truncDate(unit, days);
    if (result != (int) result) {
      errors.fail();
    }
    return (int) result;
  }

  public static FunctionValueException truncateDateFailure(int unit, int days) {
    return FunctionValueException.overflow("Truncated date is not within DATE range.");
  }

  public static long truncateTimestamp(int unit, long micros, ErrorSink errors) {
    if (TemporalMath.truncOverflows(unit, micros)) {
      errors.fail();
    }
    return TemporalMath.truncTimestamp(unit, micros);
  }

  public static FunctionValueException truncateTimestampFailure(int unit, long micros) {
    return FunctionValueException.overflow("Truncated timestamp is not within TIMESTAMP range.");
  }

  // Calendar helpers.

  public static int lastDayOfDate(int days, ErrorSink errors) {
    if (TemporalMath.lastDayOverflows(days)) {
      errors.fail();
    }
    return TemporalMath.lastDayOfMonth(days);
  }

  public static FunctionValueException lastDayOfDateFailure(int days) {
    return FunctionValueException.overflow("Last day of the month is not within DATE range.");
  }

  public static int lastDayOfTimestamp(long micros, ErrorSink errors) {
    if (TemporalMath.lastDayOverflows(TemporalMath.dateOfMicros(micros))) {
      errors.fail();
    }
    return TemporalMath.lastDayOfMonth(TemporalMath.dateOfMicros(micros));
  }

  public static FunctionValueException lastDayOfTimestampFailure(long micros) {
    return FunctionValueException.overflow("Last day of the month is not within DATE range.");
  }

  public static int makeDate(long year, long month, long day, ErrorSink errors) {
    boolean valid = TemporalMath.isValidCivil(year, month, day);
    if (!valid) {
      errors.fail();
    }
    return valid ? (int) TemporalMath.daysFromCivil(year, (int) month, (int) day) : 0;
  }

  public static FunctionValueException makeDateFailure(long year, long month, long day) {
    return FunctionValueException.conversion(
        "Date out of range: " + year + "-" + month + "-" + day + ".");
  }

  /**
   * Spark's {@code make_timestamp}: wall-clock fields in the zone {@code zone}, seconds with their
   * fraction rounded to microseconds; 60 seconds without a fraction is the next minute.
   */
  public static long makeTimestamp(
      long year,
      long month,
      long day,
      long hour,
      long minute,
      double seconds,
      long zone,
      ErrorSink errors) {
    long local = TemporalMath.makeLocal(year, month, day, hour, minute, seconds);
    boolean fails = local == Long.MIN_VALUE || TemporalMath.localToInstantFails(zone, local);
    if (fails) {
      errors.fail();
    }
    return fails ? 0 : TemporalMath.localToInstant(zone, local);
  }

  public static FunctionValueException makeTimestampFailure(
      long year, long month, long day, long hour, long minute, double seconds, long zone) {
    return TemporalText.makeTimestampFailure(year, month, day, hour, minute, seconds, zone);
  }

  /** Spark's {@code months_between} over wall-clock microseconds; see {@link TemporalMath}. */
  public static double monthsBetween(long first, long second, boolean roundOff) {
    return TemporalMath.monthsBetween(first, second, roundOff);
  }

  /**
   * Spark's {@code next_day}: the first date after {@code days} on the weekday named by its
   * two-letter, three-letter or full English name, ignoring ASCII case.
   */
  public static int nextDay(
      int days, MemorySegment name, long nameStart, int nameLength, ErrorSink errors) {
    int weekday = TemporalMath.weekdayOf(name, nameStart, nameLength);
    int ahead =
        weekday < 0 ? 0 : Math.floorMod(weekday - TemporalMath.dayOfWeekIso(days) - 1, 7) + 1;
    boolean fails = weekday < 0 || days > Integer.MAX_VALUE - ahead;
    if (fails) {
      errors.fail();
    }
    return fails ? 0 : days + ahead;
  }

  public static FunctionValueException nextDayFailure(
      int days, MemorySegment name, long nameStart, int nameLength) {
    return TemporalText.nextDayFailure(days, name, nameStart, nameLength);
  }

  /** The handle of a zone named by a value, UTC (with an error) when it names none. */
  public static long zoneHandle(MemorySegment text, long start, int length, ErrorSink errors) {
    long zone = TimeZones.handleOf(text, start, length);
    boolean fails = zone == TimeZones.INVALID;
    if (fails) {
      errors.fail();
    }
    return fails ? TimeZones.UTC : zone;
  }

  public static FunctionValueException zoneHandleFailure(
      MemorySegment text, long start, int length) {
    return TemporalText.zoneFailure(text, start, length);
  }

  // Epoch conversions.

  public static long fromEpoch(int unit, long value, ErrorSink errors) {
    long factor = TemporalMath.epochFactor(unit);
    long micros = value * factor;
    if (Math.multiplyHigh(value, factor) != (micros >> 63)) {
      errors.fail();
    }
    return micros;
  }

  public static FunctionValueException fromEpochFailure(int unit, long value) {
    return FunctionValueException.overflow("Value " + value + " is not within TIMESTAMP range.");
  }

  /** Flooring, so a value before the epoch rounds down as Spark's does. */
  public static long toEpoch(int unit, long micros) {
    return Math.floorDiv(micros, TemporalMath.epochFactor(unit));
  }

  public static long dateToEpochDay(int days) {
    return days;
  }

  public static int dateFromEpochDay(long days, ErrorSink errors) {
    if (days != (int) days) {
      errors.fail();
    }
    return (int) days;
  }

  public static FunctionValueException dateFromEpochDayFailure(long days) {
    return FunctionValueException.overflow("Value " + days + " is not within DATE range.");
  }

  // Interval constructors. The low body has no error sink: the high body detects both fields.

  public static long intervalOfLow(int unit, long value) {
    return TemporalMath.intervalOfWord0(unit, value);
  }

  public static long intervalOfHigh(int unit, long value, ErrorSink errors) {
    if (TemporalMath.intervalOfOverflows(unit, value)) {
      errors.fail();
    }
    return TemporalMath.intervalOfMicros(unit, value);
  }

  public static FunctionValueException intervalOfHighFailure(int unit, long value) {
    return FunctionValueException.overflow("Value " + value + " is not within INTERVAL range.");
  }

  // time_bucket, over a positive constant width.

  public static long timeBucket(long word0, long width, long micros, ErrorSink errors) {
    if (TemporalMath.bucketFails(word0, width, micros)) {
      errors.fail();
    }
    return TemporalMath.bucket(word0, width, micros);
  }

  public static FunctionValueException timeBucketFailure(long word0, long width, long micros) {
    return FunctionValueException.overflow("time_bucket result is out of TIMESTAMP range.");
  }

  public static int timeBucketDate(long word0, long width, int days, ErrorSink errors) {
    if (TemporalMath.dateBucketFails(word0, width, days)) {
      errors.fail();
    }
    return TemporalMath.dateBucket(word0, width, days);
  }

  public static FunctionValueException timeBucketDateFailure(long word0, long width, int days) {
    return FunctionValueException.overflow("time_bucket result is out of DATE range.");
  }

  // The session zone, a bound handle of TimeZones.

  public static long instantToLocal(long zone, long micros, ErrorSink errors) {
    if (TemporalMath.instantToLocalFails(zone, micros)) {
      errors.fail();
    }
    return TemporalMath.instantToLocal(zone, micros);
  }

  public static FunctionValueException instantToLocalFailure(long zone, long micros) {
    return FunctionValueException.overflow(
        "Value " + micros + " is not within TIMESTAMP range in the session time zone.");
  }

  public static long localToInstant(long zone, long micros, ErrorSink errors) {
    if (TemporalMath.localToInstantFails(zone, micros)) {
      errors.fail();
    }
    return TemporalMath.localToInstant(zone, micros);
  }

  public static FunctionValueException localToInstantFailure(long zone, long micros) {
    return FunctionValueException.overflow(
        "Value " + micros + " is not within TIMESTAMP_TZ range in the session time zone.");
  }

  public static long instantAddInterval(
      long zone, long micros, long word0, long time, ErrorSink errors) {
    if (TemporalMath.instantAddFails(zone, micros, word0, time)) {
      errors.fail();
    }
    return TemporalMath.instantAdd(zone, micros, word0, time);
  }

  public static FunctionValueException instantAddIntervalFailure(
      long zone, long micros, long word0, long time) {
    return FunctionValueException.overflow(
        "Value " + micros + " + interval is not within TIMESTAMP_TZ range.");
  }

  public static long instantSubtractInterval(
      long zone, long micros, long word0, long time, ErrorSink errors) {
    if (TemporalMath.instantSubtractFails(zone, micros, word0, time)) {
      errors.fail();
    }
    return TemporalMath.instantSubtract(zone, micros, word0, time);
  }

  public static FunctionValueException instantSubtractIntervalFailure(
      long zone, long micros, long word0, long time) {
    return FunctionValueException.overflow(
        "Value " + micros + " - interval is not within TIMESTAMP_TZ range.");
  }

  public static long truncateInstant(int unit, long zone, long micros, ErrorSink errors) {
    if (TemporalMath.instantTruncFails(unit, zone, micros)) {
      errors.fail();
    }
    return TemporalMath.instantTrunc(unit, zone, micros);
  }

  public static FunctionValueException truncateInstantFailure(int unit, long zone, long micros) {
    return FunctionValueException.overflow("Truncated value is not within TIMESTAMP_TZ range.");
  }

  // Fractional epoch seconds: truncated toward zero, as Spark's are.

  public static boolean isNotFinite(double value) {
    return !Double.isFinite(value);
  }

  public static long fromEpochSeconds(double seconds, ErrorSink errors) {
    if (!TemporalMath.secondsFit(seconds)) {
      errors.fail();
    }
    return (long) (seconds * TemporalMath.MICROS_PER_SECOND);
  }

  public static FunctionValueException fromEpochSecondsFailure(double seconds) {
    return FunctionValueException.conversion("Could not convert epoch seconds to TIMESTAMP");
  }

  // Computed strings and pattern parsing, on the interpreted tier.

  public static boolean dayNameDate(int days, ValueWriter out, int position) {
    return TemporalText.dayName(days, out, position);
  }

  public static boolean dayNameTimestamp(long micros, ValueWriter out, int position) {
    return TemporalText.dayName(TemporalMath.dateOfMicros(micros), out, position);
  }

  public static boolean monthNameDate(int days, ValueWriter out, int position) {
    return TemporalText.monthName(days, out, position);
  }

  public static boolean monthNameTimestamp(long micros, ValueWriter out, int position) {
    return TemporalText.monthName(TemporalMath.dateOfMicros(micros), out, position);
  }

  public static boolean intervalToText(
      long word0, long micros, PatternCache patterns, ValueWriter out, int position) {
    return TemporalText.intervalText(word0, micros, patterns, out, position);
  }

  public static boolean formatLocal(
      long zone,
      long local,
      MemorySegment pattern,
      long patternStart,
      int patternLength,
      PatternCache patterns,
      ValueWriter out,
      int position,
      ErrorSink errors) {
    return TemporalText.formatLocal(
        zone, local, pattern, patternStart, patternLength, patterns, out, position, errors);
  }

  public static FunctionValueException formatLocalFailure(
      long zone,
      long local,
      MemorySegment pattern,
      long patternStart,
      int patternLength,
      PatternCache patterns,
      ValueWriter out,
      int position) {
    return TemporalText.formatFailure(pattern, patternStart, patternLength);
  }

  public static boolean formatInstant(
      long zone,
      long micros,
      MemorySegment pattern,
      long patternStart,
      int patternLength,
      PatternCache patterns,
      ValueWriter out,
      int position,
      ErrorSink errors) {
    return TemporalText.formatInstant(
        zone, micros, pattern, patternStart, patternLength, patterns, out, position, errors);
  }

  public static FunctionValueException formatInstantFailure(
      long zone,
      long micros,
      MemorySegment pattern,
      long patternStart,
      int patternLength,
      PatternCache patterns,
      ValueWriter out,
      int position) {
    return TemporalText.formatFailure(pattern, patternStart, patternLength);
  }

  public static int parseDatePattern(
      MemorySegment text,
      long textStart,
      int textLength,
      MemorySegment pattern,
      long patternStart,
      int patternLength,
      long zone,
      PatternCache patterns,
      ErrorSink errors) {
    long local =
        TemporalText.parseLocal(
            text, textStart, textLength, pattern, patternStart, patternLength, zone, patterns);
    if (local == DatetimePattern.INVALID) {
      errors.fail();
    }
    return TemporalMath.dateOfMicros(local);
  }

  public static FunctionValueException parseDatePatternFailure(
      MemorySegment text,
      long textStart,
      int textLength,
      MemorySegment pattern,
      long patternStart,
      int patternLength,
      long zone,
      PatternCache patterns) {
    return TemporalText.parseFailure(
        text, textStart, textLength, pattern, patternStart, patternLength);
  }

  public static long parseInstantPattern(
      MemorySegment text,
      long textStart,
      int textLength,
      MemorySegment pattern,
      long patternStart,
      int patternLength,
      long zone,
      PatternCache patterns,
      ErrorSink errors) {
    long instant =
        TemporalText.parseInstant(
            text, textStart, textLength, pattern, patternStart, patternLength, zone, patterns);
    if (instant == DatetimePattern.INVALID) {
      errors.fail();
    }
    return instant;
  }

  public static FunctionValueException parseInstantPatternFailure(
      MemorySegment text,
      long textStart,
      int textLength,
      MemorySegment pattern,
      long patternStart,
      int patternLength,
      long zone,
      PatternCache patterns) {
    return TemporalText.parseFailure(
        text, textStart, textLength, pattern, patternStart, patternLength);
  }

  public static int parseDateDefault(MemorySegment text, long start, int length, ErrorSink errors) {
    long days = DatetimePattern.defaultDate(text, start, length);
    if (days == DatetimePattern.INVALID || days != (int) days) {
      errors.fail();
    }
    return (int) days;
  }

  public static FunctionValueException parseDateDefaultFailure(
      MemorySegment text, long start, int length) {
    return TemporalText.defaultParseFailure(text, start, length, "DATE");
  }

  public static long parseInstantDefault(
      MemorySegment text, long start, int length, long zone, ErrorSink errors) {
    long instant = DatetimePattern.defaultInstant(text, start, length, zone);
    if (instant == DatetimePattern.INVALID) {
      errors.fail();
    }
    return instant;
  }

  public static FunctionValueException parseInstantDefaultFailure(
      MemorySegment text, long start, int length, long zone) {
    return TemporalText.defaultParseFailure(text, start, length, "TIMESTAMP_TZ");
  }

  public static long textToIntervalLow(
      MemorySegment text, long start, int length, PatternCache patterns) {
    return TemporalText.intervalWord0(text, start, length, patterns);
  }

  public static long textToIntervalHigh(
      MemorySegment text, long start, int length, PatternCache patterns, ErrorSink errors) {
    return TemporalText.intervalMicros(text, start, length, patterns, errors);
  }

  public static FunctionValueException textToIntervalHighFailure(
      MemorySegment text, long start, int length, PatternCache patterns) {
    return TemporalText.intervalFailure(text, start, length);
  }

  /** A run-time cast of text to {@code TIMESTAMP}, by the parser constants fold with. */
  public static long parseTimestampText(
      MemorySegment text, long start, int length, ErrorSink errors) {
    long micros = TimestampText.tryParseMicros(text, start, length);
    if (micros == TimestampText.INVALID) {
      errors.fail();
    }
    return micros;
  }

  public static FunctionValueException parseTimestampTextFailure(
      MemorySegment text, long start, int length) {
    return TimestampText.microsParseFailure(text, start, length);
  }

  // DATE + INT64, INT64 + DATE and DATE - INT64.

  public static int addDateDays(int days, long delta, ErrorSink errors) {
    long result = days + delta;
    if (((days ^ result) & (delta ^ result)) < 0 || result != (int) result) {
      errors.fail();
    }
    return (int) result;
  }

  public static FunctionValueException addDateDaysFailure(int days, long delta) {
    return FunctionValueException.overflow(
        "Value " + days + " + " + delta + " is not within DATE range.");
  }

  public static int addDaysDate(long delta, int days, ErrorSink errors) {
    return TemporalDefinitions.addDateDays(days, delta, errors);
  }

  public static FunctionValueException addDaysDateFailure(long delta, int days) {
    return TemporalDefinitions.addDateDaysFailure(days, delta);
  }

  public static int subtractDateDays(int days, long delta, ErrorSink errors) {
    long result = days - delta;
    if (((days ^ delta) & (days ^ result)) < 0 || result != (int) result) {
      errors.fail();
    }
    return (int) result;
  }

  public static FunctionValueException subtractDateDaysFailure(int days, long delta) {
    return FunctionValueException.overflow(
        "Value " + days + " - " + delta + " is not within DATE range.");
  }
}
