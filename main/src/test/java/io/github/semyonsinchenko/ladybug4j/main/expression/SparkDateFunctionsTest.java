package io.github.semyonsinchenko.ladybug4j.main.expression;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.BinderException;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluationException;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The Spark date functions that have no native name ({@code date_add}, {@code datediff}, {@code
 * add_months}, {@code months_between}, {@code next_day}, {@code trunc}, {@code make_timestamp},
 * {@code unix_timestamp}, {@code from_unixtime}) and zone arguments read from rows. Expected values
 * follow the Spark 4.0 documentation examples and hand-derived calendar arithmetic.
 */
@Timeout(300)
class SparkDateFunctionsTest {

  private static final InMemoryTables TABLES = table();

  private static final InMemoryStorage STORAGE = InMemoryStorage.of(TABLES);

  @AfterAll
  static void close() {
    TABLES.close();
  }

  private static InMemoryTables table() {
    CatalogSnapshot catalog =
        new TestCatalog()
            .node(
                "Z",
                "id",
                property("id", LogicalTypeId.INT64),
                property("zone", LogicalTypeId.STRING),
                property("day", LogicalTypeId.STRING))
            .build();
    return InMemoryTables.builder(catalog)
        .column("Z", "id", 0L, 1L, 2L, 3L, 4L)
        .column("Z", "zone", "Asia/Tokyo", "+05:30", "UTC-8", "PST", null)
        .column("Z", "day", "TU", "wednesday", "Sun", null, "fri")
        .build();
  }

  private static List<List<Object>> query(String cypher, CodegenOptions.Mode mode, int threads) {
    List<List<Object>> rows =
        new ArrayList<>(
            InMemoryQueries.execute(
                    STORAGE,
                    InMemoryStatistics.of(STORAGE),
                    cypher,
                    ExecutionOptions.withThreads(threads),
                    CodegenOptions.defaults().withMode(mode).withAdaptiveTimeBudget(Duration.ZERO))
                .rows());
    rows.sort(Comparator.comparing(r -> String.valueOf(r.getFirst())));
    return rows;
  }

  private static List<Object> row(String cypher) {
    List<List<Object>> rows = query(cypher, CodegenOptions.Mode.INTERPRETED, 1);
    assertEquals(1, rows.size(), cypher);
    return rows.getFirst();
  }

  /** The first error's native message, raised at prepare (binder, folding) or while executing. */
  private static String failure(String cypher) {
    RuntimeException failure =
        assertThrows(
            RuntimeException.class,
            () -> query(cypher, CodegenOptions.Mode.INTERPRETED, 1),
            cypher);
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof ExpressionEvaluationException evaluation) {
        return evaluation.nativeMessage();
      }
      if (cause instanceof BinderException binder) {
        return binder.getMessage();
      }
    }
    throw new AssertionError(cypher + " failed without an evaluation error", failure);
  }

  private static String text(String expression) {
    return "date_format(" + expression + ", 'yyyy-MM-dd')";
  }

  @Test
  void dayStepsAndDifferences() {
    assertEquals(
        List.of("2024-02-01", "2024-02-29", "2023-12-31", "2024-01-02"),
        row(
            "RETURN "
                + text("date_add(date('2024-01-31'), 1)")
                + ", "
                + text("date_sub(date('2024-03-01'), 1)")
                + ", "
                + text("dateadd(date('2024-01-01'), -1)")
                + ", "
                + text("date_add('2024-01-01', 1)")));
    assertEquals(
        List.of(29L, -30L),
        row(
            "RETURN datediff(date('2024-03-01'), date('2024-02-01')),"
                + " date_diff('2024-01-01', '2024-01-31')"));
  }

  @Test
  void monthStepsClampToTheLastDay() {
    assertEquals(
        List.of("2024-02-29", "2016-09-30"),
        row(
            "RETURN "
                + text("add_months(date('2024-01-31'), 1)")
                + ", "
                + text("add_months('2016-08-31', 1)")));
    assertEquals(
        List.of(3.94959677, 3.9495967741935485, 1.0, 2.0),
        row(
            "RETURN months_between(timestamp('1997-02-28 10:30:00'), timestamp('1996-10-30"
                + " 00:00:00')), months_between(timestamp('1997-02-28 10:30:00'),"
                + " timestamp('1996-10-30 00:00:00'), false), months_between(date('2024-03-31'),"
                + " date('2024-02-29')), months_between(date('2024-03-15'), date('2024-01-15'))"));
  }

  @Test
  void nextDayAndTrunc() {
    assertEquals(
        List.of("2015-01-20", "2015-01-21", "2015-01-21"),
        row(
            "RETURN "
                + text("next_day(date('2015-01-14'), 'TU')")
                + ", "
                + text("next_day(date('2015-01-14'), 'wednesday')")
                + ", "
                + text("next_day(date('2015-01-14'), 'Wed')")));
    assertEquals(
        "Runtime exception: Illegal input for day of week: xx.",
        failure("RETURN next_day(date('2015-01-14'), 'xx')"));
    assertEquals(
        List.of("2019-07-29", "2019-07-01", "2019-08-01", "2019-01-01"),
        row(
            "RETURN "
                + text("trunc(date('2019-08-04'), 'week')")
                + ", "
                + text("trunc(date('2019-08-04'), 'quarter')")
                + ", "
                + text("trunc(date('2019-08-04'), 'MM')")
                + ", "
                + text("trunc(timestamp('2019-08-04 10:00:00'), 'YEAR')")));
    assertTrue(
        failure("RETURN trunc(date('2019-08-04'), 'DD')")
            .contains("Cannot use unit DD with DATE."));
  }

  @Test
  void makeTimestampRoundsSecondsAndRejectsInvalidFields() {
    assertEquals(
        List.of(1419748245887000L, 1419744645887000L, 1561939200000000L),
        row(
            "RETURN unix_micros(make_timestamp(2014, 12, 28, 6, 30, 45.887)),"
                + " unix_micros(make_timestamp(2014, 12, 28, 6, 30, 45.887, 'CET')),"
                + " unix_micros(make_timestamp(2019, 6, 30, 23, 59, 60))"));
    assertTrue(
        failure("RETURN make_timestamp(2019, 13, 1, 10, 11, 12, 'PST')")
            .contains("Date out of range: 2019-13-1."));
    assertTrue(
        failure("RETURN make_timestamp(2019, 1, 1, 10, 11, 60.5)").contains("Time out of range"));
  }

  @Test
  void unixSecondsBothWays() {
    assertEquals(
        List.of(1460073600L, 1460073600L, 1L, 86400L),
        row(
            "RETURN unix_timestamp('2016-04-08', 'yyyy-MM-dd'), to_unix_timestamp('2016-04-08',"
                + " 'yyyy-MM-dd'), unix_timestamp(timestamp('1970-01-01 00:00:01')),"
                + " unix_timestamp('1970-01-02 00:00:00')"));
    assertEquals(
        Arrays.asList("1970-01-01 00:00:00", "1970-01-02 00:00:00", null),
        row(
            "RETURN from_unixtime(0, 'yyyy-MM-dd HH:mm:ss'), from_unixtime(86400),"
                + " from_unixtime(NULL)"));
    assertEquals(List.of(true), row("RETURN unix_timestamp() > 1700000000"));
  }

  @Test
  void zonesAndWeekdaysFromRowsInEveryTier() {
    String cypher =
        "MATCH (z:Z) RETURN z.id,"
            + " unix_micros(from_utc_timestamp(timestamp('2024-07-01 12:00:00'), z.zone)),"
            + " unix_micros(to_utc_timestamp(timestamp('2024-07-01 12:00:00'), z.zone)),"
            + " unix_micros(convert_timezone('UTC', z.zone, timestamp('2024-07-01 12:00:00'))),"
            + " unix_micros(make_timestamp(2024, 7, 1, 12, 0, 0, z.zone)),"
            + " "
            + text("next_day(date('2015-01-14'), z.day)");
    long noon = 1719835200000000L;
    long hour = 3_600_000_000L;
    List<List<Object>> expected =
        List.of(
            List.of(
                0L,
                noon + 9 * hour,
                noon - 9 * hour,
                noon + 9 * hour,
                noon - 9 * hour,
                "2015-01-20"),
            List.of(
                1L,
                noon + 11 * hour / 2,
                noon - 11 * hour / 2,
                noon + 11 * hour / 2,
                noon - 11 * hour / 2,
                "2015-01-21"),
            List.of(
                2L,
                noon - 8 * hour,
                noon + 8 * hour,
                noon - 8 * hour,
                noon + 8 * hour,
                "2015-01-18"),
            Arrays.asList(
                3L, noon - 7 * hour, noon + 7 * hour, noon - 7 * hour, noon + 7 * hour, null),
            Arrays.asList(4L, null, null, null, null, "2015-01-16"));
    for (CodegenOptions.Mode mode : CodegenOptions.Mode.values()) {
      for (int threads : new int[] {1, 4}) {
        assertEquals(expected, query(cypher, mode, threads), mode + " x" + threads);
      }
    }
  }

  @Test
  void anInvalidZoneFailsAtBindingAsAConstantAndAtRuntimeFromARow() {
    assertTrue(
        failure("RETURN from_utc_timestamp(timestamp('2024-07-01 12:00:00'), 'Nope/Zone')")
            .contains("Invalid time zone: Nope/Zone."));
    assertEquals(
        "Runtime exception: Invalid time zone: Nope/Zone.",
        failure(
            "UNWIND ['Nope/Zone'] AS z RETURN from_utc_timestamp(timestamp('2024-07-01"
                + " 12:00:00'), z)"));
  }
}
