package io.github.semyonsinchenko.ladybug4j.main.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluationException;
import io.github.semyonsinchenko.ladybug4j.main.Connection;
import io.github.semyonsinchenko.ladybug4j.main.Database;
import io.github.semyonsinchenko.ladybug4j.main.DatabaseOptions;
import io.github.semyonsinchenko.ladybug4j.main.QueryResult;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatch;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Change 114: path assembly, the path functions, {@code properties}, element fields and the
 * quantifiers in every execution tier over the {@code graph-values-db} fixture. Interpreted, eager
 * and adaptive execution return the same rows and the same first error, for zero-length, recursive,
 * multi-table and fixed paths with missing fields, projected over all rows and after filters that
 * leave dense and sparse selections.
 */
@Timeout(180)
class PathCodegenModesTest {

  private static final List<String> QUERIES =
      List.of(
          "MATCH p = (a:P)-[:KNOWS*0..3]->(b:P) RETURN a.id, b.id, p, nodes(p), rels(p),"
              + " properties(rels(p), 'w'), is_trail(p), is_acyclic(p)",
          "MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) WHERE b.id > 1 RETURN a.id, b.id, size(nodes(p)),"
              + " list_transform(rels(p), r -> r.w), properties(nodes(p), 'name')",
          "MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) WHERE b.id = 2 RETURN a.id, p, rels(p)",
          "MATCH p = (a:P)-[:LIKES*1..3]->(b:P:Q) WHERE a.id < 20 RETURN a.id, b.id, p,"
              + " properties(nodes(p), 'name'), is_trail(p)",
          "MATCH p = (a:P)-[:KNOWS*1..3]->(b:P) WHERE all(r IN rels(p) WHERE r.w > 1) RETURN"
              + " a.id, b.id, any(n IN nodes(p) WHERE n.id = 2), none(r IN rels(p) WHERE r.w IS"
              + " NOT NULL), single(n IN nodes(p) WHERE n.id = a.id)",
          "MATCH p = (a:P)-[r:KNOWS]->(b:P) RETURN a.id, b.id, p, nodes(p), is_acyclic(p)");

  private static Database open(CodegenOptions.Mode mode) {
    return Database.open(
        NativeFixtures.path("csr-scan").resolve("graph-values-db/graph-values-db"),
        DatabaseOptions.defaults()
            .withCodegen(
                CodegenOptions.defaults()
                    .withMode(mode)
                    .withAdaptiveTimeBudget(java.time.Duration.ZERO)));
  }

  /** Every row of {@code query} in native shell text, sorted. */
  private static List<String> rows(Connection connection, String query) {
    List<String> rendered = new ArrayList<>();
    try (QueryResult result = connection.query(query)) {
      for (ResultBatch next = result.next(); next != null; next = result.next()) {
        try (ResultBatch batch = next) {
          for (int row = 0; row < batch.rowCount(); row++) {
            StringBuilder line = new StringBuilder();
            for (int c = 0; c < batch.columnCount(); c++) {
              line.append(c == 0 ? "" : "|").append(text(batch, row, c));
            }
            rendered.add(line.toString());
          }
        }
      }
    }
    rendered.sort(null);
    return rendered;
  }

  private static String text(ResultBatch batch, int row, int column) {
    if (batch.isNull(row, column)) {
      return "";
    }
    LogicalType type = batch.columnLogicalType(column);
    return switch (type.id()) {
      case NODE, REL, RECURSIVE_REL, LIST, ARRAY, STRUCT, MAP, UNION ->
          NativeValueText.render(batch.nestedView(column), row, type);
      case STRING -> batch.getString(row, column);
      case BOOL -> String.valueOf(batch.getBoolean(row, column));
      default -> String.valueOf(batch.getLong(row, column));
    };
  }

  @Test
  void everyTierReturnsTheInterpretedPathValuesAndFirstError() {
    List<List<String>> interpreted = new ArrayList<>();
    String interpretedError;
    try (Database database = open(CodegenOptions.Mode.INTERPRETED);
        Connection connection = database.connect()) {
      for (String query : QUERIES) {
        List<String> rows = rows(connection, query);
        assertFalse(rows.isEmpty(), query);
        interpreted.add(rows);
      }
      interpretedError = firstError(connection);
    }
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

  /** A list index out of range inside a lambda over a path's relationships. */
  private static String firstError(Connection connection) {
    RuntimeException failure =
        assertThrows(
            RuntimeException.class,
            () ->
                rows(
                    connection,
                    "MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) RETURN list_transform(rels(p),"
                        + " r -> [r.w][0])"));
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof ExpressionEvaluationException evaluation) {
        return evaluation.nativeMessage() + " at " + evaluation.source().renderedText();
      }
    }
    return failure.toString();
  }
}
