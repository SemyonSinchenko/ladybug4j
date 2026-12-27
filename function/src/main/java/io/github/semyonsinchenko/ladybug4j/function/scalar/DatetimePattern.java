package io.github.semyonsinchenko.ladybug4j.function.scalar;

import io.github.semyonsinchenko.ladybug4j.common.types.internal.TemporalMath;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.time.zone.ZoneOffsetTransition;
import java.time.zone.ZoneRules;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/**
 * A compiled Spark 4.0.1 datetime pattern. It accepts the letters Spark accepts and rejects the
 * rest, including the week-based letters. Formatting and parsing work on primitives and a caller's
 * buffer, so neither allocates per value; zone names are resolved once, at compile time.
 *
 * <p>Lifetime: one instance per evaluator or constant. The parse fields are scratch, so an instance
 * is not thread-safe.
 */
public final class DatetimePattern {

  /** The result of {@link #parse} on text that does not match or names an impossible date. */
  public static final long INVALID = Long.MIN_VALUE;

  /** The largest number of bytes one formatted value can take. */
  public static final int MAX_FORMATTED_BYTES = 512;

  private static final long YEAR_BIAS = 10_000_000L;

  private static final String[] MONTHS = {
    "January",
    "February",
    "March",
    "April",
    "May",
    "June",
    "July",
    "August",
    "September",
    "October",
    "November",
    "December"
  };
  private static final String[] DAYS = {
    "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday"
  };
  private static final String[] QUARTERS = {
    "1st quarter", "2nd quarter", "3rd quarter", "4th quarter"
  };
  private static final byte[][] MONTH_BYTES = ascii(MONTHS);
  private static final byte[][] DAY_BYTES = ascii(DAYS);
  private static final byte[][] QUARTER_BYTES = ascii(QUARTERS);

  private record Token(char letter, int count, byte[] literal) {}

  private final Token[] tokens;
  private final byte[] zoneId;
  private final int[] nameOffsets;
  private final byte[][] shortNames;
  private final byte[][] longNames;

  private int parsedOffset;
  private boolean hasOffset;

  private DatetimePattern(Token[] tokens, String zone) {
    this.tokens = tokens;
    this.zoneId = zone.getBytes(StandardCharsets.UTF_8);
    boolean names = false;
    for (Token token : tokens) {
      names |= token.letter() == 'z';
    }
    if (names) {
      ZoneNames resolved = ZoneNames.of(zone);
      nameOffsets = resolved.offsets;
      shortNames = resolved.shortNames;
      longNames = resolved.longNames;
    } else {
      nameOffsets = new int[0];
      shortNames = new byte[0][];
      longNames = new byte[0][];
    }
  }

  /**
   * Compiles {@code pattern} for the session zone {@code zone}.
   *
   * @throws IllegalArgumentException with a message for people when Spark rejects the pattern
   */
  public static DatetimePattern compile(String pattern, String zone) {
    List<Token> tokens = new ArrayList<>();
    int i = 0;
    while (i < pattern.length()) {
      char c = pattern.charAt(i);
      if (c == '\'') {
        int end = i + 1;
        StringBuilder text = new StringBuilder();
        while (true) {
          if (end >= pattern.length()) {
            throw invalid(pattern, "an unterminated quote");
          }
          if (pattern.charAt(end) != '\'') {
            text.append(pattern.charAt(end++));
          } else if (end + 1 < pattern.length() && pattern.charAt(end + 1) == '\'') {
            text.append('\'');
            end += 2;
          } else {
            break;
          }
        }
        String literal = end == i + 1 ? "'" : text.toString();
        tokens.add(new Token('\0', 0, literal.getBytes(StandardCharsets.UTF_8)));
        i = end + 1;
      } else if (Character.isLetter(c) && c < 128) {
        int end = i;
        while (end < pattern.length() && pattern.charAt(end) == c) {
          end++;
        }
        check(pattern, c, end - i);
        tokens.add(new Token(c, end - i, null));
        i = end;
      } else if (c == '{' || c == '}' || c == '#' || c == '[' || c == ']') {
        throw invalid(pattern, "the reserved character '" + c + "'");
      } else {
        int code = pattern.codePointAt(i);
        tokens.add(
            new Token(
                '\0', 0, new String(Character.toChars(code)).getBytes(StandardCharsets.UTF_8)));
        i += Character.charCount(code);
      }
    }
    return new DatetimePattern(tokens.toArray(Token[]::new), zone);
  }

  private static void check(String pattern, char letter, int count) {
    int max =
        switch (letter) {
          case 'G' -> 5;
          case 'y' -> 19;
          case 'D' -> 3;
          case 'M', 'L', 'Q', 'q', 'E' -> 4;
          case 'd', 'h', 'K', 'H', 'k', 'm', 's' -> 2;
          case 'F' -> 1;
          case 'a' -> 1;
          case 'S' -> 9;
          case 'V' -> 2;
          case 'z' -> 4;
          case 'O' -> 4;
          case 'X', 'x' -> 5;
          case 'Z' -> 5;
          default -> throw invalid(pattern, "the unsupported letter '" + letter + "'");
        };
    if (count > max
        || (letter == 'V' && count != 2)
        || (letter == 'O' && count != 1 && count != 4)) {
      throw invalid(pattern, count + " of the letter '" + letter + "'");
    }
  }

  private static IllegalArgumentException invalid(String pattern, String what) {
    return new IllegalArgumentException(
        "Invalid datetime pattern '" + pattern + "': it has " + what + ".");
  }

  /**
   * Writes the wall-clock value {@code local} with UTC offset {@code offsetSeconds} to {@code out},
   * which holds at least {@link #MAX_FORMATTED_BYTES} bytes, and returns the length.
   */
  public int format(long local, int offsetSeconds, byte[] out) {
    int days = (int) Math.floorDiv(local, TemporalMath.MICROS_PER_DAY);
    long time = Math.floorMod(local, TemporalMath.MICROS_PER_DAY);
    int year = TemporalMath.year(days);
    int month = TemporalMath.month(days);
    int day = TemporalMath.dayOfMonth(days);
    int hour = (int) (time / 3_600_000_000L);
    int minute = (int) (time / 60_000_000L % 60);
    int second = (int) (time / 1_000_000L % 60);
    int micros = (int) (time % 1_000_000L);
    int at = 0;
    for (Token token : tokens) {
      int n = token.count();
      switch (token.letter()) {
        case '\0' -> at = bytes(token.literal(), out, at);
        case 'G' -> at = ascii(year > 0 ? "AD" : "BC", out, at);
        case 'y' -> {
          at = yearField(year, n, out, at);
        }
        case 'D' -> at = number(TemporalMath.dayOfYear(days), n, out, at);
        case 'M', 'L' -> at = monthField(month, n, out, at);
        case 'd' -> at = number(day, n, out, at);
        case 'Q', 'q' -> at = quarterField((month + 2) / 3, n, out, at);
        case 'E' -> {
          byte[] name = DAY_BYTES[TemporalMath.dayOfWeekIso(days) - 1];
          at = n == 4 ? bytes(name, out, at) : prefix(name, out, at);
        }
        case 'F' -> at = number((day - 1) / 7 + 1, n, out, at);
        case 'a' -> at = ascii(hour < 12 ? "AM" : "PM", out, at);
        case 'h' -> at = number(hour % 12 == 0 ? 12 : hour % 12, n, out, at);
        case 'K' -> at = number(hour % 12, n, out, at);
        case 'H' -> at = number(hour, n, out, at);
        case 'k' -> at = number(hour == 0 ? 24 : hour, n, out, at);
        case 'm' -> at = number(minute, n, out, at);
        case 's' -> at = number(second, n, out, at);
        case 'S' -> at = fraction(micros, n, out, at);
        case 'V' -> at = bytes(zoneId, out, at);
        case 'z' -> at = bytes(zoneName(offsetSeconds, n == 4), out, at);
        case 'O' -> at = localizedOffset(offsetSeconds, n == 4, out, at);
        case 'X' -> at = isoOffset(offsetSeconds, n, true, out, at);
        case 'x' -> at = isoOffset(offsetSeconds, n, false, out, at);
        case 'Z' -> {
          if (n == 4) {
            at = localizedOffset(offsetSeconds, true, out, at);
          } else if (n == 5) {
            at = isoOffset(offsetSeconds, 3, true, out, at);
          } else {
            at = isoOffset(offsetSeconds, 2, false, out, at);
          }
        }
        default -> throw new IllegalStateException("letter " + token.letter());
      }
    }
    return at;
  }

  /**
   * Parses {@code length} bytes at {@code start} of {@code text} as wall-clock microseconds, or
   * returns {@link #INVALID}. When the text carried an offset, {@link #hasParsedOffset} holds and
   * {@link #parsedOffsetSeconds} is that offset.
   */
  public long parse(byte[] text, int start, int length) {
    int end = start + length;
    int at = start;
    long year = 1970;
    int month = 1;
    int day = 1;
    int dayOfYear = -1;
    int hour = 0;
    int hour12 = -1;
    int minute = 0;
    int second = 0;
    int micros = 0;
    int pm = -1;
    hasOffset = false;
    parsedOffset = 0;
    for (Token token : tokens) {
      int n = token.count();
      switch (token.letter()) {
        case '\0' -> {
          byte[] literal = token.literal();
          if (end - at < literal.length) {
            return INVALID;
          }
          for (int i = 0; i < literal.length; i++) {
            if (text[at + i] != literal[i]) {
              return INVALID;
            }
          }
          at += literal.length;
        }
        case 'y' -> {
          int digits = n == 2 ? 2 : digitRun(text, at, end, n, 9);
          if (digits < 0 || (n == 2 && digitRun(text, at, end, 2, 2) != 2)) {
            return INVALID;
          }
          long value = digitsValue(text, at, digits);
          year = n == 2 ? 2000 + value : value;
          at += digits;
        }
        case 'M', 'L' -> {
          if (n >= 3) {
            int found = matchName(MONTH_BYTES, n == 4, text, at, end);
            if (found < 0) {
              return INVALID;
            }
            month = found + 1;
            at += n == 4 ? MONTH_BYTES[found].length : 3;
          } else {
            int digits = digitRun(text, at, end, n, 2);
            if (digits < 0) {
              return INVALID;
            }
            month = (int) digitsValue(text, at, digits);
            at += digits;
          }
        }
        case 'E' -> {
          int found = matchName(DAY_BYTES, n == 4, text, at, end);
          if (found < 0) {
            return INVALID;
          }
          at += n == 4 ? DAY_BYTES[found].length : 3;
        }
        case 'a' -> {
          if (end - at < 2 || (text[at + 1] != 'M' && text[at + 1] != 'm')) {
            return INVALID;
          }
          byte first = text[at];
          if (first == 'A' || first == 'a') {
            pm = 0;
          } else if (first == 'P' || first == 'p') {
            pm = 1;
          } else {
            return INVALID;
          }
          at += 2;
        }
        case 'S' -> {
          if (digitRun(text, at, end, n, n) != n) {
            return INVALID;
          }
          long value = digitsValue(text, at, n);
          for (int i = n; i < 6; i++) {
            value *= 10;
          }
          for (int i = 6; i < n; i++) {
            value /= 10;
          }
          micros = (int) value;
          at += n;
        }
        case 'X', 'x', 'Z' -> {
          int used =
              parseOffset(
                  text, at, end, token.letter() == 'X' || (token.letter() == 'Z' && n == 5));
          if (used < 0) {
            return INVALID;
          }
          at += used;
        }
        case 'd', 'D', 'H', 'h', 'K', 'k', 'm', 's' -> {
          int digits = digitRun(text, at, end, n, token.letter() == 'D' ? 3 : 2);
          if (digits < 0) {
            return INVALID;
          }
          int value = (int) digitsValue(text, at, digits);
          at += digits;
          switch (token.letter()) {
            case 'd' -> day = value;
            case 'D' -> dayOfYear = value;
            case 'H' -> hour = value;
            case 'k' -> hour = value == 24 ? 0 : value;
            case 'h' -> hour12 = value == 12 ? 0 : value;
            case 'K' -> hour12 = value;
            case 'm' -> minute = value;
            default -> second = value;
          }
        }
        default -> {
          return INVALID;
        }
      }
    }
    if (at != end) {
      return INVALID;
    }
    if (hour12 >= 0) {
      if (hour12 > 11) {
        return INVALID;
      }
      hour = hour12 + (pm == 1 ? 12 : 0);
    } else if (pm == 1 && hour < 12) {
      hour += 12;
    }
    if (month < 1 || month > 12 || hour > 23 || minute > 59 || second > 59) {
      return INVALID;
    }
    long days;
    if (dayOfYear >= 0) {
      if (dayOfYear < 1 || dayOfYear > (TemporalMath.isLeapYear(year) ? 366 : 365)) {
        return INVALID;
      }
      days = TemporalMath.daysFromCivil(year, 1, 1) + dayOfYear - 1;
    } else {
      if (day < 1 || day > TemporalMath.daysInMonth(year, month)) {
        return INVALID;
      }
      days = TemporalMath.daysFromCivil(year, month, day);
    }
    long seconds = days * 86_400L + hour * 3_600L + minute * 60L + second;
    if (Math.abs(seconds) > Long.MAX_VALUE / 1_000_000L - 1) {
      return INVALID;
    }
    return seconds * 1_000_000L + micros;
  }

  /**
   * Spark's cast of text to {@code DATE}: optional surrounding whitespace, {@code yyyy}, {@code
   * yyyy-[m]m} or {@code yyyy-[m]m-[d]d}, then the end or a space or {@code T} and anything.
   * Returns the day count or {@link #INVALID}.
   */
  public static long defaultDate(MemorySegment text, long start, int length) {
    long end = trimmedEnd(text, start, start + length);
    long at = trimmedStart(text, start, end);
    long packed = dateFields(text, at, end);
    if (packed == INVALID) {
      return INVALID;
    }
    long stop = at + (packed >>> 48);
    if (stop != end) {
      byte next = text.get(ValueLayout.JAVA_BYTE, stop);
      if (next != ' ' && next != 'T') {
        return INVALID;
      }
    }
    return packedDays(packed);
  }

  /**
   * Spark's cast of text to a timestamp: a date as {@link #defaultDate}, then optionally a space or
   * {@code T}, {@code h:m[:s[.fraction]]} and a zone offset or {@code Z}. A value without an offset
   * is wall-clock time in {@code zone}. Returns the instant in microseconds or {@link #INVALID}.
   */
  public static long defaultInstant(MemorySegment text, long start, int length, long zone) {
    long end = trimmedEnd(text, start, start + length);
    long at = trimmedStart(text, start, end);
    long packed = dateFields(text, at, end);
    if (packed == INVALID) {
      return INVALID;
    }
    long cursor = at + (packed >>> 48);
    long days = packedDays(packed);
    long local = days * TemporalMath.MICROS_PER_DAY;
    if (cursor == end) {
      return TemporalMath.localToInstantFails(zone, local)
          ? INVALID
          : TemporalMath.localToInstant(zone, local);
    }
    byte separator = text.get(ValueLayout.JAVA_BYTE, cursor);
    if (separator != ' ' && separator != 'T') {
      return INVALID;
    }
    cursor++;
    int[] field = {0};
    long next = timeField(text, cursor, end, 23, field);
    if (next < 0 || next >= end || text.get(ValueLayout.JAVA_BYTE, next) != ':') {
      return INVALID;
    }
    long time = field[0] * 3_600_000_000L;
    next = timeField(text, next + 1, end, 59, field);
    if (next < 0) {
      return INVALID;
    }
    time += field[0] * 60_000_000L;
    if (next < end && text.get(ValueLayout.JAVA_BYTE, next) == ':') {
      next = timeField(text, next + 1, end, 59, field);
      if (next < 0) {
        return INVALID;
      }
      time += field[0] * 1_000_000L;
      if (next < end && text.get(ValueLayout.JAVA_BYTE, next) == '.') {
        next++;
        long scale = 100_000L;
        long first = next;
        while (next < end && isDigit(text.get(ValueLayout.JAVA_BYTE, next))) {
          time += (text.get(ValueLayout.JAVA_BYTE, next) - '0') * scale;
          scale /= 10;
          next++;
        }
        if (next == first) {
          return INVALID;
        }
      }
    }
    local += time;
    if (next == end) {
      return TemporalMath.localToInstantFails(zone, local)
          ? INVALID
          : TemporalMath.localToInstant(zone, local);
    }
    byte sign = text.get(ValueLayout.JAVA_BYTE, next);
    if (sign == 'Z' && next + 1 == end) {
      return local;
    }
    if (sign != '+' && sign != '-') {
      return INVALID;
    }
    next = timeField(text, next + 1, end, 18, field);
    if (next < 0) {
      return INVALID;
    }
    int offset = field[0] * 3600;
    if (next < end) {
      long minutes = text.get(ValueLayout.JAVA_BYTE, next) == ':' ? next + 1 : next;
      next = timeField(text, minutes, end, 59, field);
      if (next != end) {
        return INVALID;
      }
      offset += field[0] * 60;
    }
    return local - (sign == '-' ? -offset : offset) * 1_000_000L;
  }

  private static long packedDays(long packed) {
    long year = ((packed >>> 16) & 0xFFFF_FFFFL) - YEAR_BIAS;
    int month = (int) (packed >>> 8) & 0xFF;
    int day = (int) packed & 0xFF;
    return TemporalMath.daysFromCivil(year, month, day);
  }

  /** The date at {@code at}: its byte length, biased year, month and day packed, or INVALID. */
  private static long dateFields(MemorySegment text, long at, long end) {
    long cursor = at;
    boolean negative = false;
    if (cursor < end) {
      byte sign = text.get(ValueLayout.JAVA_BYTE, cursor);
      if (sign == '+' || sign == '-') {
        negative = sign == '-';
        cursor++;
      }
    }
    long first = cursor;
    long year = 0;
    while (cursor < end && cursor - first < 7 && isDigit(text.get(ValueLayout.JAVA_BYTE, cursor))) {
      year = year * 10 + (text.get(ValueLayout.JAVA_BYTE, cursor) - '0');
      cursor++;
    }
    if (cursor - first < 4) {
      return INVALID;
    }
    int month = 1;
    int day = 1;
    if (cursor < end && text.get(ValueLayout.JAVA_BYTE, cursor) == '-') {
      int[] field = {0};
      long next = timeField(text, cursor + 1, end, 12, field);
      if (next < 0 || field[0] < 1) {
        return INVALID;
      }
      month = field[0];
      cursor = next;
      if (cursor < end && text.get(ValueLayout.JAVA_BYTE, cursor) == '-') {
        next = timeField(text, cursor + 1, end, 31, field);
        if (next < 0 || field[0] < 1) {
          return INVALID;
        }
        day = field[0];
        cursor = next;
      }
    }
    long signedYear = negative ? -year : year;
    if (day > TemporalMath.daysInMonth(signedYear, month)) {
      return INVALID;
    }
    return ((cursor - at) << 48) | ((signedYear + YEAR_BIAS) << 16) | ((long) month << 8) | day;
  }

  /** One or two digits at {@code at}, at most {@code max}, into {@code field}; the end, or -1. */
  private static long timeField(MemorySegment text, long at, long end, int max, int[] field) {
    long cursor = at;
    int value = 0;
    while (cursor < end && cursor - at < 2 && isDigit(text.get(ValueLayout.JAVA_BYTE, cursor))) {
      value = value * 10 + (text.get(ValueLayout.JAVA_BYTE, cursor) - '0');
      cursor++;
    }
    if (cursor == at || value > max) {
      return -1;
    }
    field[0] = value;
    return cursor;
  }

  private static boolean isDigit(byte value) {
    return value >= '0' && value <= '9';
  }

  private static long trimmedEnd(MemorySegment text, long start, long end) {
    while (end > start && isSpace(text.get(ValueLayout.JAVA_BYTE, end - 1))) {
      end--;
    }
    return end;
  }

  private static long trimmedStart(MemorySegment text, long start, long end) {
    while (start < end && isSpace(text.get(ValueLayout.JAVA_BYTE, start))) {
      start++;
    }
    return start;
  }

  private static boolean isSpace(byte value) {
    return value == ' ' || (value >= 9 && value <= 13);
  }

  /** A view of plan-time text held as Java bytes, for constant folding only. */
  public static MemorySegment planText(byte[] text) {
    return MemorySegment.ofArray(text);
  }

  /** Whether the last {@link #parse} read a UTC offset. */
  public boolean hasParsedOffset() {
    return hasOffset;
  }

  public int parsedOffsetSeconds() {
    return parsedOffset;
  }

  private int parseOffset(byte[] text, int at, int end, boolean allowZ) {
    if (at >= end) {
      return -1;
    }
    if (allowZ && text[at] == 'Z') {
      hasOffset = true;
      parsedOffset = 0;
      return 1;
    }
    if (text[at] != '+' && text[at] != '-') {
      return -1;
    }
    int cursor = at + 1;
    if (digitRun(text, cursor, end, 2, 2) != 2) {
      return -1;
    }
    int hours = (int) digitsValue(text, cursor, 2);
    cursor += 2;
    int minutes = 0;
    int next = cursor < end && text[cursor] == ':' ? cursor + 1 : cursor;
    if (digitRun(text, next, end, 2, 2) == 2) {
      minutes = (int) digitsValue(text, next, 2);
      cursor = next + 2;
    }
    if (hours > 18 || minutes > 59) {
      return -1;
    }
    int total = hours * 3600 + minutes * 60;
    hasOffset = true;
    parsedOffset = text[at] == '-' ? -total : total;
    return cursor - at;
  }

  /** The digits at {@code at}: at least {@code min}, greedily up to {@code max}, or -1. */
  private static int digitRun(byte[] text, int at, int end, int min, int max) {
    int count = 0;
    while (at + count < end && count < max && text[at + count] >= '0' && text[at + count] <= '9') {
      count++;
    }
    return count >= min ? count : -1;
  }

  private static long digitsValue(byte[] text, int at, int count) {
    long value = 0;
    for (int i = 0; i < count; i++) {
      value = value * 10 + (text[at + i] - '0');
    }
    return value;
  }

  private static int matchName(byte[][] names, boolean full, byte[] text, int at, int end) {
    for (int i = 0; i < names.length; i++) {
      int length = full ? names[i].length : 3;
      if (end - at < length) {
        continue;
      }
      boolean same = true;
      for (int j = 0; j < length && same; j++) {
        same = text[at + j] == names[i][j];
      }
      if (same) {
        return i;
      }
    }
    return -1;
  }

  /**
   * Spark's proleptic year: two letters are the last two digits; fewer than four pad; four or more
   * add {@code +} to a value wider than the letters, and a negative year keeps its sign.
   */
  private static int yearField(int year, int n, byte[] out, int at) {
    int magnitude = Math.abs(year);
    if (n == 2) {
      return number(magnitude % 100, 2, out, at);
    }
    if (year < 0) {
      out[at++] = '-';
    } else if (n >= 4 && decimalDigits(magnitude) > n) {
      out[at++] = '+';
    }
    return number(magnitude, n, out, at);
  }

  private static int decimalDigits(int value) {
    int digits = 1;
    for (int rest = value / 10; rest != 0; rest /= 10) {
      digits++;
    }
    return digits;
  }

  private int monthField(int month, int n, byte[] out, int at) {
    if (n >= 3) {
      byte[] name = MONTH_BYTES[month - 1];
      return n == 4 ? bytes(name, out, at) : prefix(name, out, at);
    }
    return number(month, n, out, at);
  }

  private int quarterField(int quarter, int n, byte[] out, int at) {
    if (n == 4) {
      return bytes(QUARTER_BYTES[quarter - 1], out, at);
    }
    if (n == 3) {
      out[at++] = 'Q';
      return number(quarter, 1, out, at);
    }
    return number(quarter, n, out, at);
  }

  private byte[] zoneName(int offset, boolean full) {
    for (int i = 0; i < nameOffsets.length; i++) {
      if (nameOffsets[i] == offset) {
        return full ? longNames[i] : shortNames[i];
      }
    }
    return zoneId;
  }

  private static int localizedOffset(int offset, boolean full, byte[] out, int at) {
    at = ascii("GMT", out, at);
    if (offset == 0) {
      return at;
    }
    int total = Math.abs(offset);
    out[at++] = (byte) (offset < 0 ? '-' : '+');
    at = number(total / 3600, full ? 2 : 1, out, at);
    int minutes = total / 60 % 60;
    if (full || minutes != 0) {
      out[at++] = ':';
      at = number(minutes, 2, out, at);
    }
    return at;
  }

  private static int isoOffset(int offset, int n, boolean zulu, byte[] out, int at) {
    if (zulu && offset == 0) {
      out[at] = 'Z';
      return at + 1;
    }
    int total = Math.abs(offset);
    int hours = total / 3600;
    int minutes = total / 60 % 60;
    int seconds = total % 60;
    out[at++] = (byte) (offset < 0 ? '-' : '+');
    at = number(hours, 2, out, at);
    if (n == 1) {
      if (minutes != 0) {
        at = number(minutes, 2, out, at);
      }
      return at;
    }
    if (n == 3 || n == 5) {
      out[at++] = ':';
    }
    at = number(minutes, 2, out, at);
    if (n >= 4 && seconds != 0) {
      if (n == 5) {
        out[at++] = ':';
      }
      at = number(seconds, 2, out, at);
    }
    return at;
  }

  private static int fraction(int micros, int n, byte[] out, int at) {
    int divisor = 100_000;
    for (int i = 0; i < n; i++) {
      if (divisor == 0) {
        out[at++] = '0';
      } else {
        out[at++] = (byte) ('0' + micros / divisor % 10);
        divisor /= 10;
      }
    }
    return at;
  }

  private static int number(int value, int width, byte[] out, int at) {
    int digits = 1;
    for (int rest = value / 10; rest != 0; rest /= 10) {
      digits++;
    }
    int total = Math.max(digits, width);
    for (int i = total - 1; i >= 0; i--) {
      out[at + i] = (byte) ('0' + value % 10);
      value /= 10;
    }
    return at + total;
  }

  private static int bytes(byte[] source, byte[] out, int at) {
    System.arraycopy(source, 0, out, at, source.length);
    return at + source.length;
  }

  private static int prefix(byte[] source, byte[] out, int at) {
    System.arraycopy(source, 0, out, at, 3);
    return at + 3;
  }

  private static int ascii(String text, byte[] out, int at) {
    for (int i = 0; i < text.length(); i++) {
      out[at++] = (byte) text.charAt(i);
    }
    return at;
  }

  private static byte[][] ascii(String[] names) {
    byte[][] out = new byte[names.length][];
    for (int i = 0; i < names.length; i++) {
      out[i] = names[i].getBytes(StandardCharsets.US_ASCII);
    }
    return out;
  }

  /** The English short and long zone names by UTC offset, resolved once per compiled pattern. */
  private static final class ZoneNames {
    final int[] offsets;
    final byte[][] shortNames;
    final byte[][] longNames;

    private ZoneNames(int[] offsets, byte[][] shortNames, byte[][] longNames) {
      this.offsets = offsets;
      this.shortNames = shortNames;
      this.longNames = longNames;
    }

    static ZoneNames of(String id) {
      ZoneId zone = ZoneId.of(id, ZoneId.SHORT_IDS);
      ZoneRules rules = zone.getRules();
      TimeZone names = TimeZone.getTimeZone(zone);
      List<Integer> offsets = new ArrayList<>();
      List<byte[]> shorts = new ArrayList<>();
      List<byte[]> longs = new ArrayList<>();
      Instant probe = Instant.parse("2024-01-01T00:00:00Z");
      add(rules, names, probe, offsets, shorts, longs);
      ZoneOffsetTransition next = rules.nextTransition(probe);
      if (next != null) {
        add(rules, names, next.getInstant(), offsets, shorts, longs);
      }
      int[] values = new int[offsets.size()];
      for (int i = 0; i < values.length; i++) {
        values[i] = offsets.get(i);
      }
      return new ZoneNames(values, shorts.toArray(byte[][]::new), longs.toArray(byte[][]::new));
    }

    private static void add(
        ZoneRules rules,
        TimeZone names,
        Instant at,
        List<Integer> offsets,
        List<byte[]> shorts,
        List<byte[]> longs) {
      int offset = rules.getOffset(at).getTotalSeconds();
      if (offsets.contains(offset)) {
        return;
      }
      boolean daylight = rules.isDaylightSavings(at);
      offsets.add(offset);
      shorts.add(
          names
              .getDisplayName(daylight, TimeZone.SHORT, Locale.US)
              .getBytes(StandardCharsets.UTF_8));
      longs.add(
          names
              .getDisplayName(daylight, TimeZone.LONG, Locale.US)
              .getBytes(StandardCharsets.UTF_8));
    }
  }
}
