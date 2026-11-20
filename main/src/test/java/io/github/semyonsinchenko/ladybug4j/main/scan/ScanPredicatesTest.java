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
 * Scan predicates (change 126): conjuncts of the filters directly above a node scan run inside the
 * scan, fixed-width ones first, a conjunct that may raise behind the conjuncts applied before it
 * (change 135.15), and the results equal the same filters applied over the unfiltered scan in every
 * codegen mode.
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
  void aConjunctThatMayRaiseRunsBehindItsGuardInTheScan() {
    // Change 135.15: the division divides by zero for every comment with a length, but the guard
    // written before it, `c.length < 0`, keeps no row. The scan may take both conjuncts; the
    // division then runs only behind the guard, so no row raises, in every mode.
    String query =
        "MATCH (c:Comment) WHERE c.length < 0 AND 100 / (c.length - c.length) > 1"
            + " RETURN count(*)";
    for (CodegenOptions.Mode mode : CodegenOptions.Mode.values()) {
      try (Database database =
              Database.open(
                  database(),
                  DatabaseOptions.defaults()
                      .withCodegen(CodegenOptions.defaults().withMode(mode)));
          Connection connection = database.connect()) {
        PreparedStatement statement = connection.prepare(query);
        String scan = scanLine(statement);
        assertTrue(scan.contains("scanPredicates=["), scan);
        try (QueryResults.Rows rows = QueryResults.materialize(connection.execute(statement))) {
          assertEquals(0, rows.getLong(0, 0), query + " in " + mode);
        }
      }
    }
  }

  @Test
  @Timeout(120)
  void aConjunctThatMayRaiseWithoutAGuardStillFails() {
    // Alone, the division is needed at every row: the query fails whether or not the scan takes
    // it. (With an error-free conjunct after it, the planner may apply that one first and succeed.)
    String query = "MATCH (c:Comment) WHERE 100 / (c.length - c.length) > 1 RETURN count(*)";
    try (Database database = Database.open(database(), DatabaseOptions.defaults());
        Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare(query);
      assertThrows(
          RuntimeException.class,
          () -> QueryResults.materialize(connection.execute(statement)).close());
    }
  }
}
