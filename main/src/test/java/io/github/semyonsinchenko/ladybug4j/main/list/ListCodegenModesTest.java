package io.github.semyonsinchenko.ladybug4j.main.list;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluationException;
import io.github.semyonsinchenko.ladybug4j.main.Connection;
import io.github.semyonsinchenko.ladybug4j.main.Database;
import io.github.semyonsinchenko.ladybug4j.main.DatabaseOptions;
import io.github.semyonsinchenko.ladybug4j.main.QueryResults;
import io.github.semyonsinchenko.ladybug4j.main.binder.BinderFixtures;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import jdk.jfr.Configuration;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * List regions in every execution tier: interpreted, eager, and adaptive execution return the same
 * values and the same first error, a list kernel reports its specific fusion boundary in the
 * code-generation report, and an independent scalar region of the same query still compiles.
 */
@Timeout(180)
class ListCodegenModesTest {

  private static final List<String> QUERIES =
      List.of(
          "MATCH (p:Person) WHERE p.ID > 10 RETURN p.ID, [p.ID, NULL, p.ID][-1],"
              + " size([p.firstName])",
          "MATCH (p:Person) WHERE list_contains([p.ID, 1, 2, 3], 2) AND p.ID > 0 RETURN p.ID,"
              + " list_filter([p.ID, 3, NULL], x -> x > 2), list_transform([p.firstName], y -> y ="
              + " 'a')",
          "MATCH (p:Person) WHERE [p.ID] < [500] RETURN p.ID, range(p.ID, p.ID, 1)[1:],"
              + " list_reverse(list_append([p.ID], p.ID))",
          "MATCH (p:Person) RETURN [p.firstName] AS l, COUNT(*)",
          "MATCH (p:Person) WHERE any(x IN [p.ID, 3] WHERE x > 20) RETURN p.ID,"
              + " all(x IN [p.ID, NULL] WHERE x > 10), none(y IN [p.firstName] WHERE y = 'a'),"
              + " single(x IN [p.ID, 1, 2] WHERE x < 2)");

  private static Database open(CodegenOptions.Mode mode) {
    return Database.open(
        BinderFixtures.repositoryRoot().resolve("fixtures/native-v49/optimizer/benchmark-small-db"),
        DatabaseOptions.defaults()
            .withCodegen(CodegenOptions.defaults().withMode(mode).withAdaptiveBatchThreshold(1)));
  }

  private static List<String> rows(Connection connection, String query) {
    try (QueryResults.Rows rows = QueryResults.materialize(connection.query(query))) {
      List<String> rendered = new ArrayList<>();
      for (Object[] row : rows.rows()) {
        rendered.add(Arrays.deepToString(row));
      }
      rendered.sort(null);
      return rendered;
    }
  }

  @Test
  void everyTierReturnsTheInterpretedValuesAndFirstError() {
    List<List<String>> interpreted = new ArrayList<>();
    String interpretedError;
    try (Database database = open(CodegenOptions.Mode.INTERPRETED);
        Connection connection = database.connect()) {
      for (String query : QUERIES) {
        interpreted.add(rows(connection, query));
      }
      interpretedError = firstError(connection);
    }
    assertFalse(interpreted.getFirst().isEmpty(), "the fixture has persons");
    for (CodegenOptions.Mode mode :
        List.of(CodegenOptions.Mode.EAGER, CodegenOptions.Mode.ADAPTIVE)) {
      try (Database database = open(mode);
          Connection connection = database.connect()) {
        int i = 0;
        for (String query : QUERIES) {
          assertEquals(interpreted.get(i++), rows(connection, query), mode + " " + query);
        }
        assertEquals(interpretedError, firstError(connection), mode.toString());
      }
    }
  }

  private static String firstError(Connection connection) {
    RuntimeException failure =
        assertThrows(
            RuntimeException.class,
            () ->
                QueryResults.materialize(
                        connection.query("MATCH (p:Person) WHERE p.ID > 10 RETURN [p.ID][0]"))
                    .close());
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof ExpressionEvaluationException evaluation) {
        return evaluation.nativeMessage() + " at " + evaluation.source().renderedText();
      }
    }
    return failure.toString();
  }

  @TempDir Path scratch;

  /** The RESULT copied bytes the query event of each query reports, in query order. */
  private List<Long> resultCopies(CodegenOptions.Mode mode) throws Exception {
    Path settings = BinderFixtures.repositoryRoot().resolve("benchmark/perf/ladybug4j.jfc");
    List<Long> copies = new ArrayList<>();
    try (Database database = open(mode);
        Connection connection = database.connect()) {
      for (String query : QUERIES) {
        Path dump = Files.createTempFile(scratch, "copies", ".jfr");
        try (Recording recording = new Recording(Configuration.create(settings))) {
          recording.start();
          rows(connection, query);
          recording.stop();
          recording.dump(dump);
        }
        long copied = 0;
        int events = 0;
        for (RecordedEvent event : RecordingFile.readAllEvents(dump)) {
          if (event.getEventType().getName().equals("ladybug4j.Query")) {
            copied += event.getLong("copiedResultBytes");
            events++;
          }
        }
        assertEquals(1, events, query);
        copies.add(copied);
      }
    }
    return copies;
  }

  @Test
  void everyTierReportsTheSameListCopies() throws Exception {
    List<Long> interpreted = resultCopies(CodegenOptions.Mode.INTERPRETED);
    // The list queries move elements, so each reports RESULT copies beyond the collector's.
    assertTrue(interpreted.stream().allMatch(c -> c > 0), interpreted.toString());
    assertEquals(interpreted, resultCopies(CodegenOptions.Mode.EAGER));
    assertEquals(interpreted, resultCopies(CodegenOptions.Mode.ADAPTIVE));
  }

  @Test
  void theReportNamesTheListFusionBoundaryAndCompilesTheScalarRegion() {
    try (Database database = open(CodegenOptions.Mode.EAGER);
        Connection connection = database.connect()) {
      String report =
          connection
              .prepare(
                  "MATCH (p:Person)<-[:hasModerator]-(f:Forum) WHERE p.birthday >"
                      + " DATE(\"1990-01-01\") AND f.title CONTAINS \"e\""
                      + " RETURN f.ID, list_filter([p.ID, 3], x -> x > p.ID)")
              .explainCodegen();
      assertTrue(report.contains("status GENERATED"), report);
      assertTrue(report.contains("evaluates its lambda in the list's element domain"), report);
    }
  }
}
