package io.github.semyonsinchenko.ladybug4j.main.expression;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.ParameterValues;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.TextStyle;
import java.time.temporal.ChronoUnit;
import java.time.temporal.IsoFields;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.StringJoiner;
import java.util.function.LongUnaryOperator;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The temporal functions over in-memory TIMESTAMP and TIMESTAMP_TZ columns, with 1 and 3 workers in
 * interpreted, eager and adaptive execution and in three session zones. Expected values come from
 * {@code java.time} over the builder's input values, never from the kernels.
 */
@Timeout(600)
class TemporalColumnsTest {

  private static final long MICROS_PER_SECOND = 1_000_000L;
  private static final long LIMIT = 4_000_000_000_000_000L;
  private static final String WALL_CLOCK_COLUMN = "ts_neg";
  private static final String INSTANT_COLUMN = "tz_pos";
  private static final String[] ZONES = {"UTC", "America/New_York", "Asia/Kolkata"};

  /** Rows of {@code N}; every tenth row has a null wall-clock and a null instant value. */
  private static final int ROWS = 1200;

  /** 1900-01-01T00:00Z and 2100-01-01T00:00Z in microseconds: the span of the drawn values. */
  private static final long FROM = -2_208_988_800_000_000L;

  private static final long TO = 4_102_444_800_000_000L;

  /**
   * Instants on both sides of the 2024 New York daylight-saving transitions, a negative value with
   * a fraction, and the epoch, as the first rows of both columns.
   */
  private static final long[] EDGES = {
    1_710_052_200_000_000L,
    1_710_055_800_000_000L,
    1_730_611_800_000_000L,
    1_730_615_400_000_000L,
    -1L,
    -315_619_200_025_987L,
    0L
  };

  private static final Map<Long, Long> WALL_CLOCK = new HashMap<>();
  private static final Map<Long, Long> INSTANT = new HashMap<>();
  private static String ids;
  private static InMemoryStorage storage;
  private static PlannerStatistics statistics;

  /**
   * {@code N(id INT64, ts_neg TIMESTAMP, tz_pos TIMESTAMP_TZ)}: seeded draws in [1900, 2100) after
   * the {@link #EDGES} rows; the expectation maps hold every row whose two values are non-null.
   */
  @BeforeAll
  static void buildTable() {
    CatalogSnapshot catalog =
        new TestCatalog()
            .node(
                "N",
                "id",
                property("id", LogicalTypeId.INT64),
                property(WALL_CLOCK_COLUMN, LogicalTypeId.TIMESTAMP),
                property(INSTANT_COLUMN, LogicalTypeId.TIMESTAMP_TZ))
            .build();
    SplittableRandom random = new SplittableRandom(145);
    Object[] keys = new Object[ROWS];
    Object[] wallClocks = new Object[ROWS];
    Object[] instants = new Object[ROWS];
    StringJoiner list = new StringJoiner(",", "[", "]");
    for (int row = 0; row < ROWS; row++) {
      long key = row;
      keys[row] = key;
      if (row % 10 == 9) {
        continue;
      }
      long wall = row < EDGES.length ? EDGES[row] : random.nextLong(FROM, TO);
      long inst = row < EDGES.length ? EDGES[row] : random.nextLong(FROM, TO);
      wallClocks[row] = wall;
      instants[row] = inst;
      WALL_CLOCK.put(key, wall);
      INSTANT.put(key, inst);
      list.add(Long.toString(key));
    }
    assertTrue(WALL_CLOCK.size() > 500, "safe rows: " + WALL_CLOCK.size());
    ids = list.toString();
    storage =
        InMemoryStorage.of(
            InMemoryTables.builder(catalog)
                .column("N", "id", keys)
                .column("N", WALL_CLOCK_COLUMN, wallClocks)
                .column("N", INSTANT_COLUMN, instants)
                .build());
    statistics = InMemoryStatistics.of(storage);
  }

  /** One tier, worker count and session zone that every query of a check runs in. */
  private record Session(CodegenOptions.Mode mode, int threads, String zone) {
    List<List<Object>> rows(String query) {
      return InMemoryQueries.executeRepeatedly(
              storage,
              statistics,
              query,
              ParameterValues.empty(),
              zone,
              ExecutionOptions.withThreads(threads),
              CodegenOptions.defaults()
                  .withMode(mode)
                  .withAdaptiveTimeBudget(java.time.Duration.ZERO),
              1)
          .getFirst()
          .rows();
    }
  }

  private static LocalDateTime local(long micros) {
    return LocalDateTime.ofEpochSecond(
        Math.floorDiv(micros, MICROS_PER_SECOND),
        (int) Math.floorMod(micros, MICROS_PER_SECOND) * 1000,
        ZoneOffset.UTC);
  }

  private static long micros(LocalDateTime time) {
    return time.toEpochSecond(ZoneOffset.UTC) * MICROS_PER_SECOND + time.getNano() / 1000;
  }

  private static long zonedLocal(long instant, ZoneId zone) {
    Instant at =
        Instant.ofEpochSecond(
            Math.floorDiv(instant, MICROS_PER_SECOND),
            Math.floorMod(instant, MICROS_PER_SECOND) * 1000);
    return micros(ZonedDateTime.ofInstant(at, zone).toLocalDateTime());
  }

  private record Check(String expression, LongUnaryOperator expected) {}

  private static List<Check> wallClockChecks(String column) {
    List<Check> checks = new ArrayList<>();
    checks.add(new Check("year(" + column + ")", v -> local(v).getYear()));
    checks.add(new Check("month(" + column + ")", v -> local(v).getMonthValue()));
    checks.add(new Check("day(" + column + ")", v -> local(v).getDayOfMonth()));
    checks.add(new Check("hour(" + column + ")", v -> local(v).getHour()));
    checks.add(new Check("minute(" + column + ")", v -> local(v).getMinute()));
    checks.add(new Check("second(" + column + ")", v -> local(v).getSecond()));
    checks.add(new Check("dayofyear(" + column + ")", v -> local(v).getDayOfYear()));
    checks.add(
        new Check("dayofweek(" + column + ")", v -> local(v).getDayOfWeek().getValue() % 7 + 1));
    checks.add(new Check("weekday(" + column + ")", v -> local(v).getDayOfWeek().getValue() - 1));
    checks.add(
        new Check(
            "weekofyear(" + column + ")", v -> local(v).get(IsoFields.WEEK_OF_WEEK_BASED_YEAR)));
    checks.add(
        new Check(
            "date_trunc('MONTH', " + column + ")",
            v -> micros(local(v).toLocalDate().withDayOfMonth(1).atStartOfDay())));
    checks.add(
        new Check(
            "date_trunc('WEEK', " + column + ")",
            v ->
                micros(
                    local(v)
                        .toLocalDate()
                        .with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
                        .atStartOfDay())));
    checks.add(
        new Check(
            "date_trunc('HOUR', " + column + ")",
            v -> micros(local(v).truncatedTo(ChronoUnit.HOURS))));
    checks.add(
        new Check(
            "last_day(" + column + ")",
            v -> local(v).toLocalDate().with(TemporalAdjusters.lastDayOfMonth()).toEpochDay()));
    return checks;
  }

  private static void assertTextColumn(
      Session connection, String expression, java.util.function.LongFunction<String> expected) {
    String query = "MATCH (n:N) WHERE n.id IN " + ids + " RETURN n.id, " + expression;
    List<List<Object>> rows = connection.rows(query);
    assertEquals(WALL_CLOCK.size(), rows.size(), expression);
    for (List<Object> row : rows) {
      long id = (Long) row.get(0);
      assertEquals(expected.apply(WALL_CLOCK.get(id)), row.get(1), expression + " at " + id);
    }
  }

  /** Text kernels and run-time string casts, whose inputs come from {@code date_format}. */
  private static void assertTextKernels(Session connection, String column) {
    assertTextColumn(
        connection,
        "dayname(" + column + ")",
        v -> local(v).getDayOfWeek().getDisplayName(TextStyle.SHORT, Locale.US));
    assertTextColumn(
        connection,
        "monthname(" + column + ")",
        v -> local(v).getMonth().getDisplayName(TextStyle.SHORT, Locale.US));
    DateTimeFormatter format = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss", Locale.US);
    assertTextColumn(
        connection,
        "date_format(" + column + ", 'yyyy-MM-dd HH:mm:ss')",
        v -> local(v).format(format));
    String day = "date_format(" + column + ", 'yyyy-MM-dd')";
    assertColumn(
        connection,
        "unix_date(to_date(" + day + ", 'yyyy-MM-dd'))",
        WALL_CLOCK,
        v -> local(v).toLocalDate().toEpochDay());
    assertColumn(
        connection,
        "unix_date(to_date(" + day + "))",
        WALL_CLOCK,
        v -> local(v).toLocalDate().toEpochDay());
    assertColumn(
        connection,
        "date_part('DAY', CAST(date_format(" + column + ", \"d 'days'\") AS INTERVAL))",
        WALL_CLOCK,
        v -> local(v).getDayOfMonth());
    assertColumn(
        connection,
        "hour(CAST(date_format(" + column + ", 'yyyy-MM-dd HH:mm:ss') AS TIMESTAMP))",
        WALL_CLOCK,
        v -> local(v).getHour());
    assertTextColumn(
        connection,
        "CAST(CAST(date_format(" + column + ", \"d 'days'\") AS INTERVAL) AS STRING)",
        v -> {
          int dayOfMonth = local(v).getDayOfMonth();
          return dayOfMonth + (dayOfMonth == 1 ? " day" : " days");
        });
  }

  private static void assertColumn(
      Session connection, String expression, Map<Long, Long> inputs, LongUnaryOperator expected) {
    String query = "MATCH (n:N) WHERE n.id IN " + ids + " RETURN n.id, " + expression;
    List<List<Object>> rows = connection.rows(query);
    assertEquals(inputs.size(), rows.size(), expression);
    for (List<Object> row : rows) {
      long id = (Long) row.get(0);
      assertEquals(
          expected.applyAsLong(inputs.get(id)),
          ((Number) row.get(1)).longValue(),
          expression + " at " + id);
    }
  }

  @Test
  void everyTierAgreesWithJavaTime() {
    String wallClock = "n." + WALL_CLOCK_COLUMN;
    String instant = "n." + INSTANT_COLUMN;
    for (CodegenOptions.Mode mode :
        List.of(
            CodegenOptions.Mode.INTERPRETED,
            CodegenOptions.Mode.EAGER,
            CodegenOptions.Mode.ADAPTIVE)) {
      for (int threads : new int[] {1, 3}) {
        for (String zoneName : ZONES) {
          Session connection = new Session(mode, threads, zoneName);
          ZoneId zone = ZoneId.of(zoneName);
          for (Check check : wallClockChecks(wallClock)) {
            assertColumn(connection, check.expression(), WALL_CLOCK, check.expected());
          }
          assertTextKernels(connection, wallClock);
          assertColumn(
              connection,
              "hour(" + instant + ")",
              INSTANT,
              v -> local(zonedLocal(v, zone)).getHour());
          assertColumn(
              connection,
              "day(" + instant + ")",
              INSTANT,
              v -> local(zonedLocal(v, zone)).getDayOfMonth());
          assertColumn(connection, "unix_micros(" + instant + ")", INSTANT, v -> v);
          assertColumn(
              connection, "unix_millis(" + instant + ")", INSTANT, v -> Math.floorDiv(v, 1000L));
          assertColumn(
              connection,
              "unix_micros(date_trunc('DAY', " + instant + "))",
              INSTANT,
              v -> {
                Instant at =
                    Instant.ofEpochSecond(
                        Math.floorDiv(v, MICROS_PER_SECOND),
                        Math.floorMod(v, MICROS_PER_SECOND) * 1000);
                LocalDate date = ZonedDateTime.ofInstant(at, zone).toLocalDate();
                return date.atStartOfDay(zone).toEpochSecond() * MICROS_PER_SECOND;
              });
        }
      }
    }
  }
}
