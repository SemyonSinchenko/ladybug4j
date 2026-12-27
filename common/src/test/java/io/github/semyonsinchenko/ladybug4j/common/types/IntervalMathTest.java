package io.github.semyonsinchenko.ladybug4j.common.types;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.IntervalMath;
import java.math.BigInteger;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** {@link IntervalMath} against exact {@link BigInteger} and {@link LocalDate} references. */
class IntervalMathTest {

  private static final long DAY = IntervalMath.MICROS_PER_DAY;
  private static final BigInteger BIG_DAY = BigInteger.valueOf(DAY);
  private static final BigInteger THIRTY = BigInteger.valueOf(30);
  private static final BigInteger INT_MIN = BigInteger.valueOf(Integer.MIN_VALUE);
  private static final BigInteger INT_MAX = BigInteger.valueOf(Integer.MAX_VALUE);
  private static final BigInteger LONG_MIN = BigInteger.valueOf(Long.MIN_VALUE);
  private static final BigInteger LONG_MAX = BigInteger.valueOf(Long.MAX_VALUE);
  private static final int[] INT_EDGES = {
    Integer.MIN_VALUE, -31, -30, -1, 0, 1, 29, 30, Integer.MAX_VALUE
  };
  private static final long[] MICRO_EDGES = {
    Long.MIN_VALUE, -DAY - 1, -DAY, -1, 0, 1, DAY - 1, DAY, DAY + 1, Long.MAX_VALUE
  };
  private static final long[] FACTORS = {
    Long.MIN_VALUE, -300_000_000, -3, -2, -1, 0, 1, 2, 3, 300_000_000, Long.MAX_VALUE
  };

  // Escaping sink so the JIT cannot drop the measured calls.
  static volatile long sink;

  private record Value(int months, int days, long micros) {
    long word0() {
      return IntervalMath.word0(months, days);
    }

    BigInteger keyDays() {
      return BigInteger.valueOf(months)
          .multiply(THIRTY)
          .add(BigInteger.valueOf(days))
          .add(floorDiv(BigInteger.valueOf(micros), BIG_DAY));
    }

    BigInteger keyMicro() {
      return BigInteger.valueOf(micros).mod(BIG_DAY);
    }

    BigInteger totalMicros() {
      return keyDays().multiply(BIG_DAY).add(keyMicro());
    }
  }

  private static BigInteger floorDiv(BigInteger left, BigInteger right) {
    BigInteger[] parts = left.divideAndRemainder(right);
    return parts[1].signum() != 0 && parts[1].signum() != right.signum()
        ? parts[0].subtract(BigInteger.ONE)
        : parts[0];
  }

  private static boolean fitsInt(BigInteger value) {
    return value.compareTo(INT_MIN) >= 0 && value.compareTo(INT_MAX) <= 0;
  }

  private static boolean fitsLong(BigInteger value) {
    return value.compareTo(LONG_MIN) >= 0 && value.compareTo(LONG_MAX) <= 0;
  }

  /** Every combination of the field edges, then seeded values. */
  private static List<Value> samples(int seeded) {
    List<Value> values = new ArrayList<>();
    for (int months : INT_EDGES) {
      for (int days : INT_EDGES) {
        for (long micros : MICRO_EDGES) {
          values.add(new Value(months, days, micros));
        }
      }
    }
    SplittableRandom random = new SplittableRandom(144);
    for (int i = 0; i < seeded; i++) {
      values.add(seededValue(random));
    }
    return values;
  }

  private static Value seededValue(SplittableRandom random) {
    return switch (random.nextInt(3)) {
      case 0 -> new Value(random.nextInt(), random.nextInt(), random.nextLong());
      case 1 ->
          new Value(
              random.nextInt(-400, 400),
              random.nextInt(-400, 400),
              random.nextLong(-40 * DAY, 40 * DAY));
      default ->
          new Value(random.nextInt(-3, 4), random.nextInt(-90, 91), random.nextInt(-3, 4) * DAY);
    };
  }

  @Test
  void wordLayoutHoldsNegativeFields() {
    long word0 = IntervalMath.word0(1, -2);
    assertEquals(0xFFFFFFFE00000001L, word0);
    assertEquals(1, IntervalMath.months(word0));
    assertEquals(-2, IntervalMath.days(word0));
    for (Value value : samples(2_000)) {
      assertEquals(value.months(), IntervalMath.months(value.word0()));
      assertEquals(value.days(), IntervalMath.days(value.word0()));
    }
  }

  @Test
  void keyEqualsTheExactReference() {
    BigInteger largest = BigInteger.ZERO;
    for (Value value : samples(20_000)) {
      long keyDays = IntervalMath.keyDays(value.word0(), value.micros());
      assertEquals(value.keyDays(), BigInteger.valueOf(keyDays), value::toString);
      assertEquals(value.keyMicro().longValueExact(), IntervalMath.keyMicro(value.micros()));
      largest = largest.max(value.keyDays().abs());
    }
    assertEquals(BigInteger.valueOf(66_678_745_080L), largest);
  }

  @Test
  void orderIsTotalAndAgreesWithExactMicros() {
    List<Value> values = samples(600);
    SplittableRandom random = new SplittableRandom(145);
    for (int i = 0; i < 200_000; i++) {
      Value left = values.get(random.nextInt(values.size()));
      Value right = values.get(random.nextInt(values.size()));
      int expected = left.totalMicros().compareTo(right.totalMicros());
      int actual = IntervalMath.compare(left.word0(), left.micros(), right.word0(), right.micros());
      assertEquals(expected, Integer.signum(actual), () -> left + " " + right);
      assertEquals(
          expected == 0,
          IntervalMath.equal(left.word0(), left.micros(), right.word0(), right.micros()));
      assertEquals(
          -Integer.signum(actual),
          Integer.signum(
              IntervalMath.compare(right.word0(), right.micros(), left.word0(), left.micros())));
    }
  }

  @Test
  void specifiedEqualities() {
    Value month = new Value(1, 0, 0);
    for (Value same :
        List.of(
            new Value(0, 30, 0), new Value(0, 0, 720 * 3_600_000_000L), new Value(0, 29, DAY))) {
      assertTrue(IntervalMath.equal(month.word0(), 0, same.word0(), same.micros()));
    }
    assertFalse(IntervalMath.equal(month.word0(), 0, IntervalMath.word0(0, 31), 0));
    assertTrue(
        IntervalMath.equal(IntervalMath.word0(0, 30), -1, IntervalMath.word0(0, 29), DAY - 1));
  }

  @Test
  void canonicalSpellingKeepsTheKeyOneSignAndIsIdempotent() {
    for (Value value : samples(40_000)) {
      long word0 = IntervalMath.canonicalWord0(value.word0(), value.micros());
      long micros = IntervalMath.canonicalMicros(value.word0(), value.micros());
      Value canonical = new Value(IntervalMath.months(word0), IntervalMath.days(word0), micros);
      assertEquals(value.keyDays(), canonical.keyDays(), value::toString);
      assertEquals(value.keyMicro(), canonical.keyMicro(), value::toString);
      assertEquals(word0, IntervalMath.canonicalWord0(word0, micros), value::toString);
      assertEquals(micros, IntervalMath.canonicalMicros(word0, micros), value::toString);
      assertTrue(
          (canonical.months() >= 0 && canonical.days() >= 0 && micros >= 0)
              || (canonical.months() <= 0 && canonical.days() <= 0 && micros <= 0),
          () -> value + " -> " + canonical);
    }
    long month = IntervalMath.word0(1, 0);
    assertEquals(month, IntervalMath.canonicalWord0(IntervalMath.word0(0, 30), 0));
    assertEquals(month, IntervalMath.canonicalWord0(0, 720 * 3_600_000_000L));
    assertEquals(0, IntervalMath.canonicalMicros(0, 720 * 3_600_000_000L));
    assertEquals(0, IntervalMath.canonicalWord0(0, -1));
    assertEquals(-1, IntervalMath.canonicalMicros(0, -1));
  }

  @Test
  void addAndSubtractAreCheckedFieldByField() {
    List<Value> values = samples(300);
    SplittableRandom random = new SplittableRandom(146);
    for (int i = 0; i < 120_000; i++) {
      Value l = values.get(random.nextInt(values.size()));
      Value r = values.get(random.nextInt(values.size()));
      long lw = l.word0();
      long rw = r.word0();
      checkField(
          BigInteger.valueOf((long) l.months() + r.months()),
          BigInteger.valueOf((long) l.days() + r.days()),
          BigInteger.valueOf(l.micros()).add(BigInteger.valueOf(r.micros())),
          IntervalMath.addOverflows(lw, l.micros(), rw, r.micros()),
          IntervalMath.addWord0(lw, rw),
          IntervalMath.addMicros(l.micros(), r.micros()));
      checkField(
          BigInteger.valueOf((long) l.months() - r.months()),
          BigInteger.valueOf((long) l.days() - r.days()),
          BigInteger.valueOf(l.micros()).subtract(BigInteger.valueOf(r.micros())),
          IntervalMath.subtractOverflows(lw, l.micros(), rw, r.micros()),
          IntervalMath.subtractWord0(lw, rw),
          IntervalMath.subtractMicros(l.micros(), r.micros()));
    }
  }

  @Test
  void multiplyIsCheckedFieldByField() {
    for (Value value : samples(10_000)) {
      for (long factor : FACTORS) {
        BigInteger big = BigInteger.valueOf(factor);
        checkField(
            BigInteger.valueOf(value.months()).multiply(big),
            BigInteger.valueOf(value.days()).multiply(big),
            BigInteger.valueOf(value.micros()).multiply(big),
            IntervalMath.multiplyOverflows(value.word0(), value.micros(), factor),
            IntervalMath.multiplyWord0(value.word0(), factor),
            IntervalMath.multiplyMicros(value.micros(), factor));
      }
    }
    assertTrue(IntervalMath.multiplyOverflows(IntervalMath.word0(1, 0), 1L << 62, 2));
  }

  private static void checkField(
      BigInteger months,
      BigInteger days,
      BigInteger micros,
      boolean overflows,
      long word0,
      long resultMicros) {
    boolean fits = fitsInt(months) && fitsInt(days) && fitsLong(micros);
    assertEquals(!fits, overflows, () -> months + " " + days + " " + micros);
    if (fits) {
      assertEquals(months.intValueExact(), IntervalMath.months(word0));
      assertEquals(days.intValueExact(), IntervalMath.days(word0));
      assertEquals(micros.longValueExact(), resultMicros);
    }
  }

  @Test
  void divideUsesTheCascadeForEverySign() {
    SplittableRandom random = new SplittableRandom(147);
    List<Value> values = samples(30_000);
    for (Value value : values) {
      for (long divisor : FACTORS) {
        if (divisor != 0) {
          checkDivide(value, divisor);
        }
      }
      long seededDivisor = random.nextBoolean() ? random.nextLong() : random.nextInt(-1000, 1000);
      if (seededDivisor != 0) {
        checkDivide(value, seededDivisor);
      }
    }
  }

  private static void checkDivide(Value value, long divisor) {
    BigInteger big = BigInteger.valueOf(divisor);
    BigInteger[] months = BigInteger.valueOf(value.months()).divideAndRemainder(big);
    BigInteger[] days =
        BigInteger.valueOf(value.days()).add(months[1].multiply(THIRTY)).divideAndRemainder(big);
    BigInteger micros =
        BigInteger.valueOf(value.micros()).add(days[1].multiply(BIG_DAY)).divide(big);
    checkField(
        months[0],
        days[0],
        micros,
        IntervalMath.divideOverflows(value.word0(), value.micros(), divisor),
        IntervalMath.divideWord0(value.word0(), value.micros(), divisor),
        IntervalMath.divideMicros(value.word0(), value.micros(), divisor));
  }

  @Test
  void divisionScenarios() {
    assertDivide(new Value(1, 1, 0), 2, 0, 15, DAY / 2);
    assertDivide(new Value(5, 0, 0), 2, 2, 15, 0);
    assertDivide(new Value(-1, 0, 0), 3, 0, -10, 0);
    assertDivide(new Value(0, 0, -3_600_000_000L), 2, 0, 0, -1_800_000_000L);
    assertDivide(new Value(0, 3, 0), -1, 0, -3, 0);
    assertDivide(new Value(1, 0, 0), -2, 0, -15, 0);
    assertDivide(new Value(-1, 0, 0), -2, 0, 15, 0);
    assertDivide(new Value(1, -1, 0), 2, 0, 14, 43_200_000_000L);
    assertDivide(new Value(0, 200_000_000, 0), 300_000_000, 0, 0, 57_600_000_000L);
    for (Value minimum :
        List.of(
            new Value(Integer.MIN_VALUE, 0, 0),
            new Value(0, Integer.MIN_VALUE, 0),
            new Value(0, 0, Long.MIN_VALUE))) {
      assertTrue(IntervalMath.divideOverflows(minimum.word0(), minimum.micros(), -1));
    }
  }

  private static void assertDivide(Value value, long divisor, int months, int days, long micros) {
    assertFalse(IntervalMath.divideOverflows(value.word0(), value.micros(), divisor));
    long word0 = IntervalMath.divideWord0(value.word0(), value.micros(), divisor);
    assertEquals(months, IntervalMath.months(word0));
    assertEquals(days, IntervalMath.days(word0));
    assertEquals(micros, IntervalMath.divideMicros(value.word0(), value.micros(), divisor));
  }

  @Test
  void aZeroDivisorNeverThrows() {
    for (Value value : samples(100)) {
      IntervalMath.divideWord0(value.word0(), value.micros(), 0);
      IntervalMath.divideMicros(value.word0(), value.micros(), 0);
      IntervalMath.divideOverflows(value.word0(), value.micros(), 0);
    }
  }

  /** The exact day count of a date step, or null when the month step leaves the year range. */
  private static BigInteger referenceDate(
      int date, BigInteger months, BigInteger days, BigInteger wholeDays) {
    long start = date;
    if (months.signum() != 0) {
      LocalDate moved = LocalDate.ofEpochDay(date).plusMonths(months.longValueExact());
      if (moved.getYear() < IntervalMath.MIN_YEAR || moved.getYear() > IntervalMath.MAX_YEAR) {
        return null;
      }
      start = moved.toEpochDay();
    }
    return BigInteger.valueOf(start).add(days).add(wholeDays);
  }

  private static int[] dateSamples() {
    return new int[] {
      18292,
      18352,
      18276,
      0,
      -1,
      -3562,
      106_751_991,
      -106_751_991,
      Integer.MAX_VALUE,
      Integer.MIN_VALUE,
      18321,
      18320,
      11016,
      (int) LocalDate.of(294247, 12, 31).toEpochDay(),
      (int) LocalDate.of(-290307, 1, 1).toEpochDay()
    };
  }

  @Test
  void dateStepsEqualTheCalendarReference() {
    SplittableRandom random = new SplittableRandom(148);
    List<Value> values = samples(4_000);
    for (Value value : values) {
      for (int date : dateSamples()) {
        checkDate(date, value);
      }
      checkDate(random.nextInt(-100_000_000, 100_000_000), value);
    }
  }

  private static void checkDate(int date, Value value) {
    BigInteger wholeDays = BigInteger.valueOf(value.micros()).divide(BIG_DAY);
    BigInteger plus =
        referenceDate(
            date, BigInteger.valueOf(value.months()), BigInteger.valueOf(value.days()), wholeDays);
    BigInteger minus =
        referenceDate(
            date,
            BigInteger.valueOf(value.months()).negate(),
            BigInteger.valueOf(value.days()).negate(),
            wholeDays.negate());
    assertDateResult(plus, IntervalMath.dateAdd(date, value.word0(), value.micros()));
    assertDateResult(minus, IntervalMath.dateSubtract(date, value.word0(), value.micros()));
  }

  private static void assertDateResult(BigInteger expected, long actual) {
    if (expected == null) {
      assertEquals(IntervalMath.MONTH_STEP_FAILED, actual);
      assertTrue(IntervalMath.dateFails(actual));
      return;
    }
    assertEquals(expected.longValueExact(), actual);
    assertEquals(!fitsInt(expected), IntervalMath.dateFails(actual));
  }

  @Test
  void dateScenarios() {
    int january31 = (int) LocalDate.of(2020, 1, 31).toEpochDay();
    int march31 = (int) LocalDate.of(2020, 3, 31).toEpochDay();
    int leapEnd = (int) LocalDate.of(2020, 2, 29).toEpochDay();
    assertEquals(leapEnd, IntervalMath.dateAdd(january31, IntervalMath.word0(1, 0), 0));
    assertEquals(leapEnd, IntervalMath.dateSubtract(march31, IntervalMath.word0(1, 0), 0));
    int middle = (int) LocalDate.of(2020, 1, 15).toEpochDay();
    assertEquals(middle + 1, IntervalMath.dateAdd(middle, 0, 25 * 3_600_000_000L));
    assertEquals(middle - 1, IntervalMath.dateSubtract(middle, 0, 25 * 3_600_000_000L));
    int last = (int) LocalDate.of(294247, 12, 31).toEpochDay();
    assertTrue(IntervalMath.monthStepFails(last, 1));
    assertEquals(294248, IntervalMath.monthStepYear(last, 1));
    assertEquals(1, IntervalMath.monthStepMonth(last, 1));
    assertEquals(31, IntervalMath.monthStepDay(last, 1));
    assertEquals(last + 1L, IntervalMath.dateAdd(last, IntervalMath.word0(0, 1), 0));
    assertEquals(60, IntervalMath.dateDifference(18322, 18262));
    assertEquals(
        (long) Integer.MAX_VALUE - Integer.MIN_VALUE,
        IntervalMath.dateDifference(Integer.MAX_VALUE, Integer.MIN_VALUE));
    long minimumDays = IntervalMath.word0(0, Integer.MIN_VALUE);
    long reached = IntervalMath.dateSubtract(-2_000_000_000, minimumDays, 0);
    assertEquals(147_483_648L, reached);
    assertFalse(IntervalMath.dateFails(reached));
  }

  @Test
  void timestampStepsEqualTheExactReference() {
    SplittableRandom random = new SplittableRandom(149);
    long[] stamps = {
      0,
      1,
      -1,
      -1_000_000,
      1_580_511_600_000_000L,
      -307_886_400_000_000L,
      Long.MAX_VALUE,
      Long.MIN_VALUE,
      Long.MAX_VALUE - DAY,
      Long.MIN_VALUE + DAY
    };
    for (Value value : samples(3_000)) {
      for (long stamp : stamps) {
        checkTimestamp(stamp, value);
      }
      checkTimestamp(random.nextLong(), value);
    }
  }

  private static void checkTimestamp(long stamp, Value value) {
    BigInteger big = BigInteger.valueOf(value.micros());
    assertTimestamp(
        stamp,
        BigInteger.valueOf(value.months()),
        BigInteger.valueOf(value.days()),
        big,
        IntervalMath.timestampAddFails(stamp, value.word0(), value.micros()),
        IntervalMath.timestampAdd(stamp, value.word0(), value.micros()));
    assertTimestamp(
        stamp,
        BigInteger.valueOf(value.months()).negate(),
        BigInteger.valueOf(value.days()).negate(),
        big.negate(),
        IntervalMath.timestampSubtractFails(stamp, value.word0(), value.micros()),
        IntervalMath.timestampSubtract(stamp, value.word0(), value.micros()));
  }

  private static void assertTimestamp(
      long stamp,
      BigInteger months,
      BigInteger days,
      BigInteger micros,
      boolean fails,
      long actual) {
    int date = (int) Math.floorDiv(stamp, DAY);
    long time = Math.floorMod(stamp, DAY);
    BigInteger[] parts = micros.divideAndRemainder(BIG_DAY);
    BigInteger reached = referenceDate(date, months, days, parts[0]);
    if (reached == null) {
      assertTrue(fails);
      return;
    }
    BigInteger exact = reached.multiply(BIG_DAY).add(BigInteger.valueOf(time)).add(parts[1]);
    assertEquals(!fitsLong(exact), fails, () -> stamp + " " + months + " " + days + " " + micros);
    if (!fails) {
      assertEquals(exact.longValueExact(), actual);
    }
  }

  @Test
  void timestampDifferencesAreExactAndOneSigned() {
    assertDifference(Long.MAX_VALUE, Long.MIN_VALUE, 213_503_982, 28_909_551_615L);
    assertDifference(Long.MIN_VALUE, Long.MAX_VALUE, -213_503_982, -28_909_551_615L);
    SplittableRandom random = new SplittableRandom(150);
    for (int i = 0; i < 100_000; i++) {
      long left = random.nextLong();
      long right = random.nextBoolean() ? random.nextLong() : left + random.nextInt();
      BigInteger exact = BigInteger.valueOf(left).subtract(BigInteger.valueOf(right));
      BigInteger[] parts = exact.divideAndRemainder(BIG_DAY);
      assertDifference(left, right, parts[0].intValueExact(), parts[1].longValueExact());
    }
  }

  private static void assertDifference(long left, long right, int days, long micros) {
    long word0 = IntervalMath.timestampDifferenceWord0(left, right);
    assertEquals(0, IntervalMath.months(word0));
    assertEquals(days, IntervalMath.days(word0));
    assertEquals(micros, IntervalMath.timestampDifferenceMicros(left, right));
  }

  @Test
  @Tag("allocation")
  void stepsAllocateNothing() {
    long[] words = {-1, 5, 123_456_789_123L, 0x7fff_ffff_ffff_ffffL, 99, -42, 3, 1L << 40};
    AllocationBudget.assertAtMost(
        "IntervalMath steps",
        0,
        () -> {
          long total = 0;
          for (int i = 0; i + 1 < words.length; i++) {
            long word0 = words[i];
            long micros = words[i + 1];
            long bounded = IntervalMath.word0(i, -i);
            total += IntervalMath.compare(word0, micros, micros, word0);
            total += IntervalMath.canonicalWord0(word0, micros);
            total += IntervalMath.canonicalMicros(word0, micros);
            total += IntervalMath.addWord0(word0, micros);
            total += IntervalMath.divideMicros(word0, micros, 3 + i);
            total += IntervalMath.multiplyOverflows(word0, micros, i) ? 1 : 0;
            total += IntervalMath.dateAdd(i, bounded, micros);
            total += IntervalMath.timestampAdd(micros, bounded, micros);
            total += IntervalMath.timestampDifferenceMicros(micros, word0);
          }
          sink += total;
        });
  }
}
