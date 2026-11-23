package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.main.binder.BinderFixtures;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * {@code CONTAINS} with an empty needle over the native string-kernel database (change 135.17, D4):
 * true for every non-null haystack, null for a null one, beyond native {@code v0.22.1}, whose
 * captured {@code oracle-contains.jsonl} holds false. The edge rows 0 to 7 are the empty string,
 * ASCII, two- and three-byte UTF-8, a four-byte emoji, a repeated prefix, a 400-byte value and
 * null; the 5000 further rows are distinct non-null values. A constant needle is decided at bind
 * time, a parameter or column needle per row; every mode and worker count must agree.
 */
@Timeout(600)
class EmptyNeedleQueriesTest {

  private static final List<CodegenOptions.Mode> MODES =
      List.of(
          CodegenOptions.Mode.INTERPRETED, CodegenOptions.Mode.EAGER, CodegenOptions.Mode.ADAPTIVE);

  private static final Path DATABASE =
      BinderFixtures.repositoryRoot()
          .resolve("fixtures/native-v49/string-kernels/string-kernel-db");

  private static final List<String> EDGE_IDS = List.of("0", "1", "2", "3", "4", "5", "6", "7");

  private static Database open(CodegenOptions.Mode mode, int threads) {
    return Database.open(
        DATABASE,
        TestDatabases.options(threads, 1L << 30, Duration.ofSeconds(20))
            .withCodegen(CodegenOptions.defaults().withMode(mode).withAdaptiveBatchThreshold(1)));
  }

  private static QueryResults.Rows run(
      Database database, String query, QueryParameters parameters) {
    try (Connection connection = database.connect()) {
      return QueryResults.materialize(connection.query(query, parameters));
    }
  }

  private static List<List<String>> text(QueryResults.Rows rows) {
    List<List<String>> out = new ArrayList<>();
    for (Object[] row : rows.rows()) {
      List<String> values = new ArrayList<>();
      for (Object value : row) {
        values.add(value == null ? null : value.toString());
      }
      out.add(values);
    }
    return out;
  }

  /** Rows of {@code id} and one value column per edge row. */
  private static List<List<String>> edges(List<String> values) {
    List<List<String>> out = new ArrayList<>();
    for (int i = 0; i < EDGE_IDS.size(); i++) {
      out.add(Arrays.asList(EDGE_IDS.get(i), values.get(i)));
    }
    return out;
  }

  private static void assertEveryMode(
      String query, QueryParameters parameters, List<List<String>> expected) {
    for (CodegenOptions.Mode mode : MODES) {
      for (int threads : new int[] {1, 4}) {
        try (Database database = open(mode, threads)) {
          // Twice, so the adaptive mode also runs its compiled stage.
          for (int run = 0; run < 2; run++) {
            assertEquals(
                expected,
                text(run(database, query, parameters)),
                query + " " + mode + " threads " + threads + " run " + run);
          }
        }
      }
    }
  }

  private static final List<String> NON_NULL_TRUE =
      Arrays.asList("true", "true", "true", "true", "true", "true", "true", null);

  @Test
  void aConstantEmptyNeedleIsContainedInEveryNonNullValue() {
    assertEveryMode(
        "MATCH (n:strings) WHERE n.id < 8 RETURN n.id, n.value CONTAINS '' ORDER BY n.id",
        QueryParameters.empty(),
        edges(NON_NULL_TRUE));
    assertEveryMode(
        "MATCH (n:strings) WHERE n.id < 8 RETURN n.id, NOT n.value CONTAINS \"\" ORDER BY n.id",
        QueryParameters.empty(),
        edges(Arrays.asList("false", "false", "false", "false", "false", "false", "false", null)));
    // As a filter the null row is dropped; its negation keeps no row.
    assertEveryMode(
        "MATCH (n:strings) WHERE n.value CONTAINS '' RETURN count(*)",
        QueryParameters.empty(),
        List.of(List.of("5007")));
    assertEveryMode(
        "MATCH (n:strings) WHERE NOT n.value CONTAINS '' RETURN count(*)",
        QueryParameters.empty(),
        List.of(List.of("0")));
    assertEveryMode(
        "MATCH (n:strings) WHERE n.value CONTAINS '' AND n.id < 3 RETURN n.id ORDER BY n.id",
        QueryParameters.empty(),
        List.of(List.of("0"), List.of("1"), List.of("2")));
  }

  @Test
  void aPerRowEmptyNeedleIsContainedInEveryNonNullValue() {
    assertEveryMode(
        "MATCH (n:strings) WHERE n.id < 8 RETURN n.id, n.value CONTAINS $needle ORDER BY n.id",
        QueryParameters.empty().withString("needle", ""),
        edges(NON_NULL_TRUE));
    assertEveryMode(
        "MATCH (n:strings) WHERE n.value CONTAINS $needle RETURN count(*)",
        QueryParameters.empty().withString("needle", ""),
        List.of(List.of("5007")));
    // A null needle stays null.
    assertEveryMode(
        "MATCH (n:strings) WHERE n.id < 8 RETURN n.id, n.value CONTAINS $needle ORDER BY n.id",
        QueryParameters.empty().withNull("needle"),
        edges(Arrays.asList(null, null, null, null, null, null, null, null)));
    // A column needle: every value contains itself, the empty value included; the empty
    // haystack contains only the empty needle.
    assertEveryMode(
        "MATCH (n:strings) WHERE n.id < 8 RETURN n.id, n.value CONTAINS n.value ORDER BY n.id",
        QueryParameters.empty(),
        edges(NON_NULL_TRUE));
    assertEveryMode(
        "MATCH (n:strings) WHERE n.id < 8 RETURN n.id, '' CONTAINS n.value ORDER BY n.id",
        QueryParameters.empty(),
        edges(Arrays.asList("true", "false", "false", "false", "false", "false", "false", null)));
    assertEveryMode(
        "MATCH (n:strings) WHERE n.value CONTAINS n.value RETURN count(*)",
        QueryParameters.empty(),
        List.of(List.of("5007")));
  }

  @Test
  void foldedEmptyNeedlesAndColumnNames() {
    assertEveryMode(
        "RETURN 'abc' CONTAINS '', '' CONTAINS '', NULL CONTAINS '', 'é' CONTAINS ''",
        QueryParameters.empty(),
        List.of(Arrays.asList("true", "true", null, "true")));
    try (Database database = open(CodegenOptions.Mode.INTERPRETED, 1)) {
      // The bind-time decision keeps native's column name of the call.
      assertEquals(
          List.of("n.id", "CONTAINS(n.value,)", "c"),
          run(
                  database,
                  "MATCH (n:strings) WHERE n.id = 0 RETURN n.id, n.value CONTAINS '',"
                      + " n.value CONTAINS '' AS c",
                  QueryParameters.empty())
              .names());
    }
  }
}
