package io.github.semyonsinchenko.ladybug4j.common.types;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.types.internal.TemporalMath;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.IsoFields;
import java.time.temporal.TemporalAdjusters;
import java.util.Random;
import org.junit.jupiter.api.Test;

class TemporalMathTest {

  @Test
  void calendarMatchesJavaTime() {
    Random random = new Random(145);
    for (int i = 0; i < 300_000; i++) {
      int days = i < 150_000 ? i - 75_000 : random.nextInt();
      LocalDate date = LocalDate.ofEpochDay(days);
      assertEquals(date.getYear(), TemporalMath.year(days), date.toString());
      assertEquals(date.getMonthValue(), TemporalMath.month(days), date.toString());
      assertEquals(date.getDayOfMonth(), TemporalMath.dayOfMonth(days), date.toString());
      assertEquals(date.getDayOfYear(), TemporalMath.dayOfYear(days), date.toString());
      assertEquals(date.getDayOfWeek().getValue(), TemporalMath.dayOfWeekIso(days));
      assertEquals(date.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR), TemporalMath.isoWeek(days));
      assertEquals(date.get(IsoFields.WEEK_BASED_YEAR), TemporalMath.isoYear(days));
      assertEquals(
          date.with(TemporalAdjusters.lastDayOfMonth()).toEpochDay(),
          TemporalMath.lastDayOfMonth(days));
      assertEquals(
          date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).toEpochDay(),
          TemporalMath.truncDate(TemporalMath.WEEK, days));
      assertEquals(
          date.withDayOfYear(1).toEpochDay(), TemporalMath.truncDate(TemporalMath.YEAR, days));
      assertEquals(
          date.withDayOfMonth(1).toEpochDay(), TemporalMath.truncDate(TemporalMath.MONTH, days));
      assertEquals(
          date.getYear(),
          TemporalMath.year((int) TemporalMath.daysFromCivil(date.getYear(), 1, 1)));
    }
  }

  @Test
  void theEndsOfTheDateRangeDoNotWrap() {
    for (int days : new int[] {Integer.MAX_VALUE, Integer.MIN_VALUE}) {
      LocalDate date = LocalDate.ofEpochDay(days);
      assertEquals(date.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR), TemporalMath.isoWeek(days));
      assertEquals(date.get(IsoFields.WEEK_BASED_YEAR), TemporalMath.isoYear(days));
    }
    assertEquals(true, TemporalMath.lastDayOverflows(Integer.MAX_VALUE));
    assertEquals(false, TemporalMath.lastDayOverflows(Integer.MIN_VALUE));
    assertEquals(
        true, TemporalMath.dateBucketFails(0L, TemporalMath.MICROS_PER_DAY, Integer.MAX_VALUE));
  }

  @Test
  void sparkValues() {
    int day = (int) LocalDate.of(2024, 3, 17).toEpochDay();
    assertEquals(2024, TemporalMath.part(TemporalMath.YEAR, day));
    assertEquals(1, TemporalMath.part(TemporalMath.QUARTER, day));
    assertEquals(11, TemporalMath.part(TemporalMath.WEEK, day));
    assertEquals(1, TemporalMath.part(TemporalMath.DAY_OF_WEEK, day));
    assertEquals(7, TemporalMath.part(TemporalMath.DAY_OF_WEEK_ISO, day));
    assertEquals(77, TemporalMath.part(TemporalMath.DAY_OF_YEAR, day));
    int week = (int) LocalDate.of(2021, 1, 3).toEpochDay();
    assertEquals(53, TemporalMath.part(TemporalMath.WEEK, week));
    assertEquals(2020, TemporalMath.part(TemporalMath.YEAR_OF_WEEK, week));
    long micros = day * TemporalMath.MICROS_PER_DAY + 40_953_456_789L;
    assertEquals(11, TemporalMath.partOfTimestamp(TemporalMath.HOUR, micros));
    assertEquals(22, TemporalMath.partOfTimestamp(TemporalMath.MINUTE, micros));
    assertEquals(33, TemporalMath.partOfTimestamp(TemporalMath.SECOND, micros));
    assertEquals(33_456_789, TemporalMath.secondMicros(micros));
    long before = -500L;
    assertEquals(23, TemporalMath.partOfTimestamp(TemporalMath.HOUR, before));
    assertEquals(59_999_500, TemporalMath.secondMicros(before));
    assertEquals(-1_000L, TemporalMath.truncTime(TemporalMath.MILLISECOND, before));
  }

  @Test
  void periodsAgreeWithTheirTruncation() {
    int day = (int) LocalDate.of(2024, 3, 15).toEpochDay();
    assertEquals(202, TemporalMath.part(TemporalMath.DECADE, day));
    assertEquals(21, TemporalMath.part(TemporalMath.CENTURY, day));
    assertEquals(3, TemporalMath.part(TemporalMath.MILLENNIUM, day));
    assertEquals(
        LocalDate.of(2020, 1, 1).toEpochDay(), TemporalMath.truncDate(TemporalMath.DECADE, day));
    assertEquals(
        LocalDate.of(2001, 1, 1).toEpochDay(), TemporalMath.truncDate(TemporalMath.CENTURY, day));
    assertEquals(
        LocalDate.of(2001, 1, 1).toEpochDay(),
        TemporalMath.truncDate(TemporalMath.MILLENNIUM, day));
    Random random = new Random(7);
    for (int i = 0; i < 100_000; i++) {
      int days = random.nextInt();
      for (int unit : new int[] {TemporalMath.CENTURY, TemporalMath.MILLENNIUM}) {
        long start = TemporalMath.truncDate(unit, days);
        if (start >= Integer.MIN_VALUE) {
          assertEquals(TemporalMath.part(unit, days), TemporalMath.part(unit, (int) start));
          assertEquals(1, TemporalMath.dayOfYear((int) start));
        }
      }
    }
  }

  @Test
  void unitsFollowSpark() {
    assertEquals(TemporalMath.YEAR, TemporalMath.partUnit("yrs"));
    assertEquals(TemporalMath.SECOND, TemporalMath.partUnit("SECS"));
    assertEquals(TemporalMath.UNKNOWN_UNIT, TemporalMath.partUnit("MILLISECOND"));
    assertEquals(TemporalMath.UNKNOWN_UNIT, TemporalMath.partUnit("EPOCH"));
    assertEquals(TemporalMath.UNKNOWN_UNIT, TemporalMath.partUnit("DAYOFMONTH"));
    assertEquals(TemporalMath.UNKNOWN_UNIT, TemporalMath.intervalPartUnit("QUARTER"));
    assertEquals(TemporalMath.UNKNOWN_UNIT, TemporalMath.intervalPartUnit("DOW"));
    assertEquals(TemporalMath.MILLISECOND, TemporalMath.truncUnit("millisecond"));
    assertEquals(TemporalMath.UNKNOWN_UNIT, TemporalMath.truncUnit("Y"));
    assertEquals(TemporalMath.UNKNOWN_UNIT, TemporalMath.truncUnit("D"));
    assertEquals(TemporalMath.DECADE, TemporalMath.partUnit("decs"));
    assertEquals(TemporalMath.CENTURY, TemporalMath.truncUnit("cent"));
    assertEquals(TemporalMath.MILLENNIUM, TemporalMath.partUnit("milleniums"));
  }
}
