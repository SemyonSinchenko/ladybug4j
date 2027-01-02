package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A projected CASE whose results are STRING constants, parameters or null runs in a generated
 * region and returns the interpreter's strings and nulls: eager, eager with verification, and
 * adaptive with the hand-off inside an execution.
 */
@Timeout(120)
class CodegenStringCaseTest {

  private static final String QUERY =
      "MATCH (a:Person)-[:knows]->(b:Person) RETURN a.ID, b.ID, CASE WHEN a.ID < b.ID THEN"
          + " 'ascending' WHEN b.ID % 7 = 0 THEN NULL WHEN b.ID % 3 = 1 THEN $label ELSE ''"
          + " END";

  private static QueryParameters label(String value) {
    return QueryParameters.empty().withString("label", value);
  }

  private static List<String> rows(
      Connection connection, PreparedStatement statement, QueryParameters values) {
    try (QueryResults.Rows result =
        QueryResults.materialize(connection.execute(statement, values))) {
      List<String> rows = new ArrayList<>();
      for (long row = 0; row < result.rowCount(); row++) {
        rows.add(
            result.getLong(row, 0)
                + "|"
                + result.getLong(row, 1)
                + "|"
                + (result.isNull(row, 2) ? "null" : "'" + result.getString(row, 2) + "'"));
      }
      rows.sort(null);
      return rows;
    }
  }

  private static List<String> run(Path path, CodegenOptions options, QueryParameters values) {
    try (Database database = CodegenModesTest.openMidScale(path, options, 1);
        Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare(QUERY, values);
      return rows(connection, statement, values);
    }
  }

  @Test
  void eagerAndVerifiedStringCasesEqualTheInterpreter() {
    Path path = NativeFixtures.midScaleDatabase();
    QueryParameters values = label("a parameter longer than twelve bytes");
    List<String> expected =
        run(path, CodegenOptions.defaults().withMode(CodegenOptions.Mode.INTERPRETED), values);
    assertTrue(expected.stream().anyMatch(row -> row.endsWith("|null")), "a null row");
    assertTrue(expected.stream().anyMatch(row -> row.endsWith("|''")), "an empty row");
    CodegenOptions eager = CodegenOptions.defaults().withMode(CodegenOptions.Mode.EAGER);
    try (Database database = CodegenModesTest.openMidScale(path, eager, 1);
        Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare(QUERY, values);
      assertTrue(statement.codegenStatus().containsValue("GENERATED"), statement.explainCodegen());
      assertEquals(expected, rows(connection, statement, values));
    }
    assertEquals(expected, run(path, eager.withVerify(true), values));
  }

  @Test
  void anAdaptiveStringCaseEqualsTheInterpreterAcrossTheHandOff() throws Exception {
    Path path = NativeFixtures.midScaleDatabase();
    QueryParameters values = label("p");
    List<String> expected =
        run(path, CodegenOptions.defaults().withMode(CodegenOptions.Mode.INTERPRETED), values);
    CodegenOptions adaptive =
        CodegenOptions.defaults()
            .withMode(CodegenOptions.Mode.ADAPTIVE)
            .withAdaptiveTimeBudget(java.time.Duration.ZERO);
    try (Database database = CodegenModesTest.openMidScale(path, adaptive, 1);
        Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare(QUERY, values);
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
      while (!statement.codegenStatus().containsValue("GENERATED")) {
        assertTrue(System.nanoTime() < deadline, statement.codegenStatus().toString());
        assertEquals(expected, rows(connection, statement, values));
        Thread.sleep(5);
      }
      for (QueryParameters execution : List.of(values, label("q"))) {
        List<String> want =
            run(
                path,
                CodegenOptions.defaults().withMode(CodegenOptions.Mode.INTERPRETED),
                execution);
        assertEquals(want, rows(connection, statement, execution));
      }
    }
  }

  /**
   * A string CASE that an aggregate consumes is written as strings, never fused into the update as
   * its codes: a null string parameter has a valid code, so a fused count would count it. Prepared
   * with a string and executed with null, the grouped counts equal the interpreter's.
   */
  @Test
  void anAggregatedStringCaseEqualsTheInterpreter() {
    String query =
        "MATCH (a:Person)-[:knows]->(b:Person) WITH a.ID % 5 AS k, CASE WHEN b.ID % 3 = 0 THEN"
            + " 'zero' WHEN b.ID % 3 = 1 THEN $p ELSE NULL END AS c RETURN k, count(c)";
    Path path = NativeFixtures.midScaleDatabase();
    List<String> expected = null;
    for (CodegenOptions.Mode mode :
        List.of(CodegenOptions.Mode.INTERPRETED, CodegenOptions.Mode.EAGER)) {
      try (Database database =
              CodegenModesTest.openMidScale(path, CodegenOptions.defaults().withMode(mode), 1);
          Connection connection = database.connect()) {
        PreparedStatement statement =
            connection.prepare(query, QueryParameters.empty().withString("p", "one"));
        try (QueryResults.Rows result =
            QueryResults.materialize(
                connection.execute(statement, QueryParameters.empty().withNull("p")))) {
          List<String> rows = new ArrayList<>();
          for (long row = 0; row < result.rowCount(); row++) {
            rows.add(result.getLong(row, 0) + "|" + result.getLong(row, 1));
          }
          rows.sort(null);
          if (expected == null) {
            expected = rows;
            assertEquals(5, rows.size(), rows.toString());
          } else {
            assertEquals(expected, rows, mode.toString());
          }
        }
      }
    }
  }
}
