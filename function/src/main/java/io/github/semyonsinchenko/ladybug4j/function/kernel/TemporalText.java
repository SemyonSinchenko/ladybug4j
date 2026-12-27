package io.github.semyonsinchenko.ladybug4j.function.kernel;

import io.github.semyonsinchenko.ladybug4j.common.types.internal.IntervalMath;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.TemporalMath;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.TimeZones;
import io.github.semyonsinchenko.ladybug4j.function.scalar.DatetimePattern;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import io.github.semyonsinchenko.ladybug4j.function.scalar.IntervalText;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;

/**
 * The steps of the temporal definitions that compute or parse text, which the definition shape rule
 * keeps out of the definitions. These run on the interpreted tier only.
 */
final class TemporalText {

  private static final byte[][] DAYS = names("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun");
  private static final byte[][] MONTHS =
      names("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec");

  private TemporalText() {}

  static boolean dayName(int days, ValueWriter out, int position) {
    byte[] name = DAYS[TemporalMath.dayOfWeekIso(days) - 1];
    out.writeText(name, name.length, position);
    return true;
  }

  static boolean monthName(int days, ValueWriter out, int position) {
    byte[] name = MONTHS[TemporalMath.month(days) - 1];
    out.writeText(name, name.length, position);
    return true;
  }

  static boolean intervalText(
      long word0, long micros, PatternCache patterns, ValueWriter out, int position) {
    byte[] scratch = patterns.formatted();
    out.writeText(scratch, IntervalText.formatTo(word0, micros, scratch), position);
    return true;
  }

  /** Formats wall-clock {@code local}, whose offset in {@code zone} is taken at that wall clock. */
  static boolean formatLocal(
      long zone,
      long local,
      MemorySegment patternData,
      long patternStart,
      int patternLength,
      PatternCache patterns,
      ValueWriter out,
      int position,
      ErrorSink errors) {
    DatetimePattern pattern = patterns.get(patternData, patternStart, patternLength, zone);
    if (pattern == null) {
      errors.fail();
      return false;
    }
    int offset =
        TimeZones.offsetAtLocal(zone, Math.floorDiv(local, TemporalMath.MICROS_PER_SECOND));
    byte[] scratch = patterns.formatted();
    out.writeText(scratch, pattern.format(local, offset, scratch), position);
    return true;
  }

  static boolean formatInstant(
      long zone,
      long micros,
      MemorySegment patternData,
      long patternStart,
      int patternLength,
      PatternCache patterns,
      ValueWriter out,
      int position,
      ErrorSink errors) {
    DatetimePattern pattern = patterns.get(patternData, patternStart, patternLength, zone);
    if (pattern == null || TemporalMath.instantToLocalFails(zone, micros)) {
      errors.fail();
      return false;
    }
    int offset =
        TimeZones.offsetAtInstant(zone, Math.floorDiv(micros, TemporalMath.MICROS_PER_SECOND));
    byte[] scratch = patterns.formatted();
    out.writeText(
        scratch,
        pattern.format(TemporalMath.instantToLocal(zone, micros), offset, scratch),
        position);
    return true;
  }

  static FunctionValueException formatFailure(
      MemorySegment patternData, long patternStart, int patternLength) {
    return FunctionValueException.conversion(
        "Cannot format the value with pattern \""
            + text(patternData, patternStart, patternLength)
            + "\".");
  }

  /** The wall-clock value of {@code text} under the pattern, or {@link DatetimePattern#INVALID}. */
  static long parseLocal(
      MemorySegment textData,
      long textStart,
      int textLength,
      MemorySegment patternData,
      long patternStart,
      int patternLength,
      long zone,
      PatternCache patterns) {
    DatetimePattern pattern = patterns.get(patternData, patternStart, patternLength, zone);
    if (pattern == null) {
      return DatetimePattern.INVALID;
    }
    long local = pattern.parse(patterns.text(textData, textStart, textLength), 0, textLength);
    if (local == DatetimePattern.INVALID || !pattern.hasParsedOffset()) {
      return local;
    }
    long instant = local - pattern.parsedOffsetSeconds() * TemporalMath.MICROS_PER_SECOND;
    return TemporalMath.instantToLocalFails(zone, instant)
        ? DatetimePattern.INVALID
        : TemporalMath.instantToLocal(zone, instant);
  }

  /** The instant of {@code text} under the pattern, or {@link DatetimePattern#INVALID}. */
  static long parseInstant(
      MemorySegment textData,
      long textStart,
      int textLength,
      MemorySegment patternData,
      long patternStart,
      int patternLength,
      long zone,
      PatternCache patterns) {
    DatetimePattern pattern = patterns.get(patternData, patternStart, patternLength, zone);
    if (pattern == null) {
      return DatetimePattern.INVALID;
    }
    long local = pattern.parse(patterns.text(textData, textStart, textLength), 0, textLength);
    if (local == DatetimePattern.INVALID) {
      return local;
    }
    if (pattern.hasParsedOffset()) {
      return local - pattern.parsedOffsetSeconds() * TemporalMath.MICROS_PER_SECOND;
    }
    return TemporalMath.localToInstantFails(zone, local)
        ? DatetimePattern.INVALID
        : TemporalMath.localToInstant(zone, local);
  }

  static FunctionValueException parseFailure(
      MemorySegment textData,
      long textStart,
      int textLength,
      MemorySegment patternData,
      long patternStart,
      int patternLength) {
    return FunctionValueException.conversion(
        "Cannot parse \""
            + text(textData, textStart, textLength)
            + "\" with pattern \""
            + text(patternData, patternStart, patternLength)
            + "\".");
  }

  static FunctionValueException defaultParseFailure(
      MemorySegment textData, long textStart, int textLength, String type) {
    return FunctionValueException.conversion(
        "Cannot cast \"" + text(textData, textStart, textLength) + "\" to " + type + ".");
  }

  /** Parses into the cache's fields; {@code false} when native's parser rejects the text. */
  private static boolean parseInterval(
      MemorySegment data, long start, int length, PatternCache patterns) {
    try {
      IntervalText.parseInto(patterns.text(data, start, length), length, patterns.intervalFields());
      return true;
    } catch (FunctionValueException rejected) {
      return false;
    }
  }

  static long intervalWord0(MemorySegment data, long start, int length, PatternCache patterns) {
    if (!parseInterval(data, start, length, patterns)) {
      return 0L;
    }
    long[] fields = patterns.intervalFields();
    return IntervalMath.word0((int) fields[IntervalText.MONTHS], (int) fields[IntervalText.DAYS]);
  }

  static long intervalMicros(
      MemorySegment data, long start, int length, PatternCache patterns, ErrorSink errors) {
    if (!parseInterval(data, start, length, patterns)) {
      errors.fail();
      return 0L;
    }
    return patterns.intervalFields()[IntervalText.MICROS];
  }

  static FunctionValueException intervalFailure(MemorySegment data, long start, int length) {
    byte[] bytes = new byte[length];
    MemorySegment.copy(data, ValueLayout.JAVA_BYTE, start, bytes, 0, length);
    try {
      IntervalText.parse(bytes);
    } catch (FunctionValueException rejected) {
      return rejected;
    }
    throw new IllegalStateException("the interval text parsed on its failure path");
  }

  /** The error of {@code make_timestamp}: an invalid date, an invalid time, or a range error. */
  public static FunctionValueException makeTimestampFailure(
      long year, long month, long day, long hour, long minute, double seconds, long zone) {
    if (!TemporalMath.isValidCivil(year, month, day)) {
      return FunctionValueException.conversion(
          "Date out of range: " + year + "-" + month + "-" + day + ".");
    }
    long local = TemporalMath.makeLocal(year, month, day, hour, minute, seconds);
    if (local == Long.MIN_VALUE) {
      return FunctionValueException.conversion(
          "Time out of range: " + hour + ":" + minute + ":" + seconds + ".");
    }
    return FunctionValueException.overflow(
        "Value " + local + " is not within TIMESTAMP_TZ range in the given time zone.");
  }

  /** The error of {@code next_day}: a name that is no weekday, or a date past the range. */
  public static FunctionValueException nextDayFailure(
      int days, MemorySegment name, long start, int length) {
    return TemporalMath.weekdayOf(name, start, length) < 0
        ? FunctionValueException.runtime(
            "Illegal input for day of week: " + text(name, start, length) + ".")
        : FunctionValueException.overflow("Value " + days + " is not within DATE range.");
  }

  /** The error of a zone value that names no zone. */
  public static FunctionValueException zoneFailure(MemorySegment name, long start, int length) {
    return FunctionValueException.runtime("Invalid time zone: " + text(name, start, length) + ".");
  }

  private static String text(MemorySegment data, long start, int length) {
    byte[] bytes = new byte[length];
    MemorySegment.copy(data, ValueLayout.JAVA_BYTE, start, bytes, 0, length);
    return new String(bytes, StandardCharsets.UTF_8);
  }

  private static byte[][] names(String... values) {
    byte[][] out = new byte[values.length][];
    for (int i = 0; i < values.length; i++) {
      out[i] = values[i].getBytes(StandardCharsets.US_ASCII);
    }
    return out;
  }
}
