package io.github.semyonsinchenko.ladybug4j.main.scan;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.main.Connection;
import io.github.semyonsinchenko.ladybug4j.main.Database;
import io.github.semyonsinchenko.ladybug4j.main.DatabaseOptions;
import io.github.semyonsinchenko.ladybug4j.main.PreparedStatement;
import io.github.semyonsinchenko.ladybug4j.main.QueryResults;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Extend predicate stage order by estimated pass fraction (change 135.8, design D2) over the native
 * {@code optimizer/benchmark-small-db}: the window over {@code knows.creationDate} runs before
 * {@code IS NOT NULL} whichever is written first, and both orders return the rows of the
 * hand-filtered data. The window's estimate needs the value range of a relationship property, which
 * the native statistics collector reads from the stored column chunks and in-memory statistics do
 * not model; the fixture's {@code knows.creationDate} spans 2010-2012.
 */
class ExtendPredicateOrderTest {

  private static final String FROM = "2011-06-01 00:00:00";
  private static final String TO = "2011-06-20 00:00:00";

  private static Path database() {
    return NativeFixtures.path("optimizer/benchmark-small-db");
  }

  private static String line(PreparedStatement statement, String operator) {
    for (String line : statement.explain().split("\n")) {
      if (line.contains(operator)) {
        return line;
      }
    }
    throw new AssertionError("no " + operator + " in " + statement.explain());
  }

  private static long count(Connection connection, String query) {
    try (QueryResults.Rows rows =
        QueryResults.materialize(connection.execute(connection.prepare(query)))) {
      return ((Number) rows.rows().get(0)[0]).longValue();
    }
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
  void anExtendRunsTheWindowOverRelationshipPropertiesFirst() {
    String windowFirst =
        "MATCH (a:Person)-[k:knows]->(b:Person) WHERE k.creationDate >= timestamp('"
            + FROM
            + "') AND k.creationDate < timestamp('"
            + TO
            + "') AND k.creationDate IS NOT NULL RETURN count(*)";
    String windowLast =
        "MATCH (a:Person)-[k:knows]->(b:Person) WHERE k.creationDate IS NOT NULL AND"
            + " k.creationDate >= timestamp('"
            + FROM
            + "') AND k.creationDate < timestamp('"
            + TO
            + "') RETURN count(*)";
    try (Database database = Database.open(database(), DatabaseOptions.defaults());
        Connection connection = database.connect()) {
      for (String query : new String[] {windowFirst, windowLast}) {
        String extend = line(connection.prepare(query), "predicates=[");
        int window = extend.indexOf("THAN");
        int notNull = extend.indexOf("IS_NOT_NULL");
        assertTrue(window >= 0 && notNull > window, "window before IS NOT NULL: " + extend);
      }
      long first = count(connection, windowFirst);
      assertEquals(first, count(connection, windowLast));
      long expected = 0;
      try (QueryResults.Rows rows =
          QueryResults.materialize(
              connection.execute(
                  connection.prepare(
                      "MATCH (a:Person)-[k:knows]->(b:Person) RETURN k.creationDate")))) {
        for (Object[] row : rows.rows()) {
          if (row[0] != null) {
            long at = micros(row[0]);
            expected += at >= micros(FROM) && at < micros(TO) ? 1 : 0;
          }
        }
      }
      assertEquals(expected, first);
      assertTrue(first > 0, "the window holds some relationships");
    }
  }
}
