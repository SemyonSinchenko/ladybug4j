package io.github.semyonsinchenko.ladybug4j.main.expression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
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
 * Three-valued {@code NOT} through whole queries in every execution tier: interpreted, eager and
 * adaptive execution return the same rows, as a filter and as a projected value. The vector
 * evaluator and generated stages are checked value by value against the row oracle in {@link
 * ScalarDifferentialTest}.
 */
@Timeout(180)
class NotCodegenModesTest {

  private static final List<String> QUERIES =
      List.of(
          "MATCH (p:Person) WHERE NOT p.ID > 1000100 RETURN p.ID",
          "MATCH (p:Person) WHERE NOT (p.ID > 1000050 AND p.ID < 1000200) RETURN p.ID, NOT p.ID ="
              + " 1000004",
          "MATCH (p:Person) RETURN p.ID, NOT p.firstName CONTAINS 'a', NOT NOT p.ID < 1000020");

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
  void everyTierReturnsTheInterpretedRows() {
    List<List<String>> interpreted = new ArrayList<>();
    try (Database database = open(CodegenOptions.Mode.INTERPRETED);
        Connection connection = database.connect()) {
      for (String query : QUERIES) {
        interpreted.add(rows(connection, query));
      }
    }
    assertFalse(interpreted.getFirst().isEmpty(), "some persons have an ID of at most 1000100");
    for (CodegenOptions.Mode mode :
        List.of(CodegenOptions.Mode.EAGER, CodegenOptions.Mode.ADAPTIVE)) {
      try (Database database = open(mode);
          Connection connection = database.connect()) {
        int i = 0;
        for (String query : QUERIES) {
          assertEquals(interpreted.get(i++), rows(connection, query), mode + " " + query);
        }
      }
    }
  }

  @Test
  void notAsAFilterKeepsExactlyTheRowsWhereItsOperandIsFalse() {
    try (Database database = open(CodegenOptions.Mode.INTERPRETED);
        Connection connection = database.connect()) {
      List<String> negated =
          rows(connection, "MATCH (p:Person) WHERE NOT p.ID > 1000100 RETURN p.ID");
      List<String> complement =
          rows(connection, "MATCH (p:Person) WHERE p.ID <= 1000100 RETURN p.ID");
      assertEquals(complement, negated);
      assertTrue(negated.size() < rows(connection, "MATCH (p:Person) RETURN p.ID").size());
    }
  }
}
