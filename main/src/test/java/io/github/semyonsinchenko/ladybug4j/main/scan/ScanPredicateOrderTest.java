package io.github.semyonsinchenko.ladybug4j.main.scan;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.main.testing.BenchmarkData;
import io.github.semyonsinchenko.ladybug4j.optimizer.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Scan predicate stage order by estimated pass fraction (change 135.8, design D2): within the
 * fixed-width class, a node scan's stages run in ascending native selectivity, the ordered
 * comparisons of one column adjacent as one range group, and every order returns the rows of the
 * hand-filtered data. The in-memory benchmark data's {@code Comment.creationDate} spans 2010-2012,
 * so a window of a few days passes far fewer rows than a conjunct with native's fixed 0.1. The
 * extend's order is in {@link ExtendPredicateOrderTest}.
 */
class ScanPredicateOrderTest {

  private static final String FROM = "2011-06-01 00:00:00";
  private static final String TO = "2011-06-20 00:00:00";

  /** Timestamps span three years from 2010-01-01, so the window passes few rows. */
  private static final InMemoryStorage STORAGE =
      BenchmarkData.builder().timestampSpanSeconds(3L * 365 * 86_400).storage();

  private static final PlannerStatistics STATISTICS = InMemoryStatistics.of(STORAGE);

  private static String line(String query, String operator) {
    String explain = InMemoryQueries.map(STORAGE, STATISTICS, query).explain();
    for (String line : explain.split("\n")) {
      if (line.contains(operator)) {
        return line;
      }
    }
    throw new AssertionError("no " + operator + " in " + explain);
  }

  private static long count(String query) {
    return ((Number) InMemoryQueries.execute(STORAGE, STATISTICS, query).get(0).get(0)).longValue();
  }

  private static List<List<Object>> rows(String query) {
    return InMemoryQueries.execute(STORAGE, STATISTICS, query);
  }

  private static long micros(String text) {
    return micros(LocalDateTime.parse(text.replace(' ', 'T')));
  }

  /** A result timestamp as microseconds since the epoch. */
  private static long micros(Object value) {
    return switch (value) {
      case LocalDateTime time ->
          time.toEpochSecond(ZoneOffset.UTC) * 1_000_000L + time.getNano() / 1000;
      case java.time.Instant instant ->
          instant.getEpochSecond() * 1_000_000L + instant.getNano() / 1000;
      case Number number -> number.longValue();
      default -> throw new AssertionError("a timestamp result of " + value.getClass());
    };
  }

  @Test
  @Timeout(120)
  void aNodeScanRunsTheNarrowWindowFirst() {
    String query =
        "MATCH (c:Comment) WHERE c.length > 10 AND c.creationDate >= timestamp('"
            + FROM
            + "') AND c.creationDate < timestamp('"
            + TO
            + "') RETURN count(*)";
    String scan = line(query, "SCAN_NODE_TABLE");
    int window = scan.indexOf("c.creationDate");
    int length = scan.indexOf("c.length");
    assertTrue(window >= 0 && length > window, "window before length: " + scan);
    assertTrue(
        scan.lastIndexOf("c.creationDate") < length, "the window's two stages adjacent: " + scan);
    long expected = 0;
    for (List<Object> row : rows("MATCH (c:Comment) RETURN c.length, c.creationDate")) {
      if (row.get(0) != null && row.get(1) != null && ((Number) row.get(0)).longValue() > 10) {
        long at = micros(row.get(1));
        expected += at >= micros(FROM) && at < micros(TO) ? 1 : 0;
      }
    }
    assertEquals(expected, count(query));
  }
}
