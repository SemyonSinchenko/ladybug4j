package io.github.semyonsinchenko.ladybug4j.common.types.internal;

/**
 * Allocation-free {@code INTERVAL} steps over the two words of the native 16-byte value: {@code
 * word0} holds {@code months} in its low half and {@code days} in its high half, and {@code micros}
 * is the second word.
 *
 * <p>Equality, order and hashing use the normalized key {@code (keyDays, keyMicro)}, where one
 * month is 30 days and one day is 24 hours. Arithmetic works field by field. Java has no two-word
 * return value, so an operation with an {@code INTERVAL} result has a {@code ...Word0} and a {@code
 * ...Micros} method over the same operands, and a separate overflow predicate; the result methods
 * wrap when the predicate holds. A zero divisor is the caller's to reject: the division methods
 * divide by one instead, so they never throw.
 */
public final class IntervalMath {

  public static final long MICROS_PER_DAY = 86_400_000_000L;
  public static final int DAYS_PER_MONTH = 30;

  /** Native {@code Date::MIN_YEAR}, the lowest year a month step accepts. */
  public static final int MIN_YEAR = -290307;

  /** Native {@code Date::MAX_YEAR}, the highest year a month step accepts. */
  public static final int MAX_YEAR = 294247;

  /** The result of a date step whose month step left the native year range. */
  public static final long MONTH_STEP_FAILED = Long.MIN_VALUE;

  private static final int MONTHS_PER_YEAR = 12;
  private static final long LOW_HALF = 0xFFFF_FFFFL;
  private static final long DAYS_0000_03_01_TO_1970 = 719_468;
  private static final int DAYS_PER_ERA = 146_097;

  private IntervalMath() {}

  public static long word0(int months, int days) {
    return (months & LOW_HALF) | ((long) days << 32);
  }

  public static int months(long word0) {
    return (int) word0;
  }

  public static int days(long word0) {
    return (int) (word0 >> 32);
  }

  // Normalized key.

  /** {@code 30 * months + days + floorDiv(micros, MICROS_PER_DAY)}; it cannot overflow. */
  public static long keyDays(long word0, long micros) {
    return DAYS_PER_MONTH * (long) months(word0)
        + days(word0)
        + Math.floorDiv(micros, MICROS_PER_DAY);
  }

  /** {@code floorMod(micros, MICROS_PER_DAY)}. */
  public static long keyMicro(long micros) {
    return Math.floorMod(micros, MICROS_PER_DAY);
  }

  public static int compare(long leftWord0, long leftMicros, long rightWord0, long rightMicros) {
    int days = Long.compare(keyDays(leftWord0, leftMicros), keyDays(rightWord0, rightMicros));
    return days != 0 ? days : Long.compare(keyMicro(leftMicros), keyMicro(rightMicros));
  }

  public static boolean equal(long leftWord0, long leftMicros, long rightWord0, long rightMicros) {
    return keyDays(leftWord0, leftMicros) == keyDays(rightWord0, rightMicros)
        && keyMicro(leftMicros) == keyMicro(rightMicros);
  }

  // Canonical spelling of a key: whole months, then days, then one sign of time.

  public static long canonicalWord0(long word0, long micros) {
    long total = canonicalTotalDays(word0, micros);
    int canonicalMonths = canonicalMonths(total);
    return word0(canonicalMonths, clampToInt(total - DAYS_PER_MONTH * (long) canonicalMonths));
  }

  public static long canonicalMicros(long word0, long micros) {
    long total = canonicalTotalDays(word0, micros);
    long left = total - DAYS_PER_MONTH * (long) canonicalMonths(total);
    return canonicalRemainder(word0, micros) + (left - clampToInt(left)) * MICROS_PER_DAY;
  }

  private static long truncatedTotalDays(long word0, long micros) {
    return DAYS_PER_MONTH * (long) months(word0) + days(word0) + micros / MICROS_PER_DAY;
  }

  private static long canonicalTotalDays(long word0, long micros) {
    long remainder = micros % MICROS_PER_DAY;
    long total = truncatedTotalDays(word0, micros);
    if (total > 0 && remainder < 0) {
      return total - 1;
    }
    return total < 0 && remainder > 0 ? total + 1 : total;
  }

  /** The sub-day part, given the sign of the day total it was borrowed against. */
  private static long canonicalRemainder(long word0, long micros) {
    long remainder = micros % MICROS_PER_DAY;
    long total = truncatedTotalDays(word0, micros);
    if (total > 0 && remainder < 0) {
      return remainder + MICROS_PER_DAY;
    }
    return total < 0 && remainder > 0 ? remainder - MICROS_PER_DAY : remainder;
  }

  private static int canonicalMonths(long total) {
    return clampToInt(total / DAYS_PER_MONTH);
  }

  private static int clampToInt(long value) {
    return (int) Math.max(Integer.MIN_VALUE, Math.min(Integer.MAX_VALUE, value));
  }

  // Field-wise addition and subtraction.

  public static long addWord0(long leftWord0, long rightWord0) {
    return word0(months(leftWord0) + months(rightWord0), days(leftWord0) + days(rightWord0));
  }

  public static long addMicros(long leftMicros, long rightMicros) {
    return leftMicros + rightMicros;
  }

  public static boolean addOverflows(
      long leftWord0, long leftMicros, long rightWord0, long rightMicros) {
    long months = (long) months(leftWord0) + months(rightWord0);
    long days = (long) days(leftWord0) + days(rightWord0);
    long micros = leftMicros + rightMicros;
    return months != (int) months
        || days != (int) days
        || ((leftMicros ^ micros) & (rightMicros ^ micros)) < 0;
  }

  public static long subtractWord0(long leftWord0, long rightWord0) {
    return word0(months(leftWord0) - months(rightWord0), days(leftWord0) - days(rightWord0));
  }

  public static long subtractMicros(long leftMicros, long rightMicros) {
    return leftMicros - rightMicros;
  }

  public static boolean subtractOverflows(
      long leftWord0, long leftMicros, long rightWord0, long rightMicros) {
    long months = (long) months(leftWord0) - months(rightWord0);
    long days = (long) days(leftWord0) - days(rightWord0);
    long micros = leftMicros - rightMicros;
    return months != (int) months
        || days != (int) days
        || ((leftMicros ^ rightMicros) & (leftMicros ^ micros)) < 0;
  }

  // Multiplication by an INT64 factor.

  public static long multiplyWord0(long word0, long factor) {
    return word0((int) (months(word0) * factor), (int) (days(word0) * factor));
  }

  public static long multiplyMicros(long micros, long factor) {
    return micros * factor;
  }

  public static boolean multiplyOverflows(long word0, long micros, long factor) {
    return !productFitsInt(months(word0), factor)
        || !productFitsInt(days(word0), factor)
        || Math.multiplyHigh(micros, factor) != (micros * factor) >> 63;
  }

  private static boolean productFitsInt(int field, long factor) {
    long product = field * factor;
    return Math.multiplyHigh(field, factor) == product >> 63 && product == (int) product;
  }

  // Division by an INT64 divisor: months, then the month remainder as days, then the day remainder
  // as micros, each truncated toward zero.

  public static long divideWord0(long word0, long micros, long divisor) {
    long safe = divisor == 0 ? 1 : divisor;
    long monthQuotient = months(word0) / safe;
    return word0((int) monthQuotient, (int) (dividendDays(word0, safe) / safe));
  }

  public static long divideMicros(long word0, long micros, long divisor) {
    long safe = divisor == 0 ? 1 : divisor;
    long dayRemainder = dividendDays(word0, safe) % safe;
    long carryLow = dayRemainder * MICROS_PER_DAY;
    long carryHigh = Math.multiplyHigh(dayRemainder, MICROS_PER_DAY);
    long low = Int128Math.addLow(micros, carryLow);
    long high = Int128Math.addHigh(micros, micros >> 63, carryLow, carryHigh);
    return Int128Math.divideLow(low, high, safe, safe >> 63);
  }

  public static boolean divideOverflows(long word0, long micros, long divisor) {
    long safe = divisor == 0 ? 1 : divisor;
    long monthQuotient = months(word0) / safe;
    long dayQuotient = dividendDays(word0, safe) / safe;
    long dayRemainder = dividendDays(word0, safe) % safe;
    long carryLow = dayRemainder * MICROS_PER_DAY;
    long carryHigh = Math.multiplyHigh(dayRemainder, MICROS_PER_DAY);
    long low = Int128Math.addLow(micros, carryLow);
    long high = Int128Math.addHigh(micros, micros >> 63, carryLow, carryHigh);
    long quotientLow = Int128Math.divideLow(low, high, safe, safe >> 63);
    long quotientHigh = Int128Math.divideHigh(low, high, safe, safe >> 63);
    return monthQuotient != (int) monthQuotient
        || dayQuotient != (int) dayQuotient
        || quotientHigh != quotientLow >> 63;
  }

  private static long dividendDays(long word0, long divisor) {
    long months = months(word0);
    return days(word0) + (months - months / divisor * divisor) * DAYS_PER_MONTH;
  }

  // DATE steps. Results are exact day counts; a caller checks them with dateFails.

  /** {@code date + interval}: the exact day count, or {@link #MONTH_STEP_FAILED}. */
  public static long dateAdd(int date, long word0, long micros) {
    return dateStep(date, months(word0), days(word0), micros / MICROS_PER_DAY);
  }

  /** {@code date - interval} by the exact negation, or {@link #MONTH_STEP_FAILED}. */
  public static long dateSubtract(int date, long word0, long micros) {
    return dateStep(date, -(long) months(word0), -(long) days(word0), -(micros / MICROS_PER_DAY));
  }

  /** Whether a date step's result is not a {@code DATE}. */
  public static boolean dateFails(long result) {
    return result != (int) result;
  }

  public static long dateDifference(int left, int right) {
    return (long) left - right;
  }

  private static long dateStep(int date, long months, long days, long wholeDays) {
    long result = date;
    if (months != 0) {
      long step = monthStep(date, months);
      int year = packedYear(step);
      if (year < MIN_YEAR || year > MAX_YEAR) {
        return MONTH_STEP_FAILED;
      }
      result = epochDay(year, packedMonth(step), packedDay(step));
    }
    return result + days + wholeDays;
  }

  /** Whether the month step of {@code date + months} leaves the native year range. */
  public static boolean monthStepFails(int date, long months) {
    if (months == 0) {
      return false;
    }
    int year = packedYear(monthStep(date, months));
    return year < MIN_YEAR || year > MAX_YEAR;
  }

  /** The year native's month step reaches, before its range check. */
  public static int monthStepYear(int date, long months) {
    return packedYear(monthStep(date, months));
  }

  /** The month native's month step reaches. */
  public static int monthStepMonth(int date, long months) {
    return packedMonth(monthStep(date, months));
  }

  /** The day native's month step reaches, clamped to the month's end. */
  public static int monthStepDay(int date, long months) {
    return packedDay(monthStep(date, months));
  }

  /** The civil date of {@code date + months}, packed as {@code year << 16 | month << 8 | day}. */
  private static long monthStep(int date, long months) {
    long shifted = date + DAYS_0000_03_01_TO_1970;
    long era = Math.floorDiv(shifted, DAYS_PER_ERA);
    long dayOfEra = shifted - era * DAYS_PER_ERA;
    long yearOfEra = (dayOfEra - dayOfEra / 1460 + dayOfEra / 36_524 - dayOfEra / 146_096) / 365;
    long dayOfYear = dayOfEra - (365 * yearOfEra + yearOfEra / 4 - yearOfEra / 100);
    long monthIndex = (5 * dayOfYear + 2) / 153;
    int day = (int) (dayOfYear - (153 * monthIndex + 2) / 5 + 1);
    long month = monthIndex < 10 ? monthIndex + 3 : monthIndex - 9;
    long year = yearOfEra + era * 400 + (month <= 2 ? 1 : 0);
    long yearStep = months / MONTHS_PER_YEAR;
    year += yearStep;
    month += months - yearStep * MONTHS_PER_YEAR;
    if (month > MONTHS_PER_YEAR) {
      year++;
      month -= MONTHS_PER_YEAR;
    } else if (month <= 0) {
      year--;
      month += MONTHS_PER_YEAR;
    }
    int clamped = Math.min(day, monthLength(year, (int) month));
    return year << 16 | month << 8 | clamped;
  }

  private static int packedYear(long step) {
    return (int) (step >> 16);
  }

  private static int packedMonth(long step) {
    return (int) (step >> 8 & 0xFF);
  }

  private static int packedDay(long step) {
    return (int) (step & 0xFF);
  }

  private static int monthLength(long year, int month) {
    if (month == 2) {
      return year % 4 == 0 && (year % 100 != 0 || year % 400 == 0) ? 29 : 28;
    }
    return month == 4 || month == 6 || month == 9 || month == 11 ? 30 : 31;
  }

  private static long epochDay(int year, int month, int day) {
    long shiftedYear = (long) year - (month <= 2 ? 1 : 0);
    long era = Math.floorDiv(shiftedYear, 400);
    long yearOfEra = shiftedYear - era * 400;
    long monthIndex = month > 2 ? month - 3 : month + 9;
    long dayOfYear = (153 * monthIndex + 2) / 5 + day - 1;
    long dayOfEra = yearOfEra * 365 + yearOfEra / 4 - yearOfEra / 100 + dayOfYear;
    return era * DAYS_PER_ERA + dayOfEra - DAYS_0000_03_01_TO_1970;
  }

  // TIMESTAMP steps, in microseconds since the epoch: the date rule on the floored day, then the
  // signed sub-day remainder with one carry.

  public static long timestampAdd(long timestamp, long word0, long micros) {
    return timestampValue(
        timestamp, months(word0), days(word0), micros / MICROS_PER_DAY, micros % MICROS_PER_DAY);
  }

  public static boolean timestampAddFails(long timestamp, long word0, long micros) {
    return timestampFails(
        timestamp, months(word0), days(word0), micros / MICROS_PER_DAY, micros % MICROS_PER_DAY);
  }

  public static long timestampSubtract(long timestamp, long word0, long micros) {
    return timestampValue(
        timestamp,
        -(long) months(word0),
        -(long) days(word0),
        -(micros / MICROS_PER_DAY),
        -(micros % MICROS_PER_DAY));
  }

  public static boolean timestampSubtractFails(long timestamp, long word0, long micros) {
    return timestampFails(
        timestamp,
        -(long) months(word0),
        -(long) days(word0),
        -(micros / MICROS_PER_DAY),
        -(micros % MICROS_PER_DAY));
  }

  /** The floored day of a timestamp, the date its month step starts from. */
  public static int timestampDate(long timestamp) {
    return (int) Math.floorDiv(timestamp, MICROS_PER_DAY);
  }

  private static long timestampValue(
      long timestamp, long months, long days, long wholeDays, long remainder) {
    long time = Math.floorMod(timestamp, MICROS_PER_DAY) + remainder;
    long dayCount = dateStep(timestampDate(timestamp), months, days, wholeDays) + carry(time);
    return dayCount * MICROS_PER_DAY + (time - carry(time) * MICROS_PER_DAY);
  }

  private static boolean timestampFails(
      long timestamp, long months, long days, long wholeDays, long remainder) {
    long stepped = dateStep(timestampDate(timestamp), months, days, wholeDays);
    if (stepped == MONTH_STEP_FAILED) {
      return true;
    }
    long time = Math.floorMod(timestamp, MICROS_PER_DAY) + remainder;
    long dayCount = stepped + carry(time);
    // The day's start may lie below INT64_MIN while the timestamp itself fits, so the check is on
    // the 128-bit sum.
    long product = dayCount * MICROS_PER_DAY;
    long sum = product + (time - carry(time) * MICROS_PER_DAY);
    long high =
        Math.multiplyHigh(dayCount, MICROS_PER_DAY)
            + (Long.compareUnsigned(sum, product) < 0 ? 1 : 0);
    return high != sum >> 63;
  }

  private static long carry(long time) {
    if (time >= MICROS_PER_DAY) {
      return 1;
    }
    return time < 0 ? -1 : 0;
  }

  /** The zero-month, one-signed {@code left - right}; the difference always fits. */
  public static long timestampDifferenceWord0(long left, long right) {
    long magnitude = left >= right ? left - right : right - left;
    int days = (int) Long.divideUnsigned(magnitude, MICROS_PER_DAY);
    return word0(0, left < right ? -days : days);
  }

  public static long timestampDifferenceMicros(long left, long right) {
    long magnitude = left >= right ? left - right : right - left;
    long micros = Long.remainderUnsigned(magnitude, MICROS_PER_DAY);
    return left < right ? -micros : micros;
  }
}
