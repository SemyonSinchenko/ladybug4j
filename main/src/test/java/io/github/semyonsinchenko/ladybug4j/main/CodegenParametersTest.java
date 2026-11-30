package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Change 120 "Parameters are execution constants": a parameter in a generated region reads a typed
 * slot filled per execution, so values share one compiled class, never enter generated source, and
 * only the parameter's type is part of the cache key. Eager and adaptive modes.
 */
@Timeout(120)
class CodegenParametersTest {

  private static final String FILTER =
      "MATCH (c:Comment) WHERE c.length > $min AND c.content CONTAINS $s RETURN c.ID, c.length";

  private static QueryParameters values(long min, String s) {
    return QueryParameters.empty().withInt64("min", min).withString("s", s);
  }

  private static List<String> rows(
      Connection connection, PreparedStatement statement, QueryParameters values) {
    try (QueryResults.Rows result =
        QueryResults.materialize(connection.execute(statement, values))) {
      List<String> rows = new ArrayList<>();
      for (long row = 0; row < result.rowCount(); row++) {
        rows.add(result.getLong(row, 0) + "|" + result.getLong(row, 1));
      }
      rows.sort(null);
      return rows;
    }
  }

  private static List<String> scalarRows(String query, QueryParameters values) {
    try (Database database =
            CodegenModesTest.open(
                NativeFixtures.benchmarkDatabase(),
                CodegenOptions.defaults().withMode(CodegenOptions.Mode.INTERPRETED));
        Connection connection = database.connect()) {
      return rows(connection, connection.prepare(query, values), values);
    }
  }

  private static List<String> classNames(String report) {
    List<String> names = new ArrayList<>();
    Matcher matcher = Pattern.compile("class (\\S+) cache").matcher(report);
    while (matcher.find()) {
      names.add(matcher.group(1));
    }
    return names;
  }

  @Test
  void valuesShareAClassAcrossExecutionsInEagerMode() {
    try (Database database =
            CodegenModesTest.open(
                NativeFixtures.benchmarkDatabase(),
                CodegenOptions.defaults().withMode(CodegenOptions.Mode.EAGER));
        Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare(FILTER, values(100, "a"));
      assertTrue(statement.codegenStatus().containsValue("GENERATED"), statement.explainCodegen());
      for (QueryParameters execution : List.of(values(100, "a"), values(10, "e"))) {
        CodegenModesTest.Outcome outcome = run(connection, statement, execution);
        assertEquals(scalarRows(FILTER, execution), outcome.rows());
        assertTrue(
            CodegenModesTest.generatedBatches(outcome.profile(), statement.codegenStatus()) > 0);
      }
      assertEquals(1, statement.plannings(), "no second plan, so no second compilation");
      String other = connection.prepare(FILTER, values(5, "zz")).explainCodegen();
      assertTrue(other.contains(" cache HIT "), other);
      assertFalse(other.contains(" cache MISS "), other);
      assertEquals(classNames(statement.explainCodegen()), classNames(other));
    }
  }

  @Test
  void valuesShareAClassAcrossExecutionsInAdaptiveMode() throws Exception {
    try (Database database =
            CodegenModesTest.open(
                NativeFixtures.benchmarkDatabase(),
                CodegenOptions.defaults()
                    .withMode(CodegenOptions.Mode.ADAPTIVE)
                    .withAdaptiveTimeBudget(java.time.Duration.ZERO));
        Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare(FILTER, values(100, "a"));
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
      long value = 0;
      while (!statement.codegenStatus().containsValue("GENERATED")) {
        assertTrue(System.nanoTime() < deadline, statement.codegenStatus().toString());
        QueryParameters execution = values(value++ % 3 * 50, "a");
        assertEquals(scalarRows(FILTER, execution), rows(connection, statement, execution));
        Thread.sleep(5);
      }
      for (QueryParameters execution : List.of(values(0, "o"), values(150, "a"))) {
        CodegenModesTest.Outcome outcome = run(connection, statement, execution);
        assertEquals(scalarRows(FILTER, execution), outcome.rows());
        assertTrue(
            CodegenModesTest.generatedBatches(outcome.profile(), statement.codegenStatus()) > 0);
      }
      assertEquals(1, statement.plannings());
    }
  }

  @Test
  void hostileStringParameterEqualsTheScalarEvaluator() {
    String hostile = "a\"; } /* */ \\u0022 System.exit(1); //' */";
    try (Database database =
            CodegenModesTest.open(
                NativeFixtures.benchmarkDatabase(),
                CodegenOptions.defaults().withMode(CodegenOptions.Mode.EAGER));
        Connection connection = database.connect()) {
      for (String s : List.of(hostile, "a")) {
        QueryParameters execution = values(0, s);
        PreparedStatement statement = connection.prepare(FILTER, execution);
        assertTrue(statement.codegenStatus().containsValue("GENERATED"));
        assertEquals(scalarRows(FILTER, execution), rows(connection, statement, execution));
        assertFalse(statement.explainCodegen().contains(hostile));
      }
    }
  }

  @Test
  void parameterTypeIsPartOfTheKey() {
    String query =
        "MATCH (c:Comment) WHERE c.length > 100 AND $x IS NOT NULL RETURN c.ID, c.length";
    try (Database database =
            CodegenModesTest.open(
                NativeFixtures.benchmarkDatabase(),
                CodegenOptions.defaults().withMode(CodegenOptions.Mode.EAGER));
        Connection connection = database.connect()) {
      String int64 =
          connection.prepare(query, QueryParameters.empty().withInt64("x", 1)).explainCodegen();
      String string =
          connection.prepare(query, QueryParameters.empty().withString("x", "1")).explainCodegen();
      assertFalse(classNames(int64).isEmpty(), int64);
      assertNotEquals(classNames(int64), classNames(string), int64 + "\n" + string);
      String literal =
          connection
              .prepare("MATCH (c:Comment) WHERE c.length > 100 AND 1 IS NOT NULL RETURN c.ID")
              .explainCodegen();
      assertFalse(classNames(literal).contains(classNames(int64).getFirst()), literal);
    }
  }

  private static CodegenModesTest.Outcome run(
      Connection connection, PreparedStatement statement, QueryParameters values) {
    try (QueryResults.Rows result =
        QueryResults.materialize(connection.execute(statement, values))) {
      List<String> rows = new ArrayList<>();
      for (long row = 0; row < result.rowCount(); row++) {
        rows.add(result.getLong(row, 0) + "|" + result.getLong(row, 1));
      }
      rows.sort(null);
      return new CodegenModesTest.Outcome(rows, result.profile());
    }
  }
}
