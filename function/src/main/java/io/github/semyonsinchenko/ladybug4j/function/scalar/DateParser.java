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

  /** Days from 0000-01-01 to 1970-01-01, as {@link LocalDate} counts them. */
  private static final long DAYS_0000_TO_1970 = 719_528;

  private static final int[] NORMAL_DAYS = {0, 31, 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31};
  private static final int[] LEAP_DAYS = {0, 31, 29, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31};

  private DateParser() {}

  /**
   * Native {@code Date::fromCString}: the day count of a date string.
   *
   * @throws FunctionConversionException with the native message when the string is not a date
   */
  public static int parse(byte[] utf8) {
    return parse(MemorySegment.ofArray(utf8), 0, utf8.length);
  }

  /**
   * Native {@code Date::fromCString} over the {@code length} UTF-8 bytes of {@code bytes} at {@code
   * offset}. Allocates nothing on success; the message is built only on failure. The range must lie
   * inside the segment.
   *
   * @throws FunctionConversionException with the native message when the bytes are not a date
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
  public static FunctionConversionException conversionFailure(
      MemorySegment bytes, long offset, int length) {
    byte[] input = bytes.asSlice(offset, length).toArray(ValueLayout.JAVA_BYTE);
    return new FunctionConversionException(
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
    if (offset < 0 || len < 0 || offset > buf.byteSize() - len) {
      throw new IndexOutOfBoundsException(
          "byte range [" + offset + ", " + (offset + len) + ") outside " + buf.byteSize());
    }
    if (len == 0) {
      return INVALID;
    }
    int pos = 0;
    while (pos < len && isSpace(byteAt(buf, offset, pos))) {
      pos++;
    }
    if (pos >= len || !isDigit(byteAt(buf, offset, pos))) {
      return INVALID;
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
      return INVALID;
    }
    byte separator = byteAt(buf, offset, pos++);
    if (separator != ' ' && separator != '-' && separator != '/' && separator != '\\') {
      return INVALID;
    }
    // Native Date::parseDoubleDigit, inlined twice: one or two digits.
    if (pos >= len || !isDigit(byteAt(buf, offset, pos))) {
      return INVALID;
    }
    int month = byteAt(buf, offset, pos++) - '0';
    if (pos < len && isDigit(byteAt(buf, offset, pos))) {
      month = (byteAt(buf, offset, pos++) - '0') + month * 10;
    }
    if (pos + 1 >= len || byteAt(buf, offset, pos++) != separator) {
      return INVALID;
    }
    if (!isDigit(byteAt(buf, offset, pos))) {
      return INVALID;
    }
    int day = byteAt(buf, offset, pos++) - '0';
    if (pos < len && isDigit(byteAt(buf, offset, pos))) {
      day = (byteAt(buf, offset, pos++) - '0') + day * 10;
    }
    while (pos < len && isSpace(byteAt(buf, offset, pos))) {
      pos++;
    }
    if (pos < len || !isValid(year, month, day)) {
      return INVALID;
    }
    return epochDay(year, month, day);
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
    LocalDate date = LocalDate.ofEpochDay(days);
    long year = date.getYear();
    boolean bc = year <= 0;
    if (bc) {
      year = -year + 1;
    }
    int yearLength = 4;
    yearLength += year >= 10000 ? 1 : 0;
    yearLength += year >= 100000 ? 1 : 0;
    yearLength += year >= 1000000 ? 1 : 0;
    yearLength += year >= 10000000 ? 1 : 0;
    StringBuilder out = new StringBuilder();
    String digits = Long.toString(year);
    out.append("0".repeat(Math.max(0, yearLength - digits.length()))).append(digits);
    appendTwoDigits(out.append('-'), date.getMonthValue());
    appendTwoDigits(out.append('-'), date.getDayOfMonth());
    return bc ? out.append(" (BC)").toString() : out.toString();
  }

  private static void appendTwoDigits(StringBuilder out, int value) {
    out.append(value < 10 ? "0" : "").append(value);
  }

  private static boolean isDigit(byte b) {
    return b >= '0' && b <= '9';
  }

  /** Native {@code StringUtils::isSpace}. */
  private static boolean isSpace(byte b) {
    return b == ' ' || b == '\t' || b == '\n' || b == 0x0b || b == '\f' || b == '\r';
  }
}
