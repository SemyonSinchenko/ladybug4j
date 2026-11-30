package io.github.semyonsinchenko.ladybug4j.main;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * {@code CONTAINS} with an empty needle over an in-memory copy of the string-kernel shape (change
 * 135.17, D4): true for every non-null haystack, null for a null one, beyond native {@code
 * v0.22.1}, whose captured {@code oracle-contains.jsonl} holds false. The edge rows 0 to 7 are the
 * empty string, ASCII, two- and three-byte UTF-8, a four-byte emoji, a repeated prefix, a 400-byte
 * value and null; the 5000 further rows are distinct non-null values. A constant needle is decided
 * at bind time, a parameter or column needle per row; every mode and worker count must agree.
 */
@Timeout(600)
class EmptyNeedleQueriesTest {

  private static final List<CodegenOptions.Mode> MODES =
      List.of(
          CodegenOptions.Mode.INTERPRETED, CodegenOptions.Mode.EAGER, CodegenOptions.Mode.ADAPTIVE);

  private static final List<String> EDGE_IDS = List.of("0", "1", "2", "3", "4", "5", "6", "7");

  /**
   * Generated rows after the edge rows; with the seven non-null edge rows, 5007 non-null values.
   */
  private static final int GENERATED = 5000;

  /**
   * The table {@code strings(id INT64 PRIMARY KEY, value STRING)}: the edge rows 0 to 7 hold the
   * empty string, ASCII, two-byte Latin, three-byte CJK, a four-byte emoji, a repeated prefix, a
   * 400-byte value and null; rows 8 to 5007 hold distinct values of at least 81 bytes.
   */
  private static final InMemoryStorage STORAGE = strings();

  private static final PlannerStatistics STATISTICS = InMemoryStatistics.of(STORAGE);

  private static InMemoryStorage strings() {
    CatalogSnapshot catalog =
        new TestCatalog()
            .node(
                "strings",
                "id",
                property("id", LogicalTypeId.INT64),
                property("value", LogicalTypeId.STRING))
            .build();
    Object[] ids = new Object[EDGE_IDS.size() + GENERATED];
    Object[] values = new Object[ids.length];
    List<String> edges =
        Arrays.asList(
            "",
            "ascii",
            "caf\u00e9 cr\u00e8me",
            "\u4e2d\u6587\u5b57",
            "\ud83d\ude00 emoji",
            "abababababababac",
            "x".repeat(400),
            null);
    for (int i = 0; i < ids.length; i++) {
      ids[i] = (long) i;
      values[i] =
          i < edges.size() ? edges.get(i) : "generated value %05d ".formatted(i) + "y".repeat(60);
    }
    return InMemoryStorage.of(
        InMemoryTables.builder(catalog)
            .column("strings", "id", ids)
            .column("strings", "value", values)
            .build());
  }

  private static List<List<String>> text(List<List<Object>> rows) {
    List<List<String>> out = new ArrayList<>();
    for (List<Object> row : rows) {
      List<String> values = new ArrayList<>();
      for (Object value : row) {
        values.add(value == null ? null : value.toString());
      }
      out.add(values);
    }
    return out;
  }

  private static List<InMemoryQueries.Outcome> run(
      String query, QueryParameters parameters, CodegenOptions.Mode mode, int threads, int runs) {
    return InMemoryQueries.executeRepeatedly(
        STORAGE,
        STATISTICS,
        query,
        parameters.toParameterValues(),
        ExecutionOptions.withThreads(threads),
        CodegenOptions.defaults().withMode(mode).withAdaptiveTimeBudget(java.time.Duration.ZERO),
        runs);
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
        // Twice over one statement, so the adaptive mode also runs its compiled stage.
        List<InMemoryQueries.Outcome> runs = run(query, parameters, mode, threads, 2);
        for (int run = 0; run < runs.size(); run++) {
          assertEquals(
              expected,
              text(runs.get(run).rows()),
              query + " " + mode + " threads " + threads + " run " + run);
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
    // The bind-time decision keeps native's column name of the call.
    assertEquals(
        List.of("n.id", "CONTAINS(n.value,)", "c"),
        run(
                "MATCH (n:strings) WHERE n.id = 0 RETURN n.id, n.value CONTAINS '',"
                    + " n.value CONTAINS '' AS c",
                QueryParameters.empty(),
                CodegenOptions.Mode.INTERPRETED,
                1,
                1)
            .getFirst()
            .plan()
            .columnNames());
  }
}
