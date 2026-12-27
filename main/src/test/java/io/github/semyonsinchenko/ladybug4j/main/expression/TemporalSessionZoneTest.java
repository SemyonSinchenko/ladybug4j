package io.github.semyonsinchenko.ladybug4j.main.expression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.main.Connection;
import io.github.semyonsinchenko.ladybug4j.main.Database;
import io.github.semyonsinchenko.ladybug4j.main.DatabaseOptions;
import io.github.semyonsinchenko.ladybug4j.main.PreparedStatement;
import io.github.semyonsinchenko.ladybug4j.main.QueryResults;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The session zone and per-execution current time through the {@code Connection} and {@code
 * PreparedStatement} API; expected values were observed on Spark 4.0.1. Constant temporal functions
 * are in {@link TemporalFunctionsQueryTest}.
 */
@Timeout(120)
class TemporalSessionZoneTest {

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
  void sessionZoneMatchesSpark() {
    try (Database database =
            Database.open(NativeFixtures.benchmarkDatabase(), DatabaseOptions.defaults());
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
    try (Database database =
            Database.open(NativeFixtures.benchmarkDatabase(), DatabaseOptions.defaults());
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
    try (Database database =
            Database.open(NativeFixtures.benchmarkDatabase(), DatabaseOptions.defaults());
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
  void sparkEpochFunctionsFollowTheSessionZone() {
    try (Database database =
            Database.open(NativeFixtures.benchmarkDatabase(), DatabaseOptions.defaults());
        Connection c = database.connect()) {
      c.setTimeZone("America/New_York");
      // Wall-clock values are read in the session zone, like unix_seconds.
      assertEquals("1460088000", one(c, "unix_timestamp('2016-04-08', 'yyyy-MM-dd')"));
      assertEquals("18000", one(c, "unix_timestamp(timestamp('1970-01-01 00:00:00'))"));
      assertEquals("1969-12-31 19:00:00", one(c, "from_unixtime(0)"));
      assertEquals(
          "1419766245887000", one(c, "unix_micros(make_timestamp(2014, 12, 28, 6, 30, 45.887))"));
      // Spark's datediff is an INT.
      try (QueryResults.Rows rows =
          QueryResults.materialize(c.query("RETURN datediff('2024-03-01', '2024-02-01')"))) {
        assertEquals(LogicalTypeId.INT32, rows.columnType(0));
      }
    }
  }
}
