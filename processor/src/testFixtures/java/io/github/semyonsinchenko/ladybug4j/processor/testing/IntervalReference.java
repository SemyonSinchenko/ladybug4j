package io.github.semyonsinchenko.ladybug4j.processor.testing;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues;
import io.github.semyonsinchenko.ladybug4j.function.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.function.scalar.DateParser;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import io.github.semyonsinchenko.ladybug4j.function.scalar.IntervalText;
import io.github.semyonsinchenko.ladybug4j.function.scalar.TimestampText;
import io.github.semyonsinchenko.ladybug4j.processor.testing.RowReferenceEvaluator.Date;
import io.github.semyonsinchenko.ladybug4j.processor.testing.RowReferenceEvaluator.Interval;
import io.github.semyonsinchenko.ladybug4j.processor.testing.RowReferenceEvaluator.Timestamp;
import java.math.BigInteger;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * The row oracle's {@code INTERVAL} comparisons and operators (change 144), computed with {@link
 * BigInteger} and {@link LocalDate}, independent of the interval kernels and their math helper.
 * Only operand text in error messages comes from the fixture-tested text formatters.
 *
 * <p>Two intervals compare by their exact total of microseconds with 30-day months. Fields add,
 * subtract and multiply one by one. Division truncates toward zero and carries the month remainder
 * into days and the day remainder into micros. A date moves by months with a month-end clamp, then
 * days, then whole days of the micros; a timestamp adds the signed sub-day rest with one carry.
 */
final class IntervalReference {

  private static final long DAY = 86_400_000_000L;
  private static final BigInteger BIG_DAY = BigInteger.valueOf(DAY);
  private static final BigInteger BIG_MONTH = BigInteger.valueOf(30L * DAY);
  private static final BigInteger LONG_MIN = BigInteger.valueOf(Long.MIN_VALUE);
  private static final BigInteger LONG_MAX = BigInteger.valueOf(Long.MAX_VALUE);
  private static final int MIN_MONTH_STEP_YEAR = -290307;
  private static final int MAX_MONTH_STEP_YEAR = 294247;

  private IntervalReference() {}

  /** The exact value both orderings of an interval reduce to. */
  private static BigInteger total(Interval value) {
    return BigInteger.valueOf(value.months())
        .multiply(BIG_MONTH)
        .add(BigInteger.valueOf(value.days()).multiply(BIG_DAY))
        .add(BigInteger.valueOf(value.micros()));
  }

  static int compare(Interval left, Interval right) {
    return total(left).compareTo(total(right));
  }

  /** The 1-based position of the first valid element equal to {@code value}; 0 when none. */
  static long position(List<?> list, Interval value) {
    for (int i = 0; i < list.size(); i++) {
      if (list.get(i) instanceof Interval element && compare(element, value) == 0) {
        return i + 1;
      }
    }
    return 0;
  }

  /** The values of the map entries whose key equals {@code key}, in entry order. */
  static List<Object> mapExtract(List<?> entries, Interval key) {
    List<Object> out = new ArrayList<>();
    for (Object entry : entries) {
      List<Object> fields = ((NestedTestValues.Struct) entry).fields();
      if (fields.get(0) instanceof Interval candidate && compare(candidate, key) == 0) {
        out.add(fields.get(1));
      }
    }
    return out;
  }

  /** The value of a comparison or operator with an interval or difference operand. */
  static Object evaluate(ScalarImplementation operator, Object left, Object right) {
    return switch (operator) {
      case EQUALS -> compare((Interval) left, (Interval) right) == 0;
      case NOT_EQUALS -> compare((Interval) left, (Interval) right) != 0;
      case LESS_THAN -> compare((Interval) left, (Interval) right) < 0;
      case LESS_THAN_EQUALS -> compare((Interval) left, (Interval) right) <= 0;
      case GREATER_THAN -> compare((Interval) left, (Interval) right) > 0;
      case GREATER_THAN_EQUALS -> compare((Interval) left, (Interval) right) >= 0;
      case ADD -> add(left, right);
      case SUBTRACT -> subtract(left, right);
      case MULTIPLY ->
          left instanceof Interval interval
              ? multiply(interval, (Long) right, left, right)
              : multiply((Interval) right, (Long) left, left, right);
      case DIVIDE -> divide((Interval) left, (Long) right);
      case DATE_DIFF -> (long) ((Date) left).days() - ((Date) right).days();
      case TIMESTAMP_DIFF -> difference(((Timestamp) left).value(), ((Timestamp) right).value());
      default -> throw new AssertionError(operator + " over an interval");
    };
  }

  private static Object add(Object left, Object right) {
    if (left instanceof Interval l && right instanceof Interval r) {
      return fields(
          (long) l.months() + r.months(),
          (long) l.days() + r.days(),
          BigInteger.valueOf(l.micros()).add(BigInteger.valueOf(r.micros())),
          left,
          "+",
          right);
    }
    Interval interval = left instanceof Interval l ? l : (Interval) right;
    Object base = left instanceof Interval ? right : left;
    return step(base, interval, false, left, "+", right);
  }

  private static Object subtract(Object left, Object right) {
    if (left instanceof Interval l && right instanceof Interval r) {
      return fields(
          (long) l.months() - r.months(),
          (long) l.days() - r.days(),
          BigInteger.valueOf(l.micros()).subtract(BigInteger.valueOf(r.micros())),
          left,
          "-",
          right);
    }
    return step(left, (Interval) right, true, left, "-", right);
  }

  private static Object multiply(Interval value, long factor, Object left, Object right) {
    BigInteger big = BigInteger.valueOf(factor);
    BigInteger months = BigInteger.valueOf(value.months()).multiply(big);
    BigInteger days = BigInteger.valueOf(value.days()).multiply(big);
    BigInteger micros = BigInteger.valueOf(value.micros()).multiply(big);
    if (months.bitLength() > 31 || days.bitLength() > 31 || micros.bitLength() > 63) {
      throw rangeFailure(left, "*", right, "INTERVAL");
    }
    return new Interval(months.intValue(), days.intValue(), micros.longValue());
  }

  private static Object divide(Interval value, long divisor) {
    if (divisor == 0) {
      throw FunctionValueException.runtime("Divide by zero.");
    }
    BigInteger big = BigInteger.valueOf(divisor);
    BigInteger[] months = BigInteger.valueOf(value.months()).divideAndRemainder(big);
    BigInteger[] days =
        BigInteger.valueOf(value.days())
            .add(months[1].multiply(BigInteger.valueOf(30)))
            .divideAndRemainder(big);
    BigInteger micros =
        BigInteger.valueOf(value.micros()).add(days[1].multiply(BIG_DAY)).divide(big);
    if (months[0].bitLength() > 31 || days[0].bitLength() > 31 || micros.bitLength() > 63) {
      throw rangeFailure(value, "/", divisor, "INTERVAL");
    }
    return new Interval(months[0].intValue(), days[0].intValue(), micros.longValue());
  }

  private static Interval fields(
      long months, long days, BigInteger micros, Object left, String symbol, Object right) {
    if (months != (int) months || days != (int) days || micros.bitLength() > 63) {
      throw rangeFailure(left, symbol, right, "INTERVAL");
    }
    return new Interval((int) months, (int) days, micros.longValue());
  }

  /** {@code base ± interval} for a {@code DATE} or {@code TIMESTAMP} base. */
  private static Object step(
      Object base, Interval interval, boolean negate, Object left, String symbol, Object right) {
    long sign = negate ? -1 : 1;
    long months = sign * interval.months();
    long days = sign * interval.days();
    // Java division truncates toward zero, as native's micros-to-days step.
    long wholeDays = sign * (interval.micros() / DAY);
    if (base instanceof Date date) {
      long result = monthStep(date.days(), months) + days + wholeDays;
      if (result != (int) result) {
        throw rangeFailure(left, symbol, right, "DATE");
      }
      return new Date((int) result);
    }
    long timestamp = ((Timestamp) base).value();
    long floorDay = Math.floorDiv(timestamp, DAY);
    long time = Math.floorMod(timestamp, DAY) + sign * (interval.micros() % DAY);
    long day = monthStep((int) floorDay, months) + days + wholeDays;
    BigInteger exact = BigInteger.valueOf(day).multiply(BIG_DAY).add(BigInteger.valueOf(time));
    if (exact.compareTo(LONG_MIN) < 0 || exact.compareTo(LONG_MAX) > 0) {
      throw rangeFailure(left, symbol, right, "TIMESTAMP");
    }
    return new Timestamp(LogicalTypeId.TIMESTAMP, exact.longValue());
  }

  /** The epoch day after a month step with the month-end clamp; no step for zero months. */
  private static long monthStep(int date, long months) {
    if (months == 0) {
      return date;
    }
    LocalDate stepped = LocalDate.ofEpochDay(date).plusMonths(months);
    if (stepped.getYear() < MIN_MONTH_STEP_YEAR || stepped.getYear() > MAX_MONTH_STEP_YEAR) {
      throw new FunctionValueException(
          "Date out of range: "
              + stepped.getYear()
              + "-"
              + stepped.getMonthValue()
              + "-"
              + stepped.getDayOfMonth()
              + ".");
    }
    return stepped.toEpochDay();
  }

  private static Interval difference(long left, long right) {
    BigInteger[] parts =
        BigInteger.valueOf(left).subtract(BigInteger.valueOf(right)).divideAndRemainder(BIG_DAY);
    return new Interval(0, parts[0].intValueExact(), parts[1].longValueExact());
  }

  private static FunctionValueException rangeFailure(
      Object left, String symbol, Object right, String target) {
    return IntervalText.rangeFailure(text(left), symbol, text(right), target);
  }

  private static String text(Object value) {
    return switch (value) {
      case Interval i -> IntervalText.format(i.months(), i.days(), i.micros());
      case Date d -> DateParser.format(d.days());
      case Timestamp t -> TimestampText.format(LogicalTypeId.TIMESTAMP, t.value());
      default -> value.toString();
    };
  }
}
