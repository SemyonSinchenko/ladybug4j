package io.github.semyonsinchenko.ladybug4j.function.scalar;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;

/**
 * Port of {@code Date::fromCString}, {@code Date::tryConvertDate}, {@code Date::isValid}, and
 * {@code Date::toString} of Ladybug {@code v0.21.1}. A {@code DATE} value is the signed number of
 * days since 1970-01-01 in the proleptic Gregorian calendar, which the native cumulative-day tables
 * compute and {@link LocalDate#toEpochDay()} reproduces exactly within the native year range.
 *
 * <p>Parsing works on the UTF-8 bytes native receives: optional leading and trailing ASCII spaces
 * ({@code ' '}, tab, newline, vertical tab, form feed, carriage return), a run of year digits, a
 * separator out of space, {@code -}, {@code /}, or backslash, one or two month digits, the same
 * separator, and one or two day digits. Negative years and {@code BC} suffixes are rejected.
 */
public final class DateParser {

  /** Native {@code Date::MIN_YEAR}. */
  public static final int MIN_YEAR = -290307;

  /** Native {@code Date::MAX_YEAR}. */
  public static final int MAX_YEAR = 294247;

  private static final int[] NORMAL_DAYS = {0, 31, 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31};
  private static final int[] LEAP_DAYS = {0, 31, 29, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31};

  private DateParser() {}

  /**
   * Native {@code Date::fromCString}: the day count of a date string.
   *
   * @throws FunctionConversionException with the native message when the string is not a date
   */
  public static int parse(byte[] utf8) {
    int days = tryParse(utf8);
    if (days == Integer.MIN_VALUE) {
      throw new FunctionConversionException(
          "Error occurred during parsing date. Given: \""
              + new String(utf8, StandardCharsets.UTF_8)
              + "\". Expected format: (YYYY-MM-DD)");
    }
    return days;
  }

  /**
   * Native {@code Date::tryConvertDate} without trailing characters, or {@link Integer#MIN_VALUE}
   * when the bytes are not a date (no valid date reaches that day count).
   */
  static int tryParse(byte[] buf) {
    int len = buf.length;
    if (len == 0) {
      return Integer.MIN_VALUE;
    }
    int pos = 0;
    while (pos < len && isSpace(buf[pos])) {
      pos++;
    }
    if (pos >= len || !isDigit(buf[pos])) {
      return Integer.MIN_VALUE;
    }
    int year = 0;
    for (; pos < len && isDigit(buf[pos]); pos++) {
      year = (buf[pos] - '0') + year * 10;
      if (year > MAX_YEAR) {
        // Native breaks before advancing, so the next digit is read as an invalid separator.
        break;
      }
    }
    if (pos >= len) {
      return Integer.MIN_VALUE;
    }
    byte separator = buf[pos++];
    if (separator != ' ' && separator != '-' && separator != '/' && separator != '\\') {
      return Integer.MIN_VALUE;
    }
    int[] cursor = {pos};
    int month = parseDoubleDigit(buf, cursor);
    pos = cursor[0];
    if (month < 0 || pos + 1 >= len || buf[pos++] != separator) {
      return Integer.MIN_VALUE;
    }
    cursor[0] = pos;
    int day = parseDoubleDigit(buf, cursor);
    pos = cursor[0];
    if (day < 0) {
      return Integer.MIN_VALUE;
    }
    while (pos < len && isSpace(buf[pos])) {
      pos++;
    }
    if (pos < len || !isValid(year, month, day)) {
      return Integer.MIN_VALUE;
    }
    return Math.toIntExact(LocalDate.of(year, month, day).toEpochDay());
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

  /** Native {@code Date::parseDoubleDigit}: one or two digits, or -1. */
  private static int parseDoubleDigit(byte[] buf, int[] cursor) {
    int pos = cursor[0];
    if (pos < buf.length && isDigit(buf[pos])) {
      int result = buf[pos++] - '0';
      if (pos < buf.length && isDigit(buf[pos])) {
        result = (buf[pos++] - '0') + result * 10;
      }
      cursor[0] = pos;
      return result;
    }
    return -1;
  }

  private static boolean isDigit(byte b) {
    return b >= '0' && b <= '9';
  }

  /** Native {@code StringUtils::isSpace}. */
  private static boolean isSpace(byte b) {
    return b == ' ' || b == '\t' || b == '\n' || b == 0x0b || b == '\f' || b == '\r';
  }
}
