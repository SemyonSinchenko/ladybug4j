package io.github.semyonsinchenko.ladybug4j.main.expression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.BinderException;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.main.Connection;
import io.github.semyonsinchenko.ladybug4j.main.Database;
import io.github.semyonsinchenko.ladybug4j.main.DatabaseOptions;
import io.github.semyonsinchenko.ladybug4j.main.PreparedStatement;
import io.github.semyonsinchenko.ladybug4j.main.QueryResults;
import io.github.semyonsinchenko.ladybug4j.main.TestDatabases;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Temporal functions of change 145 end to end; expected values were observed on Spark 4.0.1. */
@Timeout(120)
class TemporalFunctionsQueryTest {

  private static String one(Connection connection, String expression) {
    try (QueryResults.Rows rows =
        QueryResults.materialize(connection.query("RETURN " + expression))) {
      Object value = rows.rows().getFirst()[0];
      return rows.columnType(0) == LogicalTypeId.DATE
          ? LocalDate.ofEpochDay((Long) value).toString()
          : String.valueOf(value);
    }
  }

  @Test
  void partsAccessorsAndTruncationMatchSpark() {
    try (Database database = Database.open(TestDatabases.benchmark(), DatabaseOptions.defaults());
        Connection c = database.connect()) {
      String t = "timestamp('2024-03-17 11:22:33.456789')";
      assertEquals("2024", one(c, "date_part('YEAR', " + t + ")"));
      assertEquals("1", one(c, "date_part('QUARTER', " + t + ")"));
      assertEquals("11", one(c, "date_part('WEEK', " + t + ")"));
      assertEquals("1", one(c, "date_part('DOW', " + t + ")"));
      assertEquals("7", one(c, "date_part('DOW_ISO', " + t + ")"));
      assertEquals("77", one(c, "date_part('DOY', " + t + ")"));
      assertEquals("6", one(c, "weekday(" + t + ")"));
      assertEquals("33", one(c, "second(" + t + ")"));
      assertEquals("21", one(c, "century(" + t + ")"));
      assertEquals("2024-02-29", one(c, "last_day(date('2024-02-10'))"));
      assertEquals("2024-03-01", one(c, "date_trunc('month', date('2024-03-15'))"));
      assertEquals("2024-03-15", one(c, "date_trunc('hour', date('2024-03-15'))"));
      assertEquals("2024-03-16", one(c, "date('2024-03-15') + 1"));
      assertEquals("2024-03-16", one(c, "1 + date('2024-03-15')"));
      assertEquals("2024-03-14", one(c, "date('2024-03-15') - 1"));
      assertEquals("-1", one(c, "unix_millis(timestamp('1969-12-31 23:59:59.9995'))"));
      assertEquals("2025-01-01", one(c, "greatest(date('2024-01-01'), NULL, date('2025-01-01'))"));
      assertEquals("2", one(c, "least(NULL, 2)"));
      assertEquals("3", one(c, "greatest(1, 3, 2)"));
      assertEquals("1000000", one(c, "unix_micros(timestamp_seconds(1.0000005))"));
      assertEquals("-1000000", one(c, "unix_micros(timestamp_seconds(-1.0000005))"));
      assertEquals("null", one(c, "timestamp_seconds(0.0 / 0.0)"));
      assertEquals("UTC", one(c, "current_timezone()"));
      assertEquals("Sun", one(c, "dayname(" + t + ")"));
      assertEquals("Mar", one(c, "monthname(date('2024-03-17'))"));
      assertEquals(
          "2024-03-17 11:22:33.456789 Sun March",
          one(c, "date_format(" + t + ", 'yyyy-MM-dd HH:mm:ss.SSSSSS EEE MMMM')"));
      assertEquals("2024-03-05", one(c, "to_date('05 Mar 2024', 'dd MMM yyyy')"));
      assertEquals("2024-01-01", one(c, "to_date('2024')"));
      assertEquals("2024-03-05", one(c, "to_date('2024-3-5')"));
      assertEquals(
          "1709643600000000",
          one(c, "unix_micros(to_timestamp('2024-03-05 13:00', 'yyyy-MM-dd HH:mm'))"));
      assertEquals(
          "1719817323000000", one(c, "unix_micros(to_timestamp('2024-07-01 12:32:03+05:30'))"));
      assertEquals("2024-03-01", one(c, "time_bucket(interval('1 month'), date('2024-03-15'))"));
      assertEquals(
          "2024-02-20", one(c, "time_bucket(interval('1 month 1 day'), date('2024-03-15'))"));
    }
  }

  @Test
  void sessionZoneMatchesSpark() {
    try (Database database = Database.open(TestDatabases.benchmark(), DatabaseOptions.defaults());
        Connection c = database.connect()) {
      String instant = "CAST('2024-07-01 12:00:00+00' AS TIMESTAMP_TZ)";
      assertEquals("12", one(c, "hour(" + instant + ")"));
      c.setTimeZone("America/New_York");
      assertEquals("8", one(c, "hour(" + instant + ")"));
      assertEquals("12", one(c, "hour(timestamp('2024-07-01 12:00:00'))"));
      // 2024-03-10 02:30 is in the gap: 07:30Z. 2024-11-03 01:30 overlaps: 05:30Z.
      assertEquals(
          "1710055800000000",
          one(c, "unix_micros(CAST(timestamp('2024-03-10 02:30:00') AS TIMESTAMP_TZ))"));
      assertEquals(
          "1730611800000000",
          one(c, "unix_micros(CAST(timestamp('2024-11-03 01:30:00') AS TIMESTAMP_TZ))"));
      // One day keeps the wall clock across the DST start; 24 hours do not.
      String before = "CAST('2024-03-09 17:00:00+00' AS TIMESTAMP_TZ)";
      assertEquals("1710086400000000", one(c, "unix_micros(" + before + " + interval('1 day'))"));
      assertEquals(
          "1710090000000000", one(c, "unix_micros(" + before + " + interval('24 hours'))"));
      assertEquals("America/New_York", one(c, "current_timezone()"));
      // Spark 4.0.1: an hour truncation keeps both hours of the overlap apart.
      assertEquals(
          "1730610000000000",
          one(
              c,
              "unix_micros(date_trunc('HOUR', CAST('2024-11-03 05:30:00+00' AS TIMESTAMP_TZ)))"));
      assertEquals(
          "1730613600000000",
          one(
              c,
              "unix_micros(date_trunc('HOUR', CAST('2024-11-03 06:30:00+00' AS TIMESTAMP_TZ)))"));
      // 2024-07-01 02:00Z is June 30 in New York: DAY truncates to 04:00Z.
      assertEquals(
          "1719720000000000",
          one(c, "unix_micros(date_trunc('DAY', CAST('2024-07-01 02:00:00+00' AS TIMESTAMP_TZ)))"));
      assertEquals(
          "1719867600000000",
          one(c, "unix_micros(from_utc_timestamp(" + instant + ", 'Asia/Tokyo'))"));
      assertEquals(
          "1719802800000000",
          one(c, "unix_micros(to_utc_timestamp(" + instant + ", 'Asia/Tokyo'))"));
      assertEquals(
          "1719882000000000",
          one(
              c,
              "unix_micros(from_utc_timestamp(timestamp('2024-07-01 12:00:00'), 'Asia/Tokyo'))"));
      c.setTimeZone("Asia/Kolkata");
      assertEquals("17", one(c, "hour(" + instant + ")"));
      assertThrows(IllegalArgumentException.class, () -> c.setTimeZone("Nope/Zone"));
      assertEquals("Asia/Kolkata", c.timeZone());
    }
  }

  @Test
  void currentTimeIsOneValuePerQueryAndAdvancesBetweenExecutions() throws InterruptedException {
    try (Database database = Database.open(TestDatabases.benchmark(), DatabaseOptions.defaults());
        Connection c = database.connect()) {
      PreparedStatement statement =
          c.prepare("RETURN unix_micros(current_timestamp()), unix_micros(current_timestamp())");
      long first;
      try (QueryResults.Rows rows = QueryResults.materialize(c.execute(statement))) {
        first = rows.getLong(0, 0);
        assertEquals(first, rows.getLong(0, 1));
      }
      Thread.sleep(2);
      try (QueryResults.Rows rows = QueryResults.materialize(c.execute(statement))) {
        assertTrue(rows.getLong(0, 0) > first);
      }
    }
  }

  @Test
  void aPreparedStatementFollowsTheZone() {
    try (Database database = Database.open(TestDatabases.benchmark(), DatabaseOptions.defaults());
        Connection c = database.connect()) {
      PreparedStatement statement =
          c.prepare("RETURN hour(CAST('2024-07-01 12:00:00+00' AS TIMESTAMP_TZ))");
      try (QueryResults.Rows rows = QueryResults.materialize(c.execute(statement))) {
        assertEquals(12L, ((Number) rows.rows().getFirst()[0]).longValue());
      }
      c.setTimeZone("Asia/Kolkata");
      try (QueryResults.Rows rows = QueryResults.materialize(c.execute(statement))) {
        assertEquals(17L, ((Number) rows.rows().getFirst()[0]).longValue());
      }
    }
  }

  @Test
  void invalidInputFailsClearly() {
    try (Database database = Database.open(TestDatabases.benchmark(), DatabaseOptions.defaults());
        Connection c = database.connect()) {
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
            assertThrows(BinderException.class, () -> one(c, bad), bad).getMessage().length() > 0);
      }
    }
  }
}
