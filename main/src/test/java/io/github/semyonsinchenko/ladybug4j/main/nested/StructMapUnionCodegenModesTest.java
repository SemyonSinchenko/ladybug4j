package io.github.semyonsinchenko.ladybug4j.main.nested;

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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Struct, map and union regions in every execution tier: interpreted, eager, and adaptive execution
 * return the same values and the same first error; each structural kernel reports its specific
 * fusion boundary in the code-generation report while an independent INT64 comparison of the same
 * query still compiles. A structural node never enters a fused stage, so no generated class or
 * stage cache entry depends on field names or union members; they are resolved per evaluator.
 */
@Timeout(180)
class StructMapUnionCodegenModesTest {

  private static final List<String> QUERIES =
      List.of(
          "MATCH (p:Person) WHERE p.ID > 10 RETURN p.ID, {a: p.ID, b: p.firstName},"
              + " {a: p.ID, b: [p.ID]}.b",
          "MATCH (p:Person) WHERE map_extract(map([p.ID, 1], [p.firstName, 'x']), p.ID) <> []"
              + " AND p.ID > 0 RETURN p.ID, map_keys(map([p.firstName], [p.ID])),"
              + " size(map([p.ID], [p.ID]))",
          "MATCH (p:Person) WHERE union_tag(union_value(k := p.ID)) = 'k' RETURN p.ID,"
              + " union_value(v := p.firstName), union_extract(union_value(n := p.ID), 'n')",
          "MATCH (p:Person) WHERE {a: p.ID} < {a: 500} RETURN p.ID, {a: p.ID} = {b: p.ID}",
          "MATCH (p:Person) RETURN {g: p.gender} AS s, COUNT(*), COUNT(DISTINCT"
              + " union_value(i := p.ID))");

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
                        connection.query(
                            "MATCH (p:Person) WHERE p.ID > 10 RETURN map([p.ID], [1, 2])"))
                    .close());
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof ExpressionEvaluationException evaluation) {
        return evaluation.nativeMessage() + " at " + evaluation.source().renderedText();
      }
    }
    return failure.toString();
  }

  @Test
  void theReportNamesEachStructuralBoundaryAndCompilesTheScalarRegion() {
    // A region reports its first unfusable node, so each structural kernel gets its own query.
    List<List<String>> cases =
        List.of(
            List.of("{a: p.ID}", "produces a struct from per-field sources"),
            List.of("map_extract(map([p.ID], [1]), p.ID)", "reads a map operand's entry domain"),
            List.of("map([p.ID], [1])", "produces a map's entry list"),
            List.of("union_value(t := p.ID)", "produces a dense union"),
            List.of(
                "union_tag(union_value(t := p.ID))",
                "reads a struct or union operand's child views"),
            List.of("{a: p.ID}.a", "copies a struct field or union member"));
    try (Database database = open(CodegenOptions.Mode.EAGER);
        Connection connection = database.connect()) {
      for (List<String> structural : cases) {
        String report =
            connection
                .prepare(
                    "MATCH (p:Person)<-[:hasModerator]-(f:Forum) WHERE p.birthday >"
                        + " DATE(\"1990-01-01\") AND f.title CONTAINS \"e\""
                        + " RETURN f.ID, "
                        + structural.get(0))
                .explainCodegen();
        assertTrue(report.contains("status GENERATED"), report);
        assertTrue(report.contains(structural.get(1)), report);
      }
    }
  }
}
