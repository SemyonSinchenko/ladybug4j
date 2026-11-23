package io.github.semyonsinchenko.ladybug4j.function.scalar;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.IntervalMath;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Ports of {@code Interval::fromCString} and {@code IntervalToStringCast} of Ladybug {@code
 * v0.22.1}. The parser accepts native's unit names, fractions and {@code hh:mm:ss} tail and rejects
 * negative text, so the text of a negative value does not parse back. The formatter is also defined
 * for {@code micros} at {@link Long#MIN_VALUE}, which native cannot negate.
 */
public final class IntervalText {

  private static final long MICROS_PER_MILLI = 1000;
  private static final long MICROS_PER_SECOND = 1_000_000;
  private static final long MICROS_PER_MINUTE = 60 * MICROS_PER_SECOND;
  private static final long MICROS_PER_HOUR = 60 * MICROS_PER_MINUTE;
  private static final long MICROS_PER_DAY = 24 * MICROS_PER_HOUR;
  private static final int MONTHS_PER_YEAR = 12;
  private static final int MONTHS_PER_QUARTER = 3;
  private static final int MONTHS_PER_DECADE = 120;
  private static final int MONTHS_PER_CENTURY = 1200;
  private static final int MONTHS_PER_MILLENNIUM = 12000;
  private static final int DAYS_PER_MONTH = 30;
  private static final int DAYS_PER_WEEK = 7;
  private static final int MAX_HOUR_DIGITS = 9;

  /** A parsed interval's three fields. */
  public record Parsed(int months, int days, long micros) {}

  /** Native's {@code DatePartSpecifier} values that an interval accepts, plus {@code DOW}. */
  private enum Unit {
    MILLENNIUM,
    CENTURY,
    DECADE,
    YEAR,
    QUARTER,
    MONTH,
    WEEK,
    DAY,
    HOUR,
    MINUTE,
    SECOND,
    MILLISECOND,
    MICROSECOND,
    DAY_OF_WEEK
  }

  private IntervalText() {}

  /**
   * Native {@code Interval::fromCString} over UTF-8 bytes.
   *
   * @throws FunctionValueException with native's message and exception class
   */
  public static Parsed parse(byte[] text) {
    if (text.length == 0) {
      throw new FunctionValueException(
          "Error occurred during parsing interval. Given empty string.");
    }
    Fields fields = new Fields();
    int position = text[0] == '@' ? 1 : 0;
    boolean found = false;
    while (true) {
      while (position < text.length && isSpace(text[position])) {
        position++;
      }
      if (position >= text.length) {
        break;
      }
      if (!isDigit(text[position])) {
        throw malformed(text);
      }
      int start = position;
      while (position < text.length && isDigit(text[position])) {
        position++;
      }
      if (position < text.length && text[position] == ':') {
        fields.micros += parseTime(text, start);
        found = true;
        break;
      }
      // Digits that run to the end have no unit, and native reports that before reading them.
      if (position >= text.length) {
        throw missingField();
      }
      long number = parseNumber(text, start, position);
      long fraction = 0;
      if (text[position] == '.') {
        int scale = 100_000;
        for (position++; position < text.length && isDigit(text[position]); position++) {
          fraction += (text[position] - '0') * (long) scale;
          scale /= 10;
        }
      }
      while (position < text.length && isSpace(text[position])) {
        position++;
      }
      int unitStart = position;
      while (position < text.length && !isSpace(text[position])) {
        position++;
      }
      if (unitStart == position) {
        throw missingField();
      }
      String specifier = new String(text, unitStart, position - unitStart, StandardCharsets.UTF_8);
      apply(fields, unitOf(specifier), specifier, number, fraction);
      found = true;
    }
    if (!found) {
      throw malformed(text);
    }
    return new Parsed(fields.months, fields.days, fields.micros);
  }

  /** The running fields of one parse. */
  private static final class Fields {
    private int months;
    private int days;
    private long micros;
  }

  private static void apply(Fields fields, Unit unit, String text, long number, long fraction) {
    switch (unit) {
      case MILLENNIUM ->
          fields.months = addInt(fields.months, number, MONTHS_PER_MILLENNIUM, fraction);
      case CENTURY -> fields.months = addInt(fields.months, number, MONTHS_PER_CENTURY, fraction);
      case DECADE -> fields.months = addInt(fields.months, number, MONTHS_PER_DECADE, fraction);
      case YEAR -> fields.months = addInt(fields.months, number, MONTHS_PER_YEAR, fraction);
      case QUARTER -> {
        fields.months = addInt(fields.months, number, MONTHS_PER_QUARTER, fraction);
        long monthFraction = fraction * MONTHS_PER_QUARTER % MICROS_PER_SECOND;
        fields.days = addInt(fields.days, 0, DAYS_PER_MONTH, monthFraction);
      }
      case MONTH -> {
        fields.months = addInt(fields.months, number, 1, 0);
        fields.days = addInt(fields.days, 0, DAYS_PER_MONTH, fraction);
      }
      case DAY -> {
        fields.days = addInt(fields.days, number, 1, 0);
        fields.micros = addLong(fields.micros, 0, MICROS_PER_DAY, fraction);
      }
      case WEEK -> {
        fields.days = addInt(fields.days, number, DAYS_PER_WEEK, fraction);
        long dayFraction = fraction * DAYS_PER_WEEK % MICROS_PER_SECOND;
        fields.micros = addLong(fields.micros, 0, MICROS_PER_DAY, dayFraction);
      }
      case HOUR -> fields.micros = addLong(fields.micros, number, MICROS_PER_HOUR, fraction);
      case MINUTE -> fields.micros = addLong(fields.micros, number, MICROS_PER_MINUTE, fraction);
      case SECOND -> fields.micros = addLong(fields.micros, number, MICROS_PER_SECOND, fraction);
      case MILLISECOND ->
          fields.micros = addLong(fields.micros, number, MICROS_PER_MILLI, fraction);
      // Native rounds the fraction with a plain int64 addition.
      case MICROSECOND ->
          fields.micros = addLong(fields.micros, number + fraction * 2 / MICROS_PER_SECOND, 1, 0);
      case DAY_OF_WEEK ->
          throw new FunctionValueException("Unrecognized interval specifier string: " + text + ".");
    }
  }

  /** Native {@code intervalTryAddition<int32_t>}. */
  private static int addInt(int target, long input, long multiplier, long fraction) {
    int result = addIntPart(target, multipliedPart(input, multiplier), "Interval value");
    if (fraction != 0) {
      result = addIntPart(result, fraction * multiplier / MICROS_PER_SECOND, "Interval fraction");
    }
    return result;
  }

  private static int addIntPart(int target, long addition, String what) {
    if (addition != (int) addition) {
      throw FunctionValueException.overflow("Value " + addition + " is not within INT32 range");
    }
    long sum = (long) target + addition;
    if (sum != (int) sum) {
      throw FunctionValueException.overflow(what + " is out of range");
    }
    return (int) sum;
  }

  /** Native {@code intervalTryAddition<int64_t>}. */
  private static long addLong(long target, long input, long multiplier, long fraction) {
    long result = addLongPart(target, multipliedPart(input, multiplier), "Interval value");
    if (fraction != 0) {
      result = addLongPart(result, fraction * multiplier / MICROS_PER_SECOND, "Interval fraction");
    }
    return result;
  }

  private static long addLongPart(long target, long addition, String what) {
    long sum = target + addition;
    if (((target ^ sum) & (addition ^ sum)) < 0) {
      throw FunctionValueException.overflow(what + " is out of range");
    }
    return sum;
  }

  private static long multipliedPart(long input, long multiplier) {
    long product = input * multiplier;
    if (Math.multiplyHigh(input, multiplier) != product >> 63) {
      throw FunctionValueException.overflow("Interval value is out of range");
    }
    return product;
  }

  private static long parseNumber(byte[] text, int start, int end) {
    long value = 0;
    for (int i = start; i < end; i++) {
      int digit = text[i] - '0';
      if (value > (Long.MAX_VALUE - digit) / 10) {
        throw new FunctionValueException(
            "Cast failed. Could not convert \""
                + new String(text, start, end - start, StandardCharsets.UTF_8)
                + "\" to INT64.");
      }
      value = value * 10 + digit;
    }
    return value;
  }

  /** Native {@code Time::tryConvertInterval} over the text from {@code start}. */
  private static long parseTime(byte[] text, int start) {
    int position = start;
    long hours = 0;
    while (position < text.length && isDigit(text[position])) {
      if (position - start >= MAX_HOUR_DIGITS) {
        throw malformedTime(text, start);
      }
      hours = hours * 10 + (text[position++] - '0');
    }
    if (position >= text.length || text[position++] != ':') {
      throw malformedTime(text, start);
    }
    int minuteEnd = twoDigitEnd(text, position);
    if (minuteEnd == position) {
      throw malformedTime(text, start);
    }
    int minutes = twoDigitValue(text, position, minuteEnd);
    position = minuteEnd;
    if (minutes >= 60 || position >= text.length || text[position++] != ':') {
      throw malformedTime(text, start);
    }
    int secondEnd = twoDigitEnd(text, position);
    if (secondEnd == position) {
      throw malformedTime(text, start);
    }
    int seconds = twoDigitValue(text, position, secondEnd);
    position = secondEnd;
    if (seconds >= 60) {
      throw malformedTime(text, start);
    }
    long fraction = 0;
    if (position < text.length && text[position] == '.') {
      int scale = 100_000;
      for (position++; position < text.length && isDigit(text[position]); position++) {
        fraction += (text[position] - '0') * (long) scale;
        scale /= 10;
      }
    }
    while (position < text.length && isSpace(text[position])) {
      position++;
    }
    if (position < text.length) {
      throw malformedTime(text, start);
    }
    return ((hours * 60 + minutes) * 60 + seconds) * MICROS_PER_SECOND + fraction;
  }

  private static int twoDigitEnd(byte[] text, int position) {
    int end = position;
    while (end < text.length && end < position + 2 && isDigit(text[end])) {
      end++;
    }
    return end;
  }

  private static int twoDigitValue(byte[] text, int start, int end) {
    int value = 0;
    for (int i = start; i < end; i++) {
      value = value * 10 + (text[i] - '0');
    }
    return value;
  }

  private static Unit unitOf(String specifier) {
    String lower = specifier.toLowerCase(Locale.ROOT);
    return switch (lower) {
      case "year", "yr", "y", "years", "yrs" -> Unit.YEAR;
      case "month", "mon", "months", "mons" -> Unit.MONTH;
      case "day", "days", "d", "dayofmonth" -> Unit.DAY;
      case "decade", "dec", "decades", "decs" -> Unit.DECADE;
      case "century", "cent", "centuries", "c" -> Unit.CENTURY;
      case "millennium", "mil", "millenniums", "millennia", "mils", "millenium", "milleniums" ->
          Unit.MILLENNIUM;
      case "microseconds", "microsecond", "us", "usec", "usecs", "usecond", "useconds" ->
          Unit.MICROSECOND;
      case "milliseconds", "millisecond", "ms", "msec", "msecs", "msecond", "mseconds" ->
          Unit.MILLISECOND;
      case "second", "sec", "seconds", "secs", "s" -> Unit.SECOND;
      case "minute", "min", "minutes", "mins", "m" -> Unit.MINUTE;
      case "hour", "hr", "hours", "hrs", "h" -> Unit.HOUR;
      case "week", "weeks", "w", "weekofyear" -> Unit.WEEK;
      case "dow", "dayofweek" -> Unit.DAY_OF_WEEK;
      case "quarter", "quarters" -> Unit.QUARTER;
      default ->
          throw new FunctionValueException(
              "Unrecognized interval specifier string: " + lower + ".");
    };
  }

  private static FunctionValueException malformed(byte[] text) {
    return new FunctionValueException(
        "Error occurred during parsing interval. Given: \""
            + new String(text, StandardCharsets.UTF_8)
            + "\".");
  }

  private static FunctionValueException missingField() {
    return new FunctionValueException(
        "Error occurred during parsing interval. Field name is missing.");
  }

  private static FunctionValueException malformedTime(byte[] text, int start) {
    return new FunctionValueException(
        "Error occurred during parsing time. Given: \""
            + new String(text, start, text.length - start, StandardCharsets.UTF_8)
            + "\".");
  }

  private static boolean isDigit(byte value) {
    return value >= '0' && value <= '9';
  }

  private static boolean isSpace(byte value) {
    return value == ' ' || (value >= '\t' && value <= '\r');
  }

  /** The text of a {@code TIMESTAMP} operand in an error message. */
  public static String formatTimestamp(long micros) {
    return TimestampText.format(LogicalTypeId.TIMESTAMP, micros);
  }

  /** The text of an interval held as its two execution words. */
  public static String format(long word0, long micros) {
    return format(IntervalMath.months(word0), IntervalMath.days(word0), micros);
  }

  /**
   * The range error of {@code <left> <operator> <right>}, naming {@code target}: {@code INTERVAL},
   * {@code DATE} or {@code TIMESTAMP}. Operands are native value text in written order.
   */
  public static FunctionValueException rangeFailure(
      String left, String operator, String right, String target) {
    return FunctionValueException.overflow(
        "Value " + left + " " + operator + " " + right + " is not within " + target + " range.");
  }

  /**
   * The failure of a date step from day {@code date} by {@code months}: native's message when the
   * month step leaves the year range, else {@link #rangeFailure} naming {@code target}.
   */
  public static FunctionValueException dateStepFailure(
      int date, long months, String left, String operator, String right, String target) {
    if (IntervalMath.monthStepFails(date, months)) {
      return new FunctionValueException(
          "Date out of range: "
              + IntervalMath.monthStepYear(date, months)
              + "-"
              + IntervalMath.monthStepMonth(date, months)
              + "-"
              + IntervalMath.monthStepDay(date, months)
              + ".");
    }
    return rangeFailure(left, operator, right, target);
  }

  /** Native's text of a value, such as {@code 1 year 2 months 3 days 04:05:06.5}. */
  public static String format(int months, int days, long micros) {
    StringBuilder out = new StringBuilder(70);
    if (months != 0) {
      int years = months / MONTHS_PER_YEAR;
      appendPart(out, years, " year");
      appendPart(out, months - years * MONTHS_PER_YEAR, " month");
    }
    appendPart(out, days, " day");
    if (micros != 0) {
      if (!out.isEmpty()) {
        out.append(' ');
      }
      appendTime(out, micros);
    } else if (out.isEmpty()) {
      out.append("00:00:00");
    }
    return out.toString();
  }

  private static void appendPart(StringBuilder out, int value, String name) {
    if (value == 0) {
      return;
    }
    if (!out.isEmpty()) {
      out.append(' ');
    }
    out.append(value).append(name);
    if (value != 1) {
      out.append('s');
    }
  }

  private static void appendTime(StringBuilder out, long micros) {
    if (micros < 0) {
      out.append('-');
    }
    // The magnitude of Long.MIN_VALUE is 2^63 as an unsigned value.
    long magnitude = micros < 0 ? -micros : micros;
    long hours = Long.divideUnsigned(magnitude, MICROS_PER_HOUR);
    long rest = Long.remainderUnsigned(magnitude, MICROS_PER_HOUR);
    if (hours < 10) {
      out.append('0');
    }
    out.append(hours).append(':');
    appendTwoDigits(out, rest / MICROS_PER_MINUTE);
    out.append(':');
    rest %= MICROS_PER_MINUTE;
    appendTwoDigits(out, rest / MICROS_PER_SECOND);
    long fraction = rest % MICROS_PER_SECOND;
    if (fraction != 0) {
      String digits = Long.toString(MICROS_PER_SECOND + fraction).substring(1);
      int end = digits.length();
      while (digits.charAt(end - 1) == '0') {
        end--;
      }
      out.append('.').append(digits, 0, end);
    }
  }

  private static void appendTwoDigits(StringBuilder out, long value) {
    out.append((char) ('0' + value / 10)).append((char) ('0' + value % 10));
  }
}
