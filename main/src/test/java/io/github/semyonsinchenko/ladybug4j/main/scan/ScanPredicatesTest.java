package io.github.semyonsinchenko.ladybug4j.main.scan;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.main.Connection;
import io.github.semyonsinchenko.ladybug4j.main.Database;
import io.github.semyonsinchenko.ladybug4j.main.DatabaseOptions;
import io.github.semyonsinchenko.ladybug4j.main.PreparedStatement;
import io.github.semyonsinchenko.ladybug4j.main.QueryResults;
import io.github.semyonsinchenko.ladybug4j.main.pipeline.PipelineFixture;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Scan predicates (change 126): error-free conjuncts of the filters directly above a node scan run
 * inside the scan, fixed-width ones first, and the results equal the same filters applied over the
 * unfiltered scan in every codegen mode.
 */
class ScanPredicatesTest {

  private static final String SHAPE =
      "MATCH (c:Comment) WHERE c.content CONTAINS 'a' AND c.length > 100 RETURN count(c.ID)";

  private static Path database() {
    return PipelineFixture.fixture("optimizer/benchmark-small-db");
  }

  private static String scanLine(PreparedStatement statement) {
    for (String line : statement.explain().split("\n")) {
      if (line.contains("SCAN_NODE_TABLE")) {
        return line;
      }
    }
    throw new AssertionError("no scan in " + statement.explain());
  }

  /** The expected count, from every comment's two properties filtered in Java. */
  private static long handCount(Connection connection) {
    try (QueryResults.Rows rows =
        QueryResults.materialize(
            connection.execute(
                connection.prepare("MATCH (c:Comment) RETURN c.content, c.length")))) {
      long count = 0;
      for (long row = 0; row < rows.rowCount(); row++) {
        String content = rows.getString(row, 0);
        if (content != null
            && content.contains("a")
            && !rows.isNull(row, 1)
            && rows.getLong(row, 1) > 100) {
          count++;
        }
      }
      return count;
    }
  }

  @Test
  @Timeout(120)
  void theFixedWidthPredicateRunsFirstAndResultsMatch() {
    for (CodegenOptions.Mode mode : CodegenOptions.Mode.values()) {
      try (Database database =
              Database.open(
                  database(),
                  DatabaseOptions.defaults()
                      .withCodegen(CodegenOptions.defaults().withMode(mode)));
          Connection connection = database.connect()) {
        PreparedStatement statement = connection.prepare(SHAPE);
        String scan = scanLine(statement);
        int length = scan.indexOf("c.length");
        int contains = scan.indexOf("CONTAINS");
        assertTrue(scan.contains("scanPredicates=["), scan);
        assertTrue(length >= 0 && contains > length, "length before CONTAINS: " + scan);
        // Every filter stays in the plan.
        assertEquals(2, statement.explain().split("FILTER", -1).length - 1, statement.explain());
        long expected = handCount(connection);
        assertTrue(expected > 0, "the fixture has matching comments");
        try (QueryResults.Rows rows = QueryResults.materialize(connection.execute(statement))) {
          assertEquals(expected, rows.getLong(0, 0), SHAPE + " in " + mode);
        }
      }
    }
  }

  @Test
  @Timeout(120)
  void aPrimaryKeyScanTakesNoScanPredicates() {
    try (Database database = Database.open(database(), DatabaseOptions.defaults());
        Connection connection = database.connect()) {
      PreparedStatement statement =
          connection.prepare("MATCH (c:Comment) WHERE c.ID = 1 AND c.length > 0 RETURN c.ID");
      assertFalse(scanLine(statement).contains("scanPredicates"), statement.explain());
    }
  }

  @Test
  @Timeout(120)
  void aFilterThatMayRaiseBlocksTheLaterPredicates() {
    // The division raises (divide by zero) for every comment with a length; `c.length < 0`
    // drops every row. Below the division, the length test would hide its error, so it may become
    // a scan predicate only when the planner applies it first, and then no row reaches the
    // division.
    String query =
        "MATCH (c:Comment) WHERE 100 / (c.length - c.length) > 1 AND c.length < 0"
            + " RETURN count(*)";
    try (Database database = Database.open(database(), DatabaseOptions.defaults());
        Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare(query);
      String explain = statement.explain();
      // EXPLAIN lists a pipeline from its sink to its source: the filter applied first is last.
      int castLine = -1;
      int lengthLine = -1;
      String[] lines = explain.split("\n");
      for (int i = 0; i < lines.length; i++) {
        if (lines[i].contains(" FILTER ")) {
          castLine = lines[i].contains("DIVIDE") || lines[i].contains("/") ? i : castLine;
          lengthLine = lines[i].contains("LESS_THAN") ? i : lengthLine;
        }
      }
      assertTrue(castLine >= 0 && lengthLine >= 0, explain);
      boolean castFirst = castLine > lengthLine;
      String scan = scanLine(statement);
      assertFalse(scan.contains("DIVIDE"), "a division is no scan predicate: " + scan);
      if (castFirst) {
        assertFalse(
            scan.contains("scanPredicates"), "the division blocks the length test: " + scan);
        assertThrows(
            RuntimeException.class,
            () -> QueryResults.materialize(connection.execute(statement)).close());
      } else {
        try (QueryResults.Rows rows = QueryResults.materialize(connection.execute(statement))) {
          assertEquals(0, rows.getLong(0, 0));
        }
      }
    }
  }
}
