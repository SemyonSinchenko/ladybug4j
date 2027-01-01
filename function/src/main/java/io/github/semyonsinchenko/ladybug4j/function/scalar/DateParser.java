package io.github.semyonsinchenko.ladybug4j.function.scalar;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;

/**
 * Port of {@code Date::fromCString}, {@code Date::tryConvertDate}, {@code Date::isValid}, and
 * {@code Date::toString} of Ladybug {@code v0.22.1}. A {@code DATE} value is the signed number of
 * days since 1970-01-01 in the proleptic Gregorian calendar, which the native cumulative-day tables
 * compute and {@link LocalDate#toEpochDay()} reproduces exactly within the native year range.
 *
 * <p>Parsing works on the UTF-8 bytes native receives: optional leading and trailing ASCII spaces
 * ({@code ' '}, tab, newline, vertical tab, form feed, carriage return), a run of year digits, a
 * separator out of space, {@code -}, {@code /}, or backslash, one or two month digits, the same
 * separator, and one or two day digits. Negative years and {@code BC} suffixes are rejected.
 */
public final class DateParser {

  /**
   * The version of the parsing and formatting semantics; any behavior change bumps it, so generated
   * stages that call this parser are compiled again.
   */
  public static final int SEMANTICS_VERSION = 1;

  /** The sentinel {@link #tryParse} returns for unparsable bytes; no valid date reaches it. */
  public static final int INVALID = Integer.MIN_VALUE;

  /** Native {@code Date::MIN_YEAR}. */
  public static final int MIN_YEAR = -290307;

  /** Native {@code Date::MAX_YEAR}. */
  public static final int MAX_YEAR = 294247;

  /** {@link #parsePrefix}'s result when the bytes do not start with a date. */
  static final long INVALID_PREFIX = Long.MIN_VALUE;

  /** The longest {@link #formatTo} output: an 8-digit year, month, day and {@code " (BC)"}. */
  public static final int MAX_TEXT_BYTES = 19;

  /** Days from 0000-01-01 to 1970-01-01, as {@link LocalDate} counts them. */
  private static final long DAYS_0000_TO_1970 = 719_528;

  private static final byte[] BC_SUFFIX = " (BC)".getBytes(StandardCharsets.US_ASCII);

  private static final int[] NORMAL_DAYS = {0, 31, 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31};
  private static final int[] LEAP_DAYS = {0, 31, 29, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31};

  private DateParser() {}

  /**
   * Native {@code Date::fromCString}: the day count of a date string.
   *
   * @throws FunctionValueException with the native message when the string is not a date
   */
  public static int parse(byte[] utf8) {
    return parse(MemorySegment.ofArray(utf8), 0, utf8.length);
  }

  /**
   * Native {@code Date::fromCString} over the {@code length} UTF-8 bytes of {@code bytes} at {@code
   * offset}. Allocates nothing on success; the message is built only on failure. The range must lie
   * inside the segment.
   *
   * @throws FunctionValueException with the native message when the bytes are not a date
   * @throws IndexOutOfBoundsException if the range leaves the segment
   */
  public static int parse(MemorySegment bytes, long offset, int length) {
    int days = tryParse(bytes, offset, length);
    if (days == INVALID) {
      throw conversionFailure(bytes, offset, length);
    }
    return days;
  }

  /** The native conversion error of the {@code length} bytes of {@code bytes} at {@code offset}. */
  public static FunctionValueException conversionFailure(
      MemorySegment bytes, long offset, int length) {
    byte[] input = bytes.asSlice(offset, length).toArray(ValueLayout.JAVA_BYTE);
    return new FunctionValueException(
        "Error occurred during parsing date. Given: \""
            + new String(input, StandardCharsets.UTF_8)
            + "\". Expected format: (YYYY-MM-DD)");
  }

  /**
   * Native {@code Date::tryConvertDate} without trailing characters over a checked byte range, or
   * {@link #INVALID} when the bytes are not a date.
   *
   * @throws IndexOutOfBoundsException if the range leaves the segment
   */
  public static int tryParse(MemorySegment buf, long offset, int len) {
    checkRange(buf, offset, len);
    long prefix = parsePrefix(buf, offset, len);
    if (prefix == INVALID_PREFIX || (int) prefix != len) {
      return INVALID;
    }
    return (int) (prefix >> 32);
  }

  static void checkRange(MemorySegment buf, long offset, int len) {
    if (offset < 0 || len < 0 || offset > buf.byteSize() - len) {
      throw new IndexOutOfBoundsException(
          "byte range [" + offset + ", " + (offset + len) + ") outside " + buf.byteSize());
    }
  }

  /**
   * Native {@code Date::tryConvertDate} with trailing characters allowed, over a range the caller
   * has checked: the date after leading spaces, with the spaces after it consumed. Returns {@code
   * (days << 32) | end}, where {@code end} is the position after the consumed spaces relative to
   * {@code offset}, or {@link #INVALID_PREFIX}. Timestamp parsing continues at {@code end}.
   */
  static long parsePrefix(MemorySegment buf, long offset, int len) {
    if (len == 0) {
      return INVALID_PREFIX;
    }
    int pos = 0;
    while (pos < len && isSpace(byteAt(buf, offset, pos))) {
      pos++;
    }
    if (pos >= len || !isDigit(byteAt(buf, offset, pos))) {
      return INVALID_PREFIX;
    }
    int year = 0;
    for (; pos < len && isDigit(byteAt(buf, offset, pos)); pos++) {
      year = (byteAt(buf, offset, pos) - '0') + year * 10;
      if (year > MAX_YEAR) {
        // Native breaks before advancing, so the next digit is read as an invalid separator.
        break;
      }
    }
    if (pos >= len) {
      return INVALID_PREFIX;
    }
    byte separator = byteAt(buf, offset, pos++);
    if (separator != ' ' && separator != '-' && separator != '/' && separator != '\\') {
      return INVALID_PREFIX;
    }
    // Native Date::parseDoubleDigit, inlined twice: one or two digits.
    if (pos >= len || !isDigit(byteAt(buf, offset, pos))) {
      return INVALID_PREFIX;
    }
    int month = byteAt(buf, offset, pos++) - '0';
    if (pos < len && isDigit(byteAt(buf, offset, pos))) {
      month = (byteAt(buf, offset, pos++) - '0') + month * 10;
    }
    if (pos + 1 >= len || byteAt(buf, offset, pos++) != separator) {
      return INVALID_PREFIX;
    }
    if (!isDigit(byteAt(buf, offset, pos))) {
      return INVALID_PREFIX;
    }
    int day = byteAt(buf, offset, pos++) - '0';
    if (pos < len && isDigit(byteAt(buf, offset, pos))) {
      day = (byteAt(buf, offset, pos++) - '0') + day * 10;
    }
    while (pos < len && isSpace(byteAt(buf, offset, pos))) {
      pos++;
    }
    if (!isValid(year, month, day)) {
      return INVALID_PREFIX;
    }
    return ((long) epochDay(year, month, day) << 32) | pos;
  }

  private static byte byteAt(MemorySegment buf, long offset, int pos) {
    return buf.get(ValueLayout.JAVA_BYTE, offset + pos);
  }

  /**
   * Days since 1970-01-01 of a valid proleptic Gregorian date with a non-negative year; the
   * arithmetic of {@link LocalDate#toEpochDay()} without the object.
   */
  private static int epochDay(int year, int month, int day) {
    long y = year;
    long total = 365 * y + (y + 3) / 4 - (y + 99) / 100 + (y + 399) / 400;
    total += (367L * month - 362) / 12;
    total += day - 1;
    if (month > 2) {
      total--;
      if (!isLeapYear(year)) {
        total--;
      }
    }
    return (int) (total - DAYS_0000_TO_1970);
  }

  /** Native {@code Date::isValid}. */
  public static boolean isValid(int year, int month, int day) {
    if (month < 1 || month > 12 || year < MIN_YEAR || year > MAX_YEAR || day < 1) {
      return false;
    }
    return day <= (isLeapYear(year) ? LEAP_DAYS[month] : NORMAL_DAYS[month]);
  }

  /** Native {@code Date::isLeapYear}. */
  public static boolean isLeapYear(int year) {
    return year % 4 == 0 && (year % 100 != 0 || year % 400 == 0);
  }

  /**
   * Native {@code Date::toString}: zero-padded {@code YYYY-MM-DD} with a {@code " (BC)"} suffix.
   */
  public static String format(int days) {
    byte[] out = new byte[MAX_TEXT_BYTES];
    return new String(out, 0, formatTo(days, out, 0), StandardCharsets.US_ASCII);
  }

  /**
   * Writes native {@code Date::toString} of {@code days} as ASCII at {@code position} and returns
   * the position after it; allocates nothing. {@code out} needs {@link #MAX_TEXT_BYTES} bytes from
   * {@code position}. The civil date is {@link LocalDate#ofEpochDay}'s, computed without the
   * object.
   */
  public static int formatTo(int days, byte[] out, int position) {
    long shifted = days + DAYS_0000_TO_1970 - 60;
    long era = Math.floorDiv(shifted, 146_097);
    long dayOfEra = shifted - era * 146_097;
    long yearOfEra = (dayOfEra - dayOfEra / 1460 + dayOfEra / 36_524 - dayOfEra / 146_096) / 365;
    long dayOfYear = dayOfEra - (365 * yearOfEra + yearOfEra / 4 - yearOfEra / 100);
    long monthIndex = (5 * dayOfYear + 2) / 153;
    int day = (int) (dayOfYear - (153 * monthIndex + 2) / 5 + 1);
    int month = (int) (monthIndex < 10 ? monthIndex + 3 : monthIndex - 9);
    long year = yearOfEra + era * 400 + (month <= 2 ? 1 : 0);
    boolean bc = year <= 0;
    if (bc) {
      year = -year + 1;
    }
    int yearLength = 4;
    yearLength += year >= 10000 ? 1 : 0;
    yearLength += year >= 100000 ? 1 : 0;
    yearLength += year >= 1000000 ? 1 : 0;
    yearLength += year >= 10000000 ? 1 : 0;
    for (int i = yearLength - 1; i >= 0; i--) {
      out[position + i] = (byte) ('0' + year % 10);
      year /= 10;
    }
    position += yearLength;
    out[position++] = '-';
    position = writeTwoDigits(out, position, month);
    out[position++] = '-';
    position = writeTwoDigits(out, position, day);
    if (bc) {
      for (int i = 0; i < BC_SUFFIX.length; i++) {
        out[position++] = BC_SUFFIX[i];
      }
    }
    return position;
  }

  static int writeTwoDigits(byte[] out, int position, int value) {
    out[position] = (byte) ('0' + value / 10);
    out[position + 1] = (byte) ('0' + value % 10);
    return position + 2;
  }

  private static boolean isDigit(byte b) {
    return b >= '0' && b <= '9';
  }

  /** Native {@code StringUtils::isSpace}. */
  private static boolean isSpace(byte b) {
    return b == ' ' || b == '\t' || b == '\n' || b == 0x0b || b == '\f' || b == '\r';
  }
}
