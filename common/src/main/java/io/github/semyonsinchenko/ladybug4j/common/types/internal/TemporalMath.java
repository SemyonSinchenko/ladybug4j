package io.github.semyonsinchenko.ladybug4j.common.types.internal;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Locale;

/**
 * Allocation-free calendar steps over a {@code DATE} day count and a microsecond timestamp, in the
 * proleptic Gregorian calendar with astronomical years (year 0 is 1 BC). The units and their
 * meaning follow Spark 4.0.1, plus {@code DECADE}, {@code CENTURY} and {@code MILLENNIUM}, which
 * Spark lacks: a century starts in a year ending in 01, so a truncated value stays in the century
 * that {@link #part} reports.
 */
public final class TemporalMath {

  public static final long MICROS_PER_SECOND = 1_000_000L;
  public static final long MICROS_PER_DAY = 86_400_000_000L;

  public static final int YEAR = 0;
  public static final int YEAR_OF_WEEK = 1;
  public static final int QUARTER = 2;
  public static final int MONTH = 3;
  public static final int WEEK = 4;
  public static final int DAY = 5;
  public static final int DAY_OF_WEEK = 6;
  public static final int DAY_OF_WEEK_ISO = 7;
  public static final int DAY_OF_YEAR = 8;
  public static final int HOUR = 9;
  public static final int MINUTE = 10;
  public static final int SECOND = 11;
  public static final int MILLISECOND = 12;
  public static final int MICROSECOND = 13;
  public static final int DECADE = 14;
  public static final int CENTURY = 15;
  public static final int MILLENNIUM = 16;

  /** Spark {@code weekday}: Monday 0 to Sunday 6. */
  public static final int WEEKDAY = 17;

  /** The epoch units of the epoch conversions. */
  public static final int EPOCH_SECONDS = 0;

  public static final int EPOCH_MILLIS = 1;
  public static final int EPOCH_MICROS = 2;

  /**
   * The result of {@link #partUnit}, {@link #intervalPartUnit} and {@link #truncUnit} on no match.
   */
  public static final int UNKNOWN_UNIT = -1;

  private static final long MICROS_PER_MINUTE = 60_000_000L;
  private static final long MICROS_PER_HOUR = 3_600_000_000L;
  private static final long MICROS_PER_MILLI = 1_000L;
  private static final int DAYS_PER_ERA = 146_097;
  private static final int EPOCH_SHIFT = 719_468;

  private TemporalMath() {}

  /** The {@code date_part} unit over dates and timestamps, in any letter case. */
  public static int partUnit(String text) {
    return switch (text.toUpperCase(Locale.ROOT)) {
      case "YEAR", "Y", "YEARS", "YR", "YRS" -> YEAR;
      case "YEAROFWEEK" -> YEAR_OF_WEEK;
      case "QUARTER", "QTR" -> QUARTER;
      case "MONTH", "MON", "MONS", "MONTHS" -> MONTH;
      case "WEEK", "W", "WEEKS" -> WEEK;
      case "DAY", "D", "DAYS" -> DAY;
      case "DAYOFWEEK", "DOW" -> DAY_OF_WEEK;
      case "DAYOFWEEK_ISO", "DOW_ISO" -> DAY_OF_WEEK_ISO;
      case "DOY" -> DAY_OF_YEAR;
      case "HOUR", "H", "HOURS", "HR", "HRS" -> HOUR;
      case "MINUTE", "M", "MIN", "MINS", "MINUTES" -> MINUTE;
      case "SECOND", "S", "SEC", "SECONDS", "SECS" -> SECOND;
      case "DECADE", "DEC", "DECADES", "DECS" -> DECADE;
      case "CENTURY", "CENT", "CENTURIES", "C" -> CENTURY;
      case "MILLENNIUM", "MIL", "MILLENNIUMS", "MILLENNIA", "MILS", "MILLENIUM", "MILLENIUMS" ->
          MILLENNIUM;
      default -> UNKNOWN_UNIT;
    };
  }

  /** The {@code date_part} unit over intervals, in any letter case. */
  public static int intervalPartUnit(String text) {
    int unit = partUnit(text);
    return switch (unit) {
      case YEAR, MONTH, DAY, HOUR, MINUTE, SECOND -> unit;
      default -> UNKNOWN_UNIT;
    };
  }

  /** The {@code date_trunc} unit, in any letter case. */
  public static int truncUnit(String text) {
    return switch (text.toUpperCase(Locale.ROOT)) {
      case "YEAR", "YYYY", "YY" -> YEAR;
      case "QUARTER" -> QUARTER;
      case "MONTH", "MON", "MM" -> MONTH;
      case "WEEK" -> WEEK;
      case "DAY", "DD" -> DAY;
      case "HOUR" -> HOUR;
      case "MINUTE" -> MINUTE;
      case "SECOND" -> SECOND;
      case "MILLISECOND" -> MILLISECOND;
      case "MICROSECOND" -> MICROSECOND;
      case "DECADE", "DEC", "DECADES", "DECS" -> DECADE;
      case "CENTURY", "CENT", "CENTURIES", "C" -> CENTURY;
      case "MILLENNIUM", "MIL", "MILLENNIUMS", "MILLENNIA", "MILS", "MILLENIUM", "MILLENIUMS" ->
          MILLENNIUM;
      default -> UNKNOWN_UNIT;
    };
  }

  /** The astronomical year of {@code days}. */
  public static int year(int days) {
    return yearOfDay(days);
  }

  private static int yearOfDay(long days) {
    long shifted = days + EPOCH_SHIFT;
    long era = Math.floorDiv(shifted, DAYS_PER_ERA);
    int dayOfEra = (int) (shifted - era * DAYS_PER_ERA);
    int yearOfEra = yearOfEra(dayOfEra);
    int marchDay = dayOfEra - (365 * yearOfEra + yearOfEra / 4 - yearOfEra / 100);
    int marchMonth = (5 * marchDay + 2) / 153;
    return (int) (yearOfEra + era * 400) + (marchMonth >= 10 ? 1 : 0);
  }

  /** The month of {@code days}, 1 to 12. */
  public static int month(int days) {
    int marchMonth = marchMonth(days);
    return marchMonth < 10 ? marchMonth + 3 : marchMonth - 9;
  }

  /** The day of the month of {@code days}, 1 to 31. */
  public static int dayOfMonth(int days) {
    int marchDay = marchDay(days);
    return marchDay - (153 * ((5 * marchDay + 2) / 153) + 2) / 5 + 1;
  }

  /** The day of the year of {@code days}, 1 to 366. */
  public static int dayOfYear(int days) {
    return (int) ((long) days - daysFromCivil(year(days), 1, 1)) + 1;
  }

  /** The day of the week of {@code days}: Monday 1 to Sunday 7. */
  public static int dayOfWeekIso(int days) {
    return Math.floorMod((long) days + 3, 7) + 1;
  }

  /** The ISO week of {@code days}, 1 to 53; its Thursday may lie past the DATE range. */
  public static int isoWeek(int days) {
    long thursday = (long) days + 4 - dayOfWeekIso(days);
    return (int) ((thursday - daysFromCivil(yearOfDay(thursday), 1, 1)) / 7) + 1;
  }

  /** The year that the ISO week of {@code days} belongs to. */
  public static int isoYear(int days) {
    return yearOfDay((long) days + 4 - dayOfWeekIso(days));
  }

  /** The day count of a civil date, which the caller has validated. */
  public static long daysFromCivil(long year, int month, int day) {
    long marchYear = month <= 2 ? year - 1 : year;
    long era = Math.floorDiv(marchYear, 400);
    long yearOfEra = marchYear - era * 400;
    int marchMonth = month > 2 ? month - 3 : month + 9;
    long dayOfYear = (153L * marchMonth + 2) / 5 + day - 1;
    long dayOfEra = yearOfEra * 365 + yearOfEra / 4 - yearOfEra / 100 + dayOfYear;
    return era * DAYS_PER_ERA + dayOfEra - EPOCH_SHIFT;
  }

  /** Whether {@code year} is a leap year. */
  public static boolean isLeapYear(long year) {
    return (year & 3) == 0 && (year % 100 != 0 || year % 400 == 0);
  }

  /** The number of days in a month. */
  public static int daysInMonth(long year, int month) {
    return switch (month) {
      case 2 -> isLeapYear(year) ? 29 : 28;
      case 4, 6, 9, 11 -> 30;
      default -> 31;
    };
  }

  /** The last day of the month of {@code days}. */
  public static int lastDayOfMonth(int days) {
    return (int) lastDayValue(days);
  }

  /** Whether the month of {@code days} ends past the DATE range. */
  public static boolean lastDayOverflows(int days) {
    long last = lastDayValue(days);
    return last != (int) last;
  }

  private static long lastDayValue(int days) {
    int year = year(days);
    int month = month(days);
    return daysFromCivil(year, month, daysInMonth(year, month));
  }

  /** The value of date {@code unit} of {@code days}; time units are 0. */
  public static int part(int unit, int days) {
    return switch (unit) {
      case YEAR -> year(days);
      case YEAR_OF_WEEK -> isoYear(days);
      case QUARTER -> (month(days) + 2) / 3;
      case MONTH -> month(days);
      case WEEK -> isoWeek(days);
      case DAY -> dayOfMonth(days);
      case DAY_OF_WEEK -> dayOfWeekIso(days) % 7 + 1;
      case DAY_OF_WEEK_ISO -> dayOfWeekIso(days);
      case DAY_OF_YEAR -> dayOfYear(days);
      case WEEKDAY -> dayOfWeekIso(days) - 1;
      case DECADE -> Math.floorDiv(year(days), 10);
      case CENTURY -> period(year(days), 100);
      case MILLENNIUM -> period(year(days), 1000);
      default -> 0;
    };
  }

  /** The value of {@code unit} of a microsecond timestamp; seconds are whole. */
  public static int partOfTimestamp(int unit, long micros) {
    long timeOfDay = Math.floorMod(micros, MICROS_PER_DAY);
    return switch (unit) {
      case HOUR -> (int) (timeOfDay / MICROS_PER_HOUR);
      case MINUTE -> (int) (timeOfDay / MICROS_PER_MINUTE % 60);
      case SECOND -> (int) (timeOfDay / MICROS_PER_SECOND % 60);
      default -> part(unit, (int) Math.floorDiv(micros, MICROS_PER_DAY));
    };
  }

  /** The seconds of a timestamp with their fraction, in microseconds: {@code DECIMAL(8,6)}. */
  public static int secondMicros(long micros) {
    return (int) (Math.floorMod(micros, MICROS_PER_DAY) % MICROS_PER_MINUTE);
  }

  /** The date {@code days} truncated to {@code unit}; a unit finer than a day keeps it. */
  public static long truncDate(int unit, int days) {
    int year = year(days);
    return switch (unit) {
      case YEAR -> daysFromCivil(year, 1, 1);
      case QUARTER -> daysFromCivil(year, (month(days) - 1) / 3 * 3 + 1, 1);
      case MONTH -> daysFromCivil(year, month(days), 1);
      case WEEK -> (long) days - dayOfWeekIso(days) + 1;
      case DECADE -> daysFromCivil(Math.floorDiv(year, 10) * 10L, 1, 1);
      case CENTURY -> daysFromCivil(periodStart(year, 100), 1, 1);
      case MILLENNIUM -> daysFromCivil(periodStart(year, 1000), 1, 1);
      default -> days;
    };
  }

  /** The microsecond timestamp truncated to {@code unit}, which is a time unit. */
  public static long truncTime(int unit, long micros) {
    long size =
        switch (unit) {
          case HOUR -> MICROS_PER_HOUR;
          case MINUTE -> MICROS_PER_MINUTE;
          case SECOND -> MICROS_PER_SECOND;
          case MILLISECOND -> MICROS_PER_MILLI;
          default -> 1;
        };
    return micros - Math.floorMod(micros, size);
  }

  /**
   * A part of an interval, as Spark carries it: months into years, and whole days of the time into
   * the day part. Every part keeps the sign of its field.
   */
  public static int intervalPart(int unit, long word0, long micros) {
    int months = IntervalMath.months(word0);
    return switch (unit) {
      case YEAR -> months / 12;
      case MONTH -> months % 12;
      case DAY -> (int) (IntervalMath.days(word0) + micros / MICROS_PER_DAY);
      case HOUR -> (int) (micros % MICROS_PER_DAY / MICROS_PER_HOUR);
      default -> (int) (micros % MICROS_PER_HOUR / MICROS_PER_MINUTE);
    };
  }

  /** Whether the day part of an interval leaves {@code INT32}. */
  public static boolean intervalDayOverflows(long word0, long micros) {
    long days = IntervalMath.days(word0) + micros / MICROS_PER_DAY;
    return days != (int) days;
  }

  /** The seconds of an interval with their fraction, in microseconds: {@code DECIMAL(8,6)}. */
  public static int intervalSecondMicros(long micros) {
    return (int) (micros % MICROS_PER_MINUTE);
  }

  /** The microseconds in one epoch unit. */
  public static long epochFactor(int unit) {
    return switch (unit) {
      case EPOCH_SECONDS -> MICROS_PER_SECOND;
      case EPOCH_MILLIS -> MICROS_PER_MILLI;
      default -> 1L;
    };
  }

  /** The timestamp truncated to {@code unit}; wraps when {@link #truncOverflows} holds. */
  public static long truncTimestamp(int unit, long micros) {
    if (isTimeUnit(unit)) {
      return truncTime(unit, micros);
    }
    return truncDate(unit, (int) Math.floorDiv(micros, MICROS_PER_DAY)) * MICROS_PER_DAY;
  }

  /** Whether truncating the timestamp to {@code unit} leaves the {@code INT64} range. */
  public static boolean truncOverflows(int unit, long micros) {
    if (isTimeUnit(unit)) {
      return truncTime(unit, micros) > micros;
    }
    long days = truncDate(unit, (int) Math.floorDiv(micros, MICROS_PER_DAY));
    return Math.multiplyHigh(days, MICROS_PER_DAY) != ((days * MICROS_PER_DAY) >> 63);
  }

  /** Whether {@code (year, month, day)} is a date that {@code make_date} accepts. */
  public static boolean isValidCivil(long year, long month, long day) {
    return year >= 1
        && year <= IntervalMath.MAX_YEAR
        && month >= 1
        && month <= 12
        && day >= 1
        && day <= daysInMonth(year, (int) month);
  }

  /** The {@code word0} of an interval of {@code value} units; wraps on overflow. */
  public static long intervalOfWord0(int unit, long value) {
    return switch (unit) {
      case YEAR -> IntervalMath.word0((int) (value * 12), 0);
      case MONTH -> IntervalMath.word0((int) value, 0);
      case DAY -> IntervalMath.word0(0, (int) value);
      default -> 0L;
    };
  }

  /** The microseconds of an interval of {@code value} units; wraps on overflow. */
  public static long intervalOfMicros(int unit, long value) {
    return switch (unit) {
      case YEAR, MONTH, DAY -> 0L;
      default -> value * intervalUnitMicros(unit);
    };
  }

  /** Whether an interval of {@code value} units leaves its field's range. */
  public static boolean intervalOfOverflows(int unit, long value) {
    return switch (unit) {
      case YEAR -> value > Integer.MAX_VALUE / 12 || value < Integer.MIN_VALUE / 12;
      case MONTH, DAY -> value != (int) value;
      default -> {
        long factor = intervalUnitMicros(unit);
        yield Math.multiplyHigh(value, factor) != ((value * factor) >> 63);
      }
    };
  }

  private static long intervalUnitMicros(int unit) {
    return switch (unit) {
      case HOUR -> MICROS_PER_HOUR;
      case MINUTE -> MICROS_PER_MINUTE;
      case SECOND -> MICROS_PER_SECOND;
      case MILLISECOND -> MICROS_PER_MILLI;
      default -> 1L;
    };
  }

  /**
   * The start of the epoch-anchored bucket of width {@code (word0, micros)} that holds {@code
   * value}, in microseconds. A width with months steps through the calendar, so its buckets are
   * found by bisection on the bucket index. The result is unspecified when {@link #bucketFails}
   * holds.
   */
  public static long bucket(long word0, long micros, long value) {
    if (IntervalMath.months(word0) == 0) {
      long width = IntervalMath.days(word0) * MICROS_PER_DAY + micros;
      return Math.floorDiv(value, width) * width;
    }
    return bucketStart(word0, micros, bucketIndex(word0, micros, value));
  }

  /** Whether the bucket of {@code value} leaves the {@code INT64} range. */
  public static boolean bucketFails(long word0, long micros, long value) {
    if (IntervalMath.months(word0) == 0) {
      long width = IntervalMath.days(word0) * MICROS_PER_DAY + micros;
      long index = Math.floorDiv(value, width);
      return Math.multiplyHigh(index, width) != ((index * width) >> 63);
    }
    return bucketIndex(word0, micros, value) == Long.MIN_VALUE;
  }

  /** The bucket of a date; unspecified when {@link #dateBucketFails} holds. */
  public static int dateBucket(long word0, long micros, int days) {
    return dateOfMicros(bucket(word0, micros, days * MICROS_PER_DAY));
  }

  /** Whether the date has no microsecond value or its bucket leaves the range. */
  public static boolean dateBucketFails(long word0, long micros, int days) {
    long value = days * MICROS_PER_DAY;
    if (Math.multiplyHigh(days, MICROS_PER_DAY) != (value >> 63)
        || bucketFails(word0, micros, value)) {
      return true;
    }
    long bucketDay = Math.floorDiv(bucket(word0, micros, value), MICROS_PER_DAY);
    return bucketDay != (int) bucketDay;
  }

  /** The index of the calendar bucket of {@code value}, or {@code Long.MIN_VALUE} out of range. */
  private static long bucketIndex(long word0, long micros, long value) {
    long low = value >= 0 ? 0 : -1;
    long high = value >= 0 ? 1 : 0;
    if (value >= 0) {
      while (bucketStartFits(word0, micros, high) && bucketStart(word0, micros, high) <= value) {
        low = high;
        if (high > Integer.MAX_VALUE / 2) {
          return Long.MIN_VALUE;
        }
        high *= 2;
      }
    } else {
      while (!bucketStartFits(word0, micros, low) || bucketStart(word0, micros, low) > value) {
        high = low;
        if (low < Integer.MIN_VALUE / 2) {
          return Long.MIN_VALUE;
        }
        low *= 2;
      }
    }
    while (high - low > 1) {
      long middle = low + (high - low) / 2;
      if (bucketStartFits(word0, micros, middle) && bucketStart(word0, micros, middle) <= value) {
        low = middle;
      } else {
        high = middle;
      }
    }
    return bucketStartFits(word0, micros, low) ? low : Long.MIN_VALUE;
  }

  private static boolean bucketStartFits(long word0, long micros, long index) {
    long months = IntervalMath.months(word0) * index;
    long days = IntervalMath.days(word0) * index;
    if (months != (int) months
        || days != (int) days
        || Math.multiplyHigh(micros, index) != ((micros * index) >> 63)) {
      return false;
    }
    long start = monthStart(months) + days;
    if (Math.multiplyHigh(start, MICROS_PER_DAY) != ((start * MICROS_PER_DAY) >> 63)) {
      return false;
    }
    long base = start * MICROS_PER_DAY;
    long step = micros * index;
    long sum = base + step;
    return ((base ^ sum) & (step ^ sum)) >= 0;
  }

  private static long bucketStart(long word0, long micros, long index) {
    long months = IntervalMath.months(word0) * index;
    long days = IntervalMath.days(word0) * index;
    return (monthStart(months) + days) * MICROS_PER_DAY + micros * index;
  }

  /** The day count of the first day of the month {@code months} after January 1970. */
  private static long monthStart(long months) {
    return daysFromCivil(1970 + Math.floorDiv(months, 12), (int) Math.floorMod(months, 12) + 1, 1);
  }

  /** The wall-clock microseconds of an instant in {@code zone}; wraps when it overflows. */
  public static long instantToLocal(long zone, long micros) {
    return micros
        + TimeZones.offsetAtInstant(zone, Math.floorDiv(micros, MICROS_PER_SECOND))
            * MICROS_PER_SECOND;
  }

  public static boolean instantToLocalFails(long zone, long micros) {
    long offset =
        TimeZones.offsetAtInstant(zone, Math.floorDiv(micros, MICROS_PER_SECOND))
            * MICROS_PER_SECOND;
    long sum = micros + offset;
    return ((micros ^ sum) & (offset ^ sum)) < 0;
  }

  /** The instant of a wall-clock value in {@code zone}; wraps when it overflows. */
  public static long localToInstant(long zone, long micros) {
    return micros
        - TimeZones.offsetAtLocal(zone, Math.floorDiv(micros, MICROS_PER_SECOND))
            * MICROS_PER_SECOND;
  }

  public static boolean localToInstantFails(long zone, long micros) {
    long offset =
        TimeZones.offsetAtLocal(zone, Math.floorDiv(micros, MICROS_PER_SECOND)) * MICROS_PER_SECOND;
    long difference = micros - offset;
    return ((micros ^ offset) & (micros ^ difference)) < 0;
  }

  /**
   * An instant plus an interval in {@code zone}, as Spark: months and days step the local date and
   * keep the wall clock, then the time adds to the instant. The result is unspecified when {@link
   * #instantAddFails} holds.
   */
  public static long instantAdd(long zone, long micros, long word0, long time) {
    return steppedInstant(zone, micros, word0) + time;
  }

  public static boolean instantAddFails(long zone, long micros, long word0, long time) {
    if (stepFails(zone, micros, word0)) {
      return true;
    }
    long base = steppedInstant(zone, micros, word0);
    long sum = base + time;
    return ((base ^ sum) & (time ^ sum)) < 0;
  }

  /** The instant minus an interval: its exact negation, also for a field at its minimum. */
  public static long instantSubtract(long zone, long micros, long word0, long time) {
    if (word0 == 0) {
      return micros - time;
    }
    long local = instantToLocal(zone, micros);
    return localToInstant(zone, IntervalMath.timestampSubtract(local, word0, 0)) - time;
  }

  public static boolean instantSubtractFails(long zone, long micros, long word0, long time) {
    long base = micros;
    if (word0 != 0) {
      if (instantToLocalFails(zone, micros)) {
        return true;
      }
      long local = instantToLocal(zone, micros);
      if (IntervalMath.timestampSubtractFails(local, word0, 0)) {
        return true;
      }
      long stepped = IntervalMath.timestampSubtract(local, word0, 0);
      if (localToInstantFails(zone, stepped)) {
        return true;
      }
      base = localToInstant(zone, stepped);
    }
    long difference = base - time;
    return ((base ^ time) & (base ^ difference)) < 0;
  }

  private static long steppedInstant(long zone, long micros, long word0) {
    if (word0 == 0) {
      return micros;
    }
    long local = instantToLocal(zone, micros);
    return localToInstant(zone, IntervalMath.timestampAdd(local, word0, 0));
  }

  private static boolean stepFails(long zone, long micros, long word0) {
    if (word0 == 0) {
      return false;
    }
    if (instantToLocalFails(zone, micros)) {
      return true;
    }
    long local = instantToLocal(zone, micros);
    return IntervalMath.timestampAddFails(local, word0, 0)
        || localToInstantFails(zone, IntervalMath.timestampAdd(local, word0, 0));
  }

  /**
   * An instant truncated to {@code unit} in {@code zone}. A time unit keeps the instant's offset,
   * so the two hours of a daylight-saving overlap stay apart, as Spark's do; a date unit truncates
   * the local date. The result is unspecified when {@link #instantTruncFails} holds.
   */
  public static long instantTrunc(int unit, long zone, long micros) {
    long local = instantToLocal(zone, micros);
    if (isTimeUnit(unit)) {
      return micros - (local - truncTime(unit, local));
    }
    return localToInstant(zone, truncTimestamp(unit, local));
  }

  public static boolean instantTruncFails(int unit, long zone, long micros) {
    if (instantToLocalFails(zone, micros)) {
      return true;
    }
    long local = instantToLocal(zone, micros);
    if (truncOverflows(unit, local)) {
      return true;
    }
    if (isTimeUnit(unit)) {
      return micros - (local - truncTime(unit, local)) > micros;
    }
    return localToInstantFails(zone, truncTimestamp(unit, local));
  }

  /** Whether {@code seconds} converts to microseconds in the {@code INT64} range. */
  public static boolean secondsFit(double seconds) {
    double micros = seconds * MICROS_PER_SECOND;
    return micros > -0x1p63 && micros < 0x1p63;
  }

  /** The day of a microsecond value, flooring. */
  public static int dateOfMicros(long micros) {
    return (int) Math.floorDiv(micros, MICROS_PER_DAY);
  }

  /** Whether {@code unit} is finer than a day. */
  public static boolean isTimeUnit(int unit) {
    return unit == HOUR
        || unit == MINUTE
        || unit == SECOND
        || unit == MILLISECOND
        || unit == MICROSECOND;
  }

  /** The 1-based century or millennium of {@code year}; year 0 (1 BC) is in period -1. */
  private static int period(int year, int size) {
    return year > 0 ? (year - 1) / size + 1 : year / size - 1;
  }

  private static long periodStart(int year, int size) {
    int period = period(year, size);
    return period > 0 ? (period - 1L) * size + 1 : (long) period * size + 1;
  }

  private static int marchDay(int days) {
    long shifted = (long) days + EPOCH_SHIFT;
    int dayOfEra = (int) (shifted - Math.floorDiv(shifted, DAYS_PER_ERA) * DAYS_PER_ERA);
    int yearOfEra = yearOfEra(dayOfEra);
    return dayOfEra - (365 * yearOfEra + yearOfEra / 4 - yearOfEra / 100);
  }

  private static int marchMonth(int days) {
    return (5 * marchDay(days) + 2) / 153;
  }

  private static int yearOfEra(int dayOfEra) {
    return (dayOfEra - dayOfEra / 1460 + dayOfEra / 36524 - dayOfEra / 146096) / 365;
  }

  /**
   * The wall-clock microseconds of valid fields, or {@code Long.MIN_VALUE}: seconds round to
   * microseconds first, and 60 of them (Spark's leap-second spelling) are the next minute.
   */
  public static long makeLocal(
      long year, long month, long day, long hour, long minute, double seconds) {
    long micros = Math.round(seconds * MICROS_PER_SECOND);
    boolean valid =
        isValidCivil(year, month, day)
            && hour >= 0
            && hour <= 23
            && minute >= 0
            && minute <= 59
            && seconds >= 0
            && micros <= 60 * MICROS_PER_SECOND;
    long days = valid ? daysFromCivil(year, (int) month, (int) day) : 0;
    // The last day whose microseconds plus one day and a minute stay within INT64.
    valid = valid && days < Long.MAX_VALUE / MICROS_PER_DAY - 1;
    return valid
        ? days * MICROS_PER_DAY
            + hour * 3_600L * MICROS_PER_SECOND
            + minute * 60L * MICROS_PER_SECOND
            + micros
        : Long.MIN_VALUE;
  }

  /**
   * Spark's {@code months_between} over wall-clock microseconds: whole months when both days of
   * month agree or both are their month's last, otherwise the month difference plus the second
   * difference over a 31-day month, rounded to 8 digits when {@code roundOff}.
   */
  public static double monthsBetween(long first, long second, boolean roundOff) {
    int firstDays = (int) Math.floorDiv(first, MICROS_PER_DAY);
    int secondDays = (int) Math.floorDiv(second, MICROS_PER_DAY);
    int firstDay = dayOfMonth(firstDays);
    int secondDay = dayOfMonth(secondDays);
    double months =
        (year(firstDays) * 12L + month(firstDays)) - (year(secondDays) * 12L + month(secondDays));
    boolean whole =
        firstDay == secondDay
            || (firstDays == lastDayOfMonth(firstDays) && secondDays == lastDayOfMonth(secondDays));
    long seconds =
        (firstDay - secondDay) * 86_400L
            + Math.floorMod(first, MICROS_PER_DAY) / MICROS_PER_SECOND
            - Math.floorMod(second, MICROS_PER_DAY) / MICROS_PER_SECOND;
    double fraction = months + seconds / (31 * 86_400d);
    double rounded = roundOff ? Math.round(fraction * 1e8) / 1e8 : fraction;
    return whole ? months : rounded;
  }

  private static final String[] WEEKDAYS = {
    "MONDAY", "TUESDAY", "WEDNESDAY", "THURSDAY", "FRIDAY", "SATURDAY", "SUNDAY"
  };

  /** The ISO weekday (Monday 1) of a name's first 2 or 3 letters or its full name, or -1. */
  public static int weekdayOf(MemorySegment name, long start, int length) {
    int found = -1;
    for (int weekday = 0; weekday < WEEKDAYS.length && found < 0; weekday++) {
      String full = WEEKDAYS[weekday];
      boolean matches = length == 2 || length == 3 || length == full.length();
      for (int i = 0; i < length && matches; i++) {
        int letter = name.get(ValueLayout.JAVA_BYTE, start + i);
        int upper = letter >= 'a' && letter <= 'z' ? letter - ('a' - 'A') : letter;
        matches = upper == full.charAt(i);
      }
      found = matches ? weekday + 1 : -1;
    }
    return found;
  }
}
