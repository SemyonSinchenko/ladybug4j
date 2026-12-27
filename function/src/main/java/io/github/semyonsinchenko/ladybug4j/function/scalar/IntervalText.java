package io.github.semyonsinchenko.ladybug4j.function.scalar;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.IntervalMath;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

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

  /** The positions of the fields {@link #parseInto} writes. */
  public static final int MONTHS = 0;

  public static final int DAYS = 1;
  public static final int MICROS = 2;
  public static final int FIELD_COUNT = 3;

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

  private static final byte[][] UNIT_NAMES;
  private static final Unit[] UNIT_VALUES;

  static {
    TreeMap<String, Unit> names = unitNames();
    UNIT_NAMES = new byte[names.size()][];
    UNIT_VALUES = new Unit[names.size()];
    int next = 0;
    for (Map.Entry<String, Unit> entry : names.entrySet()) {
      UNIT_NAMES[next] = entry.getKey().getBytes(StandardCharsets.US_ASCII);
      UNIT_VALUES[next++] = entry.getValue();
    }
  }

  private IntervalText() {}

  /**
   * Native {@code Interval::fromCString} over UTF-8 bytes.
   *
   * @throws FunctionValueException with native's message and exception class
   */
  public static Parsed parse(byte[] text) {
    long[] fields = new long[FIELD_COUNT];
    parseInto(text, text.length, fields);
    return new Parsed((int) fields[MONTHS], (int) fields[DAYS], fields[MICROS]);
  }

  /**
   * {@link #parse} over the first {@code length} bytes of {@code text}, without allocation unless
   * it fails. {@code fields} receives the months, days and micros at {@link #MONTHS}, {@link #DAYS}
   * and {@link #MICROS}.
   *
   * @throws FunctionValueException with native's message and exception class
   */
  public static void parseInto(byte[] text, int length, long[] fields) {
    if (length == 0) {
      throw new FunctionValueException(
          "Error occurred during parsing interval. Given empty string.");
    }
    fields[MONTHS] = 0;
    fields[DAYS] = 0;
    fields[MICROS] = 0;
    int position = text[0] == '@' ? 1 : 0;
    boolean found = false;
    while (true) {
      while (position < length && isSpace(text[position])) {
        position++;
      }
      if (position >= length) {
        break;
      }
      if (!isDigit(text[position])) {
        throw malformed(text, length);
      }
      int start = position;
      while (position < length && isDigit(text[position])) {
        position++;
      }
      if (position < length && text[position] == ':') {
        fields[MICROS] += parseTime(text, length, start);
        found = true;
        break;
      }
      // Digits that run to the end have no unit, and native reports that before reading them.
      if (position >= length) {
        throw missingField();
      }
      long number = parseNumber(text, start, position);
      long fraction = 0;
      if (text[position] == '.') {
        int scale = 100_000;
        for (position++; position < length && isDigit(text[position]); position++) {
          fraction += (text[position] - '0') * (long) scale;
          scale /= 10;
        }
      }
      while (position < length && isSpace(text[position])) {
        position++;
      }
      int unitStart = position;
      while (position < length && !isSpace(text[position])) {
        position++;
      }
      if (unitStart == position) {
        throw missingField();
      }
      Unit unit = unitOf(text, unitStart, position);
      apply(fields, unit, text, unitStart, position, number, fraction);
      found = true;
    }
    if (!found) {
      throw malformed(text, length);
    }
  }

  private static void apply(
      long[] fields, Unit unit, byte[] text, int start, int end, long number, long fraction) {
    switch (unit) {
      case MILLENNIUM ->
          fields[MONTHS] = addInt((int) fields[MONTHS], number, MONTHS_PER_MILLENNIUM, fraction);
      case CENTURY ->
          fields[MONTHS] = addInt((int) fields[MONTHS], number, MONTHS_PER_CENTURY, fraction);
      case DECADE ->
          fields[MONTHS] = addInt((int) fields[MONTHS], number, MONTHS_PER_DECADE, fraction);
      case YEAR -> fields[MONTHS] = addInt((int) fields[MONTHS], number, MONTHS_PER_YEAR, fraction);
      case QUARTER -> {
        fields[MONTHS] = addInt((int) fields[MONTHS], number, MONTHS_PER_QUARTER, fraction);
        long monthFraction = fraction * MONTHS_PER_QUARTER % MICROS_PER_SECOND;
        fields[DAYS] = addInt((int) fields[DAYS], 0, DAYS_PER_MONTH, monthFraction);
      }
      case MONTH -> {
        fields[MONTHS] = addInt((int) fields[MONTHS], number, 1, 0);
        fields[DAYS] = addInt((int) fields[DAYS], 0, DAYS_PER_MONTH, fraction);
      }
      case DAY -> {
        fields[DAYS] = addInt((int) fields[DAYS], number, 1, 0);
        fields[MICROS] = addLong(fields[MICROS], 0, MICROS_PER_DAY, fraction);
      }
      case WEEK -> {
        fields[DAYS] = addInt((int) fields[DAYS], number, DAYS_PER_WEEK, fraction);
        long dayFraction = fraction * DAYS_PER_WEEK % MICROS_PER_SECOND;
        fields[MICROS] = addLong(fields[MICROS], 0, MICROS_PER_DAY, dayFraction);
      }
      case HOUR -> fields[MICROS] = addLong(fields[MICROS], number, MICROS_PER_HOUR, fraction);
      case MINUTE -> fields[MICROS] = addLong(fields[MICROS], number, MICROS_PER_MINUTE, fraction);
      case SECOND -> fields[MICROS] = addLong(fields[MICROS], number, MICROS_PER_SECOND, fraction);
      case MILLISECOND ->
          fields[MICROS] = addLong(fields[MICROS], number, MICROS_PER_MILLI, fraction);
      // Native rounds the fraction with a plain int64 addition.
      case MICROSECOND ->
          fields[MICROS] = addLong(fields[MICROS], number + fraction * 2 / MICROS_PER_SECOND, 1, 0);
      case DAY_OF_WEEK ->
          throw new FunctionValueException(
              "Unrecognized interval specifier string: "
                  + new String(text, start, end - start, StandardCharsets.UTF_8)
                  + ".");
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
  private static long parseTime(byte[] text, int length, int start) {
    int position = start;
    long hours = 0;
    while (position < length && isDigit(text[position])) {
      if (position - start >= MAX_HOUR_DIGITS) {
        throw malformedTime(text, length, start);
      }
      hours = hours * 10 + (text[position++] - '0');
    }
    if (position >= length || text[position++] != ':') {
      throw malformedTime(text, length, start);
    }
    int minuteEnd = twoDigitEnd(text, length, position);
    if (minuteEnd == position) {
      throw malformedTime(text, length, start);
    }
    int minutes = twoDigitValue(text, position, minuteEnd);
    position = minuteEnd;
    if (minutes >= 60 || position >= length || text[position++] != ':') {
      throw malformedTime(text, length, start);
    }
    int secondEnd = twoDigitEnd(text, length, position);
    if (secondEnd == position) {
      throw malformedTime(text, length, start);
    }
    int seconds = twoDigitValue(text, position, secondEnd);
    position = secondEnd;
    if (seconds >= 60) {
      throw malformedTime(text, length, start);
    }
    long fraction = 0;
    if (position < length && text[position] == '.') {
      int scale = 100_000;
      for (position++; position < length && isDigit(text[position]); position++) {
        fraction += (text[position] - '0') * (long) scale;
        scale /= 10;
      }
    }
    while (position < length && isSpace(text[position])) {
      position++;
    }
    if (position < length) {
      throw malformedTime(text, length, start);
    }
    return ((hours * 60 + minutes) * 60 + seconds) * MICROS_PER_SECOND + fraction;
  }

  private static int twoDigitEnd(byte[] text, int length, int position) {
    int end = position;
    while (end < length && end < position + 2 && isDigit(text[end])) {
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

  /** The unit of the bytes, in ASCII case-insensitive order, as native's lower-casing reads it. */
  private static Unit unitOf(byte[] text, int start, int end) {
    int low = 0;
    int high = UNIT_NAMES.length - 1;
    while (low <= high) {
      int middle = (low + high) >>> 1;
      int order = compareLower(text, start, end, UNIT_NAMES[middle]);
      if (order == 0) {
        return UNIT_VALUES[middle];
      }
      if (order < 0) {
        high = middle - 1;
      } else {
        low = middle + 1;
      }
    }
    throw new FunctionValueException(
        "Unrecognized interval specifier string: "
            + new String(text, start, end - start, StandardCharsets.UTF_8).toLowerCase(Locale.ROOT)
            + ".");
  }

  private static int compareLower(byte[] text, int start, int end, byte[] name) {
    int length = end - start;
    for (int i = 0; i < Math.min(length, name.length); i++) {
      byte value = text[start + i];
      int lower = value >= 'A' && value <= 'Z' ? value + 32 : value & 0xFF;
      if (lower != name[i]) {
        return lower - name[i];
      }
    }
    return length - name.length;
  }

  private static TreeMap<String, Unit> unitNames() {
    TreeMap<String, Unit> names = new TreeMap<>();
    addUnit(names, Unit.YEAR, "year", "yr", "y", "years", "yrs");
    addUnit(names, Unit.MONTH, "month", "mon", "months", "mons");
    addUnit(names, Unit.DAY, "day", "days", "d", "dayofmonth");
    addUnit(names, Unit.DECADE, "decade", "dec", "decades", "decs");
    addUnit(names, Unit.CENTURY, "century", "cent", "centuries", "c");
    addUnit(
        names,
        Unit.MILLENNIUM,
        "millennium",
        "mil",
        "millenniums",
        "millennia",
        "mils",
        "millenium",
        "milleniums");
    addUnit(
        names,
        Unit.MICROSECOND,
        "microseconds",
        "microsecond",
        "us",
        "usec",
        "usecs",
        "usecond",
        "useconds");
    addUnit(
        names,
        Unit.MILLISECOND,
        "milliseconds",
        "millisecond",
        "ms",
        "msec",
        "msecs",
        "msecond",
        "mseconds");
    addUnit(names, Unit.SECOND, "second", "sec", "seconds", "secs", "s");
    addUnit(names, Unit.MINUTE, "minute", "min", "minutes", "mins", "m");
    addUnit(names, Unit.HOUR, "hour", "hr", "hours", "hrs", "h");
    addUnit(names, Unit.WEEK, "week", "weeks", "w", "weekofyear");
    addUnit(names, Unit.DAY_OF_WEEK, "dow", "dayofweek");
    addUnit(names, Unit.QUARTER, "quarter", "quarters");
    return names;
  }

  private static void addUnit(TreeMap<String, Unit> names, Unit unit, String... spellings) {
    for (String spelling : spellings) {
      names.put(spelling, unit);
    }
  }

  private static FunctionValueException malformed(byte[] text, int length) {
    return new FunctionValueException(
        "Error occurred during parsing interval. Given: \""
            + new String(text, 0, length, StandardCharsets.UTF_8)
            + "\".");
  }

  private static FunctionValueException missingField() {
    return new FunctionValueException(
        "Error occurred during parsing interval. Field name is missing.");
  }

  private static FunctionValueException malformedTime(byte[] text, int length, int start) {
    return new FunctionValueException(
        "Error occurred during parsing time. Given: \""
            + new String(text, start, length - start, StandardCharsets.UTF_8)
            + "\".");
  }

  private static boolean isDigit(byte value) {
    return value >= '0' && value <= '9';
  }

  private static boolean isSpace(byte value) {
    return value == ' ' || (value >= '\t' && value <= '\r');
  }

  private static final byte[] YEAR_NAME = " year".getBytes(StandardCharsets.US_ASCII);
  private static final byte[] MONTH_NAME = " month".getBytes(StandardCharsets.US_ASCII);
  private static final byte[] DAY_NAME = " day".getBytes(StandardCharsets.US_ASCII);
  private static final byte[] ZERO_TIME = "00:00:00".getBytes(StandardCharsets.US_ASCII);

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

  /** Native's text of a value into {@code out}, of at least 96 bytes; returns its length. */
  public static int formatTo(long word0, long micros, byte[] out) {
    int months = IntervalMath.months(word0);
    int days = IntervalMath.days(word0);
    int at = 0;
    if (months != 0) {
      int years = months / MONTHS_PER_YEAR;
      at = partTo(out, at, years, YEAR_NAME);
      at = partTo(out, at, months - years * MONTHS_PER_YEAR, MONTH_NAME);
    }
    at = partTo(out, at, days, DAY_NAME);
    if (micros != 0) {
      if (at != 0) {
        out[at++] = ' ';
      }
      at = timeTo(out, at, micros);
    } else if (at == 0) {
      System.arraycopy(ZERO_TIME, 0, out, 0, ZERO_TIME.length);
      at = ZERO_TIME.length;
    }
    return at;
  }

  private static int partTo(byte[] out, int at, int value, byte[] name) {
    if (value == 0) {
      return at;
    }
    if (at != 0) {
      out[at++] = ' ';
    }
    at = longTo(out, at, value);
    System.arraycopy(name, 0, out, at, name.length);
    at += name.length;
    if (value != 1) {
      out[at++] = 's';
    }
    return at;
  }

  private static int timeTo(byte[] out, int at, long micros) {
    if (micros < 0) {
      out[at++] = '-';
    }
    long magnitude = micros < 0 ? -micros : micros;
    long hours = Long.divideUnsigned(magnitude, MICROS_PER_HOUR);
    long rest = Long.remainderUnsigned(magnitude, MICROS_PER_HOUR);
    if (hours < 10) {
      out[at++] = '0';
    }
    at = longTo(out, at, hours);
    out[at++] = ':';
    at = twoDigitsTo(out, at, rest / MICROS_PER_MINUTE);
    out[at++] = ':';
    rest %= MICROS_PER_MINUTE;
    at = twoDigitsTo(out, at, rest / MICROS_PER_SECOND);
    long fraction = rest % MICROS_PER_SECOND;
    if (fraction != 0) {
      out[at++] = '.';
      long divisor = MICROS_PER_SECOND / 10;
      while (fraction != 0) {
        out[at++] = (byte) ('0' + fraction / divisor);
        fraction %= divisor;
        divisor /= 10;
      }
    }
    return at;
  }

  private static int twoDigitsTo(byte[] out, int at, long value) {
    out[at] = (byte) ('0' + value / 10);
    out[at + 1] = (byte) ('0' + value % 10);
    return at + 2;
  }

  private static int longTo(byte[] out, int at, long value) {
    if (value < 0) {
      out[at++] = '-';
    }
    int digits = 1;
    for (long rest = value / 10; rest != 0; rest /= 10) {
      digits++;
    }
    long rest = value;
    for (int i = digits - 1; i >= 0; i--) {
      out[at + i] = (byte) ('0' + Math.abs(rest % 10));
      rest /= 10;
    }
    return at + digits;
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
