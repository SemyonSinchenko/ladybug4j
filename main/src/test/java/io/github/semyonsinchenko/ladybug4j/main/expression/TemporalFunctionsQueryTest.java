package io.github.semyonsinchenko.ladybug4j.main.expression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.BinderException;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.main.planner.CsrDeletesInMemory;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Temporal functions of change 145 over constants, through the in-memory query chain in the UTC
 * session zone; expected values were observed on Spark 4.0.1. The session zone API is in {@link
 * TemporalSessionZoneTest}.
 */
@Timeout(120)
class TemporalFunctionsQueryTest {

  /** A constant query reads no table; any in-memory catalog binds it. */
  private static final InMemoryStorage STORAGE = CsrDeletesInMemory.storage();

  private static final PlannerStatistics STATISTICS = InMemoryStatistics.of(STORAGE);

  private static String one(String expression) {
    String query = "RETURN " + expression;
    PhysicalPlan plan = InMemoryQueries.map(STORAGE, STATISTICS, query);
    Object value =
        InMemoryQueries.execute(STORAGE, plan, ExecutionOptions.withThreads(1))
            .getFirst()
            .getFirst();
    return plan.columnTypes().getFirst() == LogicalTypeId.DATE
        ? LocalDate.ofEpochDay((Long) value).toString()
        : String.valueOf(value);
  }

  @Test
  void partsAccessorsAndTruncationMatchSpark() {
    String t = "timestamp('2024-03-17 11:22:33.456789')";
    assertEquals("2024", one("date_part('YEAR', " + t + ")"));
    assertEquals("1", one("date_part('QUARTER', " + t + ")"));
    assertEquals("11", one("date_part('WEEK', " + t + ")"));
    assertEquals("1", one("date_part('DOW', " + t + ")"));
    assertEquals("7", one("date_part('DOW_ISO', " + t + ")"));
    assertEquals("77", one("date_part('DOY', " + t + ")"));
    assertEquals("6", one("weekday(" + t + ")"));
    assertEquals("33", one("second(" + t + ")"));
    assertEquals("21", one("century(" + t + ")"));
    assertEquals("2024-02-29", one("last_day(date('2024-02-10'))"));
    assertEquals("2024-03-01", one("date_trunc('month', date('2024-03-15'))"));
    assertEquals("2024-03-15", one("date_trunc('hour', date('2024-03-15'))"));
    assertEquals("2024-03-16", one("date('2024-03-15') + 1"));
    assertEquals("2024-03-16", one("1 + date('2024-03-15')"));
    assertEquals("2024-03-14", one("date('2024-03-15') - 1"));
    assertEquals("-1", one("unix_millis(timestamp('1969-12-31 23:59:59.9995'))"));
    assertEquals("2025-01-01", one("greatest(date('2024-01-01'), NULL, date('2025-01-01'))"));
    assertEquals("2", one("least(NULL, 2)"));
    assertEquals("3", one("greatest(1, 3, 2)"));
    assertEquals("1000000", one("unix_micros(timestamp_seconds(1.0000005))"));
    assertEquals("-1000000", one("unix_micros(timestamp_seconds(-1.0000005))"));
    assertEquals("null", one("timestamp_seconds(0.0 / 0.0)"));
    assertEquals("UTC", one("current_timezone()"));
    assertEquals("Sun", one("dayname(" + t + ")"));
    assertEquals("Mar", one("monthname(date('2024-03-17'))"));
    assertEquals(
        "2024-03-17 11:22:33.456789 Sun March",
        one("date_format(" + t + ", 'yyyy-MM-dd HH:mm:ss.SSSSSS EEE MMMM')"));
    assertEquals("2024-03-05", one("to_date('05 Mar 2024', 'dd MMM yyyy')"));
    assertEquals("2024-01-01", one("to_date('2024')"));
    assertEquals("2024-03-05", one("to_date('2024-3-5')"));
    assertEquals(
        "1709643600000000",
        one("unix_micros(to_timestamp('2024-03-05 13:00', 'yyyy-MM-dd HH:mm'))"));
    assertEquals("1719817323000000", one("unix_micros(to_timestamp('2024-07-01 12:32:03+05:30'))"));
    assertEquals("2024-03-01", one("time_bucket(interval('1 month'), date('2024-03-15'))"));
    assertEquals("2024-02-20", one("time_bucket(interval('1 month 1 day'), date('2024-03-15'))"));
  }

  @Test
  void invalidInputFailsClearly() {
    for (String bad :
        new String[] {
          "date_part('nonsense', date('2024-01-01'))",
          "date_part('MILLISECOND', date('2024-01-01'))",
          "date_part('QUARTER', interval('3 months'))",
          "date_trunc('nonsense', date('2024-01-01'))",
          "make_date(2023, 2, 29)",
          "make_date(0, 1, 1)",
          "epoch_ms(9223372036854775807)",
          "date('2024-03-15') + 3000000000",
          "to_years(1000000000)",
          "to_days(3000000000)",
          "to_hours(9223372036854775807)",
          "time_bucket(interval('0 days'), date('2024-03-15'))",
          "from_utc_timestamp(timestamp('2024-07-01 12:00:00'), 'Nope/Zone')",
          "timestamp_seconds(1e300)",
          "date_format(date('2024-01-01'), 'w')",
          "to_date('31/02/2024', 'dd/MM/yyyy')",
          "to_date('2024-03-05 tail', 'yyyy-MM-dd')",
          "to_timestamp('garbage', 'yyyy-MM-dd')"
        }) {
      assertTrue(
          assertThrows(BinderException.class, () -> one(bad), bad).getMessage().length() > 0);
    }
  }
}
