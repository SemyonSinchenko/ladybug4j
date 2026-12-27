package io.github.semyonsinchenko.ladybug4j.processor.testing;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.IntervalMath;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.TemporalMath;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.TimeZones;
import io.github.semyonsinchenko.ladybug4j.function.kernel.TemporalDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import io.github.semyonsinchenko.ladybug4j.processor.testing.RowReferenceEvaluator.Date;
import io.github.semyonsinchenko.ladybug4j.processor.testing.RowReferenceEvaluator.Int;
import io.github.semyonsinchenko.ladybug4j.processor.testing.RowReferenceEvaluator.Interval;
import io.github.semyonsinchenko.ladybug4j.processor.testing.RowReferenceEvaluator.Timestamp;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.IsoFields;
import java.time.temporal.TemporalAdjusters;
import java.util.List;

/**
 * The row oracle's temporal functions, computed with {@link LocalDate}, {@link BigInteger} and JDK
 * zone rules, independent of the calendar and zone libraries the kernels use. The unit constants
 * and a zone's name are shared with them, and failure messages come from the kernels' failure
 * methods, because the message is not what this oracle checks.
 */
final class TemporalFunctionReference {

  private static final BigInteger DAY = BigInteger.valueOf(86_400_000_000L);
  private static final BigInteger SECOND = BigInteger.valueOf(1_000_000L);
  private static final BigInteger LONG_MIN = BigInteger.valueOf(Long.MIN_VALUE);
  private static final BigInteger LONG_MAX = BigInteger.valueOf(Long.MAX_VALUE);

  private TemporalFunctionReference() {}

  static boolean handles(ScalarImplementation implementation) {
    return switch (implementation.name()) {
      case "TEMPORAL_PART",
          "TEMPORAL_SECOND_PART",
          "INTERVAL_PART",
          "INTERVAL_SECOND_PART",
          "TEMPORAL_TRUNC",
          "LAST_DAY",
          "MAKE_DATE",
          "FROM_EPOCH",
          "TO_EPOCH",
          "UNIX_DATE",
          "DATE_FROM_UNIX_DATE",
          "INTERVAL_OF",
          "INSTANT_TO_LOCAL",
          "LOCAL_TO_INSTANT",
          "INSTANT_TRUNC",
          "INSTANT_ADD_INTERVAL",
          "INSTANT_SUBTRACT_INTERVAL",
          "TIME_BUCKET",
          "IS_NOT_FINITE",
          "FROM_EPOCH_SECONDS",
          "DAY_NAME",
          "MONTH_NAME" ->
          true;
      default -> false;
    };
  }

  /** The value over non-null {@code arguments}, for a result of logical type {@code result}. */
  static Object evaluate(
      ScalarImplementation implementation, List<Object> arguments, LogicalTypeId result) {
    return switch (implementation.name()) {
      case "TEMPORAL_PART" -> int32(part(unit(arguments), arguments.get(1)));
      case "TEMPORAL_SECOND_PART" -> {
        BigInteger inDay = big(micros(arguments.get(0))).mod(DAY);
        yield BigDecimal.valueOf(inDay.mod(BigInteger.valueOf(60_000_000L)).longValue(), 6);
      }
      case "INTERVAL_PART" -> intervalPart(unit(arguments), (Interval) arguments.get(1));
      case "INTERVAL_SECOND_PART" ->
          BigDecimal.valueOf(((Interval) arguments.get(0)).micros() % 60_000_000L, 6);
      case "TEMPORAL_TRUNC" -> truncate(unit(arguments), arguments.get(1), result);
      case "LAST_DAY" -> lastDay(arguments.get(0));
      case "MAKE_DATE" ->
          makeDate(number(arguments.get(0)), number(arguments.get(1)), number(arguments.get(2)));
      case "FROM_EPOCH" -> fromEpoch(unit(arguments), number(arguments.get(1)), result);
      case "TO_EPOCH" ->
          big(micros(arguments.get(1)))
              .subtract(floorRemainder(micros(arguments.get(1)), epochFactor(unit(arguments))))
              .divide(BigInteger.valueOf(epochFactor(unit(arguments))))
              .longValueExact();
      case "UNIX_DATE" -> (long) ((Date) arguments.get(0)).days();
      case "DATE_FROM_UNIX_DATE" -> dateFromDays(number(arguments.get(0)));
      case "INTERVAL_OF" -> intervalOf(unit(arguments), number(arguments.get(1)));
      case "INSTANT_TO_LOCAL" -> shift(arguments, true, result);
      case "LOCAL_TO_INSTANT" -> shift(arguments, false, result);
      case "INSTANT_TRUNC" -> truncateInstant(arguments);
      case "INSTANT_ADD_INTERVAL" -> instantStep(arguments, true);
      case "INSTANT_SUBTRACT_INTERVAL" -> instantStep(arguments, false);
      case "TIME_BUCKET" -> timeBucket((Interval) arguments.get(0), arguments.get(1), result);
      case "IS_NOT_FINITE" -> !Double.isFinite((Double) arguments.get(0));
      case "FROM_EPOCH_SECONDS" -> fromSeconds((Double) arguments.get(0));
      case "DAY_NAME" -> text(dayName(dateOf(arguments.get(0))));
      case "MONTH_NAME" -> text(monthName(dateOf(arguments.get(0))));
      default -> throw new IllegalArgumentException(implementation + " has no temporal oracle");
    };
  }

  private static RowReferenceEvaluator.Str text(String value) {
    return new RowReferenceEvaluator.Str(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
  }

  private static String dayName(LocalDate date) {
    String name = date.getDayOfWeek().name();
    return name.charAt(0) + name.substring(1, 3).toLowerCase(java.util.Locale.ROOT);
  }

  private static String monthName(LocalDate date) {
    String name = date.getMonth().name();
    return name.charAt(0) + name.substring(1, 3).toLowerCase(java.util.Locale.ROOT);
  }

  private static int part(int unit, Object value) {
    LocalDate date = dateOf(value);
    long inDay = value instanceof Date ? 0 : big(micros(value)).mod(DAY).longValue();
    int year = date.getYear();
    return switch (unit) {
      case TemporalMath.YEAR -> year;
      case TemporalMath.YEAR_OF_WEEK -> date.get(IsoFields.WEEK_BASED_YEAR);
      case TemporalMath.QUARTER -> date.get(IsoFields.QUARTER_OF_YEAR);
      case TemporalMath.MONTH -> date.getMonthValue();
      case TemporalMath.WEEK -> date.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR);
      case TemporalMath.DAY -> date.getDayOfMonth();
      case TemporalMath.DAY_OF_WEEK -> date.getDayOfWeek().getValue() % 7 + 1;
      case TemporalMath.DAY_OF_WEEK_ISO -> date.getDayOfWeek().getValue();
      case TemporalMath.WEEKDAY -> date.getDayOfWeek().getValue() - 1;
      case TemporalMath.DAY_OF_YEAR -> date.getDayOfYear();
      case TemporalMath.DECADE -> Math.floorDiv(year, 10);
      case TemporalMath.CENTURY -> period(year, 100);
      case TemporalMath.MILLENNIUM -> period(year, 1000);
      case TemporalMath.HOUR -> (int) (inDay / 3_600_000_000L);
      case TemporalMath.MINUTE -> (int) (inDay / 60_000_000L % 60);
      case TemporalMath.SECOND -> (int) (inDay / 1_000_000L % 60);
      default -> throw new IllegalArgumentException("unit " + unit);
    };
  }

  private static int period(int year, int size) {
    return year >= 1 ? (year + size - 1) / size : -((-year + size) / size);
  }

  private static Object intervalPart(int unit, Interval value) {
    long days = value.days() + value.micros() / 86_400_000_000L;
    if (unit == TemporalMath.DAY && days != (int) days) {
      throw TemporalDefinitions.intervalPartFailure(unit, 0, value.micros());
    }
    return int32(
        switch (unit) {
          case TemporalMath.YEAR -> value.months() / 12;
          case TemporalMath.MONTH -> value.months() % 12;
          case TemporalMath.DAY -> (int) days;
          case TemporalMath.HOUR -> (int) (value.micros() % 86_400_000_000L / 3_600_000_000L);
          default -> (int) (value.micros() % 3_600_000_000L / 60_000_000L);
        });
  }

  private static Object truncate(int unit, Object value, LogicalTypeId result) {
    if (value instanceof Date date) {
      long days = truncatedDay(unit, LocalDate.ofEpochDay(date.days()));
      if (days != (int) days) {
        throw TemporalDefinitions.truncateDateFailure(unit, date.days());
      }
      return new Date((int) days);
    }
    long micros = micros(value);
    BigInteger exact;
    if (TemporalMath.isTimeUnit(unit)) {
      BigInteger size = BigInteger.valueOf(timeUnitMicros(unit));
      exact = big(micros).subtract(big(micros).mod(size));
    } else {
      exact = BigInteger.valueOf(truncatedDay(unit, dateOf(value))).multiply(DAY);
    }
    if (exact.compareTo(LONG_MIN) < 0 || exact.compareTo(LONG_MAX) > 0) {
      throw TemporalDefinitions.truncateTimestampFailure(unit, micros);
    }
    return new Timestamp(result, exact.longValue());
  }

  private static long timeUnitMicros(int unit) {
    return switch (unit) {
      case TemporalMath.HOUR -> 3_600_000_000L;
      case TemporalMath.MINUTE -> 60_000_000L;
      case TemporalMath.SECOND -> 1_000_000L;
      case TemporalMath.MILLISECOND -> 1_000L;
      default -> 1L;
    };
  }

  private static long truncatedDay(int unit, LocalDate date) {
    int year = date.getYear();
    return switch (unit) {
      case TemporalMath.YEAR -> date.withDayOfYear(1).toEpochDay();
      case TemporalMath.QUARTER ->
          LocalDate.of(year, (date.get(IsoFields.QUARTER_OF_YEAR) - 1) * 3 + 1, 1).toEpochDay();
      case TemporalMath.MONTH -> date.withDayOfMonth(1).toEpochDay();
      case TemporalMath.WEEK ->
          date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).toEpochDay();
      case TemporalMath.DECADE -> LocalDate.of(Math.floorDiv(year, 10) * 10, 1, 1).toEpochDay();
      case TemporalMath.CENTURY -> LocalDate.of(periodStart(year, 100), 1, 1).toEpochDay();
      case TemporalMath.MILLENNIUM -> LocalDate.of(periodStart(year, 1000), 1, 1).toEpochDay();
      default -> date.toEpochDay();
    };
  }

  private static int periodStart(int year, int size) {
    int period = period(year, size);
    return period > 0 ? (period - 1) * size + 1 : period * size + 1;
  }

  private static Date lastDay(Object value) {
    LocalDate last = dateOf(value).with(TemporalAdjusters.lastDayOfMonth());
    long days = last.toEpochDay();
    if (days != (int) days) {
      throw value instanceof Date date
          ? TemporalDefinitions.lastDayOfDateFailure(date.days())
          : TemporalDefinitions.lastDayOfTimestampFailure(micros(value));
    }
    return new Date((int) days);
  }

  private static Date makeDate(long year, long month, long day) {
    boolean valid = year >= 1 && year <= 294247 && month >= 1 && month <= 12 && day >= 1;
    if (valid) {
      valid = day <= java.time.YearMonth.of((int) year, (int) month).lengthOfMonth();
    }
    if (!valid) {
      throw TemporalDefinitions.makeDateFailure(year, month, day);
    }
    return new Date((int) LocalDate.of((int) year, (int) month, (int) day).toEpochDay());
  }

  private static Object fromEpoch(int unit, long value, LogicalTypeId result) {
    BigInteger micros = big(value).multiply(BigInteger.valueOf(epochFactor(unit)));
    if (micros.compareTo(LONG_MIN) < 0 || micros.compareTo(LONG_MAX) > 0) {
      throw TemporalDefinitions.fromEpochFailure(unit, value);
    }
    return new Timestamp(result, micros.longValue());
  }

  private static long epochFactor(int unit) {
    return switch (unit) {
      case TemporalMath.EPOCH_SECONDS -> 1_000_000L;
      case TemporalMath.EPOCH_MILLIS -> 1_000L;
      default -> 1L;
    };
  }

  private static BigInteger floorRemainder(long value, long divisor) {
    return big(value).mod(BigInteger.valueOf(divisor));
  }

  private static Date dateFromDays(long days) {
    if (days != (int) days) {
      throw TemporalDefinitions.dateFromEpochDayFailure(days);
    }
    return new Date((int) days);
  }

  private static Interval intervalOf(int unit, long value) {
    BigInteger exact = big(value);
    return switch (unit) {
      case TemporalMath.YEAR ->
          new Interval(int32Field(exact.multiply(BigInteger.valueOf(12)), unit, value), 0, 0);
      case TemporalMath.MONTH -> new Interval(int32Field(exact, unit, value), 0, 0);
      case TemporalMath.DAY -> new Interval(0, int32Field(exact, unit, value), 0);
      default -> {
        BigInteger micros = exact.multiply(BigInteger.valueOf(constructorMicros(unit)));
        if (micros.compareTo(LONG_MIN) < 0 || micros.compareTo(LONG_MAX) > 0) {
          throw TemporalDefinitions.intervalOfHighFailure(unit, value);
        }
        yield new Interval(0, 0, micros.longValue());
      }
    };
  }

  private static int int32Field(BigInteger exact, int unit, long value) {
    if (exact.bitLength() >= Integer.SIZE) {
      throw TemporalDefinitions.intervalOfHighFailure(unit, value);
    }
    return exact.intValue();
  }

  private static long constructorMicros(int unit) {
    return switch (unit) {
      case TemporalMath.HOUR -> 3_600_000_000L;
      case TemporalMath.MINUTE -> 60_000_000L;
      case TemporalMath.SECOND -> 1_000_000L;
      case TemporalMath.MILLISECOND -> 1_000L;
      default -> 1L;
    };
  }

  private static Object shift(List<Object> arguments, boolean toLocal, LogicalTypeId result) {
    long handle = number(arguments.get(0));
    long value = micros(arguments.get(1));
    ZoneId zone = ZoneId.of(TimeZones.idOf(handle));
    long second = Math.floorDiv(value, 1_000_000L);
    int offset =
        toLocal
            ? zone.getRules().getOffset(Instant.ofEpochSecond(second)).getTotalSeconds()
            : zone.getRules()
                .getOffset(LocalDateTime.ofEpochSecond(second, 0, ZoneOffset.UTC))
                .getTotalSeconds();
    BigInteger exact =
        big(value).add(BigInteger.valueOf(toLocal ? offset : -offset).multiply(SECOND));
    if (exact.compareTo(LONG_MIN) < 0 || exact.compareTo(LONG_MAX) > 0) {
      throw toLocal
          ? TemporalDefinitions.instantToLocalFailure(handle, value)
          : TemporalDefinitions.localToInstantFailure(handle, value);
    }
    return new Timestamp(result, exact.longValue());
  }

  private static Object truncateInstant(List<Object> arguments) {
    int unit = unit(arguments);
    long handle = number(arguments.get(1));
    long value = micros(arguments.get(2));
    ZoneId zone = ZoneId.of(TimeZones.idOf(handle));
    int offset =
        zone.getRules()
            .getOffset(Instant.ofEpochSecond(Math.floorDiv(value, 1_000_000L)))
            .getTotalSeconds();
    BigInteger local = big(value).add(BigInteger.valueOf(offset).multiply(SECOND));
    FunctionValueException failure =
        TemporalDefinitions.truncateInstantFailure(unit, handle, value);
    if (local.compareTo(LONG_MIN) < 0 || local.compareTo(LONG_MAX) > 0) {
      throw failure;
    }
    BigInteger exact;
    if (TemporalMath.isTimeUnit(unit)) {
      BigInteger size = BigInteger.valueOf(timeUnitMicros(unit));
      exact = big(value).subtract(local.mod(size));
    } else {
      LocalDate date =
          LocalDate.ofEpochDay(
              local.divide(DAY).longValue()
                  - (local.signum() < 0 && local.mod(DAY).signum() != 0 ? 1 : 0));
      BigInteger start = BigInteger.valueOf(truncatedDay(unit, date)).multiply(DAY);
      if (start.compareTo(LONG_MIN) < 0 || start.compareTo(LONG_MAX) > 0) {
        throw failure;
      }
      long startSecond = Math.floorDiv(start.longValue(), 1_000_000L);
      int startOffset =
          zone.getRules()
              .getOffset(LocalDateTime.ofEpochSecond(startSecond, 0, ZoneOffset.UTC))
              .getTotalSeconds();
      exact = start.subtract(BigInteger.valueOf(startOffset).multiply(SECOND));
    }
    if (exact.compareTo(LONG_MIN) < 0 || exact.compareTo(LONG_MAX) > 0) {
      throw failure;
    }
    return new Timestamp(LogicalTypeId.TIMESTAMP_TZ, exact.longValue());
  }

  /** Months and days keep the wall clock in the zone; the time then moves the instant. */
  private static Timestamp instantStep(List<Object> arguments, boolean add) {
    long handle = number(arguments.get(0));
    long value = micros(arguments.get(1));
    Interval step = (Interval) arguments.get(2);
    long word0 = IntervalMath.word0(step.months(), step.days());
    FunctionValueException failure =
        add
            ? TemporalDefinitions.instantAddIntervalFailure(handle, value, word0, step.micros())
            : TemporalDefinitions.instantSubtractIntervalFailure(
                handle, value, word0, step.micros());
    BigInteger base = big(value);
    if (step.months() != 0 || step.days() != 0) {
      ZoneId zone = ZoneId.of(TimeZones.idOf(handle));
      int offset =
          zone.getRules()
              .getOffset(Instant.ofEpochSecond(Math.floorDiv(value, 1_000_000L)))
              .getTotalSeconds();
      BigInteger local = base.add(BigInteger.valueOf(offset).multiply(SECOND));
      if (local.compareTo(LONG_MIN) < 0 || local.compareTo(LONG_MAX) > 0) {
        throw failure;
      }
      long stepped;
      try {
        stepped =
            ((Timestamp)
                    IntervalReference.evaluate(
                        add ? ScalarImplementation.ADD : ScalarImplementation.SUBTRACT,
                        new Timestamp(LogicalTypeId.TIMESTAMP, local.longValue()),
                        new Interval(step.months(), step.days(), 0)))
                .value();
      } catch (FunctionValueException outOfRange) {
        throw failure;
      }
      int steppedOffset =
          zone.getRules()
              .getOffset(
                  LocalDateTime.ofEpochSecond(
                      Math.floorDiv(stepped, 1_000_000L), 0, ZoneOffset.UTC))
              .getTotalSeconds();
      base = big(stepped).subtract(BigInteger.valueOf(steppedOffset).multiply(SECOND));
      if (base.compareTo(LONG_MIN) < 0 || base.compareTo(LONG_MAX) > 0) {
        throw failure;
      }
    }
    BigInteger exact = add ? base.add(big(step.micros())) : base.subtract(big(step.micros()));
    if (exact.compareTo(LONG_MIN) < 0 || exact.compareTo(LONG_MAX) > 0) {
      throw failure;
    }
    return new Timestamp(LogicalTypeId.TIMESTAMP_TZ, exact.longValue());
  }

  private static Object timeBucket(Interval width, Object value, LogicalTypeId result) {
    long word0 = IntervalMath.word0(width.months(), width.days());
    if (value instanceof Date date) {
      BigInteger micros = big(date.days()).multiply(DAY);
      BigInteger bucket = micros.bitLength() < Long.SIZE ? bucketOf(width, micros) : null;
      if (bucket == null
          || bucket.compareTo(LONG_MIN) < 0
          || bucket.compareTo(LONG_MAX) > 0
          || floorDay(bucket).bitLength() >= Integer.SIZE) {
        throw TemporalDefinitions.timeBucketDateFailure(word0, width.micros(), date.days());
      }
      return new Date(floorDay(bucket).intValue());
    }
    long micros = micros(value);
    BigInteger bucket = bucketOf(width, big(micros));
    if (bucket.compareTo(LONG_MIN) < 0 || bucket.compareTo(LONG_MAX) > 0) {
      throw TemporalDefinitions.timeBucketFailure(word0, width.micros(), micros);
    }
    return new Timestamp(result, bucket.longValue());
  }

  private static BigInteger floorDay(BigInteger micros) {
    return micros.subtract(micros.mod(DAY)).divide(DAY);
  }

  private static BigInteger bucketOf(Interval width, BigInteger value) {
    if (width.months() == 0) {
      BigInteger size = big(width.days()).multiply(DAY).add(big(width.micros()));
      return value.subtract(value.mod(size));
    }
    long low = -(1L << 32);
    long high = 1L << 32;
    while (high - low > 1) {
      long middle = low + (high - low) / 2;
      if (bucketStart(width, middle).compareTo(value) <= 0) {
        low = middle;
      } else {
        high = middle;
      }
    }
    return bucketStart(width, low);
  }

  private static BigInteger bucketStart(Interval width, long index) {
    LocalDate month = LocalDate.of(1970, 1, 1).plusMonths(width.months() * index);
    return big(month.toEpochDay())
        .add(big(width.days()).multiply(big(index)))
        .multiply(DAY)
        .add(big(width.micros()).multiply(big(index)));
  }

  private static Timestamp fromSeconds(double seconds) {
    double micros = seconds * 1_000_000.0;
    if (Double.isNaN(micros) || micros <= -0x1p63 || micros >= 0x1p63) {
      throw TemporalDefinitions.fromEpochSecondsFailure(seconds);
    }
    return new Timestamp(LogicalTypeId.TIMESTAMP_TZ, (long) micros);
  }

  private static LocalDate dateOf(Object value) {
    if (value instanceof Date date) {
      return LocalDate.ofEpochDay(date.days());
    }
    return LocalDate.ofEpochDay(Math.floorDiv(micros(value), 86_400_000_000L));
  }

  private static int unit(List<Object> arguments) {
    return (int) number(arguments.get(0));
  }

  private static long number(Object value) {
    return value instanceof Int integer ? integer.value().longValueExact() : (Long) value;
  }

  private static long micros(Object value) {
    return ((Timestamp) value).value();
  }

  private static BigInteger big(long value) {
    return BigInteger.valueOf(value);
  }

  private static Object int32(int value) {
    return Int.of(LogicalTypeId.INT32, value);
  }
}
