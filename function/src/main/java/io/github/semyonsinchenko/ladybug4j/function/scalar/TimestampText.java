package io.github.semyonsinchenko.ladybug4j.function.scalar;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;

/**
 * Native timestamp text of Ladybug {@code v0.22.1}: the string parsers {@code
 * Timestamp::fromCStringLocal} (TIMESTAMP) and {@code Timestamp::tryConvertTimestamp} (the other
 * four types), and the value text of {@code TypeUtils::toString}. Every type applies a UTC offset
 * in the text; native's TIMESTAMP parser ignores it, a recorded divergence (change 135.17, D14), so
 * the parsers differ only in TIMESTAMP's acceptance of a date followed by a lone separator. A
 * timestamp value is a signed count since 1970-01-01 00:00:00 UTC in its type's unit: µs for
 * TIMESTAMP and TIMESTAMP_TZ, s, ms or ns for the others.
 *
 * <p>The date part is {@link DateParser}'s. Parsing works on the UTF-8 bytes native receives and
 * allocates nothing on success. Native wraps where a parsed value leaves the {@code INT64} range;
 * here such a string fails with native's parse message, and a TIMESTAMP_NS value whose scaling
 * overflows fails with the multiplication message (change 124, design I3 and I4). Formatting
 * converts to µs with native's wrapping multiplication, so every stored value prints as native
 * prints it.
 */
public final class TimestampText {

  /**
   * The version of the parsing and formatting semantics; any behavior change bumps it, so generated
   * stages that call this class are compiled again.
   */
  public static final int SEMANTICS_VERSION = 2;

  /**
   * {@link #tryParse}'s result for bytes the type's parser rejects, or whose value leaves the
   * {@code INT64} range. No parsed value reaches it: the smallest parsed µs value is about {@code
   * -6.2e16}, and a scaled ns value is a multiple of 1000.
   */
  public static final long INVALID = Long.MIN_VALUE;

  /** {@link #tryParse}'s result when a TIMESTAMP_NS value's µs → ns scaling overflows. */
  public static final long NANOS_OVERFLOW = Long.MIN_VALUE + 1;

  /** The longest {@link #formatTo} output, with headroom: date, time, fraction and {@code +00}. */
  public static final int MAX_TEXT_BYTES = 40;

  public static final long MICROS_PER_MILLI = 1000;
  public static final long MICROS_PER_SECOND = 1_000_000;
  public static final long MICROS_PER_DAY = 86_400_000_000L;
  public static final long NANOS_PER_MICRO = 1000;
  private static final long MICROS_PER_MINUTE = 60_000_000L;
  private static final long MICROS_PER_HOUR = 3_600_000_000L;
  private static final int MAX_HOUR_DIGITS = 9;
  private static final byte[] TZ_SUFFIX = "+00".getBytes(StandardCharsets.US_ASCII);

  private TimestampText() {}

  /** Whether {@code type} is one of the five timestamp types. */
  public static boolean isTimestamp(LogicalTypeId type) {
    return type == LogicalTypeId.TIMESTAMP
        || type == LogicalTypeId.TIMESTAMP_SEC
        || type == LogicalTypeId.TIMESTAMP_MS
        || type == LogicalTypeId.TIMESTAMP_NS
        || type == LogicalTypeId.TIMESTAMP_TZ;
  }

  /**
   * The value of a string constant converted to {@code type}, as native's cast of a STRING to that
   * type parses it.
   *
   * @throws FunctionValueException with native's conversion message, or with the overflow message
   *     when a TIMESTAMP_NS value's scaling overflows
   */
  public static long parse(LogicalTypeId type, byte[] utf8) {
    MemorySegment bytes = MemorySegment.ofArray(utf8);
    long value = tryParse(type, bytes, 0, utf8.length);
    if (value == INVALID || value == NANOS_OVERFLOW) {
      throw parseFailure(type, bytes, 0, utf8.length);
    }
    return value;
  }

  /**
   * The value of the {@code length} UTF-8 bytes at {@code offset} converted to {@code type}, or
   * {@link #INVALID} or {@link #NANOS_OVERFLOW}. Allocates nothing.
   *
   * @throws IndexOutOfBoundsException if the range leaves the segment
   * @throws IllegalArgumentException if {@code type} is not a timestamp type
   */
  public static long tryParse(LogicalTypeId type, MemorySegment bytes, long offset, int length) {
    if (!isTimestamp(type)) {
      throw new IllegalArgumentException(type + " is not a timestamp type");
    }
    DateParser.checkRange(bytes, offset, length);
    long micros = parseMicros(bytes, offset, length, type != LogicalTypeId.TIMESTAMP);
    if (micros == INVALID) {
      return INVALID;
    }
    if (type == LogicalTypeId.TIMESTAMP_SEC) {
      return micros / MICROS_PER_SECOND;
    }
    if (type == LogicalTypeId.TIMESTAMP_MS) {
      return micros / MICROS_PER_MILLI;
    }
    if (type == LogicalTypeId.TIMESTAMP_NS) {
      long nanos = micros * NANOS_PER_MICRO;
      return Math.multiplyHigh(micros, NANOS_PER_MICRO) == (nanos >> 63) ? nanos : NANOS_OVERFLOW;
    }
    return micros;
  }

  /** {@link #tryParse} for {@code TIMESTAMP}, for definitions, which cannot name the type. */
  public static long tryParseMicros(MemorySegment bytes, long offset, int length) {
    return tryParse(LogicalTypeId.TIMESTAMP, bytes, offset, length);
  }

  /** {@link #parseFailure} for {@code TIMESTAMP}. */
  public static FunctionValueException microsParseFailure(
      MemorySegment bytes, long offset, int length) {
    return parseFailure(LogicalTypeId.TIMESTAMP, bytes, offset, length);
  }

  /**
   * The error {@link #tryParse} reported for these bytes: native's conversion message naming the
   * type, or, for a TIMESTAMP_NS value whose scaling overflows, native's multiplication message
   * with the µs value. Built only on the failure path.
   */
  public static FunctionValueException parseFailure(
      LogicalTypeId type, MemorySegment bytes, long offset, int length) {
    if (type == LogicalTypeId.TIMESTAMP_NS) {
      long micros = parseMicros(bytes, offset, length, true);
      if (micros != INVALID) {
        return multiplicationOverflow(micros, NANOS_PER_MICRO);
      }
    }
    byte[] input = bytes.asSlice(offset, length).toArray(ValueLayout.JAVA_BYTE);
    return new FunctionValueException(
        "Error occurred during parsing "
            + type.name()
            + ". Given: \""
            + new String(input, StandardCharsets.UTF_8)
            + "\". Expected format: (YYYY-MM-DD hh:mm:ss[.zzzzzz][+-TT[:tt]])");
  }

  /** Native's checked {@code INT64} multiplication error {@code Value a * b is not within ...}. */
  public static FunctionValueException multiplicationOverflow(long left, long right) {
    return FunctionValueException.overflow(
        "Value " + left + " * " + right + " is not within INT64 range.");
  }

  /**
   * The µs value of a string: native {@code tryConvertTimestamp} when {@code requireTime}, else
   * {@code fromCStringLocal} with the offset applied; {@link #INVALID} when rejected or outside the
   * {@code INT64} range.
   */
  private static long parseMicros(MemorySegment buf, long offset, int len, boolean requireTime) {
    long prefix = DateParser.parsePrefix(buf, offset, len);
    if (prefix == DateParser.INVALID_PREFIX) {
      return INVALID;
    }
    int days = (int) (prefix >> 32);
    int pos = (int) prefix;
    // A date alone means midnight in both parsers.
    boolean dateOnly = pos == len;
    if (!dateOnly && (byteAt(buf, offset, pos) == ' ' || byteAt(buf, offset, pos) == 'T')) {
      pos++;
    }
    long time = 0;
    // After the separator, tryConvertTimestamp needs a time; fromCStringLocal reads one only when
    // bytes remain, so it accepts a date followed by a lone 'T'.
    if (!dateOnly && (pos < len || requireTime)) {
      // Native Time::tryConvertInternal, then Time::tryConvertTime's bound of one day.
      while (pos < len && isSpace(byteAt(buf, offset, pos))) {
        pos++;
      }
      if (pos >= len || !isDigit(byteAt(buf, offset, pos))) {
        return INVALID;
      }
      long hour = 0;
      for (int digits = MAX_HOUR_DIGITS; pos < len && isDigit(byteAt(buf, offset, pos)); pos++) {
        if (digits-- <= 0) {
          return INVALID;
        }
        hour = hour * 10 + (byteAt(buf, offset, pos) - '0');
      }
      if (pos >= len || byteAt(buf, offset, pos++) != ':') {
        return INVALID;
      }
      if (pos >= len || !isDigit(byteAt(buf, offset, pos))) {
        return INVALID;
      }
      int minute = byteAt(buf, offset, pos++) - '0';
      if (pos < len && isDigit(byteAt(buf, offset, pos))) {
        minute = minute * 10 + (byteAt(buf, offset, pos++) - '0');
      }
      if (minute >= 60 || pos >= len || byteAt(buf, offset, pos++) != ':') {
        return INVALID;
      }
      if (pos >= len || !isDigit(byteAt(buf, offset, pos))) {
        return INVALID;
      }
      int second = byteAt(buf, offset, pos++) - '0';
      if (pos < len && isDigit(byteAt(buf, offset, pos))) {
        second = second * 10 + (byteAt(buf, offset, pos++) - '0');
      }
      if (second >= 60) {
        return INVALID;
      }
      int micros = 0;
      if (pos < len && byteAt(buf, offset, pos) == '.') {
        pos++;
        // Digits after the sixth are consumed and dropped.
        for (int multiplier = 100_000; pos < len && isDigit(byteAt(buf, offset, pos)); pos++) {
          micros += (byteAt(buf, offset, pos) - '0') * multiplier;
          multiplier /= 10;
        }
      }
      time = ((hour * 60 + minute) * 60 + second) * MICROS_PER_SECOND + micros;
      if (time >= MICROS_PER_DAY) {
        return INVALID;
      }
    }
    long offsetMicros = 0;
    if (pos < len) {
      if (byteAt(buf, offset, pos) == 'Z') {
        pos++;
      }
      // Native Timestamp::tryParseUTCOffset: +HH, +HHMM or +HH:MM; a ':' or digit that does not
      // complete the minutes is left unparsed, except that the ':' is consumed.
      if (pos + 3 <= len) {
        byte sign = byteAt(buf, offset, pos);
        if ((sign == '+' || sign == '-')
            && isDigit(byteAt(buf, offset, pos + 1))
            && isDigit(byteAt(buf, offset, pos + 2))) {
          int cursor = pos + 1;
          int hours =
              (byteAt(buf, offset, cursor) - '0') * 10 + byteAt(buf, offset, cursor + 1) - '0';
          int minutes = 0;
          cursor += 2;
          if (cursor < len) {
            if (byteAt(buf, offset, cursor) == ':') {
              cursor++;
            }
            if (cursor + 2 <= len
                && isDigit(byteAt(buf, offset, cursor))
                && isDigit(byteAt(buf, offset, cursor + 1))) {
              minutes =
                  (byteAt(buf, offset, cursor) - '0') * 10 + byteAt(buf, offset, cursor + 1) - '0';
              cursor += 2;
            }
          }
          pos = cursor;
          offsetMicros = hours * MICROS_PER_HOUR + minutes * MICROS_PER_MINUTE;
          if (sign == '-') {
            offsetMicros = -offsetMicros;
          }
        }
      }
      while (pos < len && isSpace(byteAt(buf, offset, pos))) {
        pos++;
      }
      if (pos < len) {
        return INVALID;
      }
    }
    // Late dates of year 294247, the time and the offset can leave the INT64 range; native wraps,
    // Ladybug4j rejects (design I4).
    long micros = days * MICROS_PER_DAY;
    if (Math.multiplyHigh(days, MICROS_PER_DAY) != (micros >> 63)) {
      return INVALID;
    }
    long withTime = micros + time;
    if (((micros ^ withTime) & (time ^ withTime)) < 0) {
      return INVALID;
    }
    long result = withTime - offsetMicros;
    return ((withTime ^ offsetMicros) & (withTime ^ result)) < 0 ? INVALID : result;
  }

  /** Native's value text of a {@code type} value, such as {@code 2020-01-01 00:00:00.5+00}. */
  public static String format(LogicalTypeId type, long value) {
    byte[] out = new byte[MAX_TEXT_BYTES];
    return new String(out, 0, formatTo(type, value, out, 0), StandardCharsets.US_ASCII);
  }

  /**
   * Writes native's value text of a {@code type} value as ASCII at {@code position} and returns the
   * position after it; allocates nothing. {@code out} needs {@link #MAX_TEXT_BYTES} bytes from
   * {@code position}. The value converts to µs as native's text does: ns by truncation, ms and s by
   * the wrapping multiplication.
   */
  public static int formatTo(LogicalTypeId type, long value, byte[] out, int position) {
    long micros = textMicros(type, value);
    long days = Math.floorDiv(micros, MICROS_PER_DAY);
    long time = micros - days * MICROS_PER_DAY;
    position = DateParser.formatTo((int) days, out, position);
    out[position++] = ' ';
    long seconds = time / MICROS_PER_SECOND;
    int fraction = (int) (time % MICROS_PER_SECOND);
    position = DateParser.writeTwoDigits(out, position, (int) (seconds / 3600));
    out[position++] = ':';
    position = DateParser.writeTwoDigits(out, position, (int) (seconds / 60 % 60));
    out[position++] = ':';
    position = DateParser.writeTwoDigits(out, position, (int) (seconds % 60));
    if (fraction != 0) {
      out[position++] = '.';
      int digits = 6;
      while (fraction % 10 == 0) {
        fraction /= 10;
        digits--;
      }
      for (int i = digits - 1; i >= 0; i--) {
        out[position + i] = (byte) ('0' + fraction % 10);
        fraction /= 10;
      }
      position += digits;
    }
    if (type == LogicalTypeId.TIMESTAMP_TZ) {
      for (byte b : TZ_SUFFIX) {
        out[position++] = b;
      }
    }
    return position;
  }

  private static long textMicros(LogicalTypeId type, long value) {
    if (type == LogicalTypeId.TIMESTAMP || type == LogicalTypeId.TIMESTAMP_TZ) {
      return value;
    }
    if (type == LogicalTypeId.TIMESTAMP_SEC) {
      return value * MICROS_PER_SECOND;
    }
    if (type == LogicalTypeId.TIMESTAMP_MS) {
      return value * MICROS_PER_MILLI;
    }
    if (type == LogicalTypeId.TIMESTAMP_NS) {
      return value / NANOS_PER_MICRO;
    }
    throw new IllegalArgumentException(type + " is not a timestamp type");
  }

  private static byte byteAt(MemorySegment buf, long offset, int pos) {
    return buf.get(ValueLayout.JAVA_BYTE, offset + pos);
  }

  private static boolean isDigit(byte b) {
    return b >= '0' && b <= '9';
  }

  /** C {@code isspace} over ASCII, which native uses after the date. */
  private static boolean isSpace(byte b) {
    return b == ' ' || b == '\t' || b == '\n' || b == 0x0b || b == '\f' || b == '\r';
  }
}
