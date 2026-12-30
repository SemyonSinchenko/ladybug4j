package io.github.semyonsinchenko.ladybug4j.main;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Query parts that fold to constants, from upstream LadybugDB issues #889, #1988, #2048, #1660 and
 * #669, beyond native {@code v0.22.1}, which fails or runs them in full. Graph: {@code A} nodes 0,
 * 1, 2 with {@code x} 5, null, 7, and {@code E} edges 0->1 and 1->2. Expected rows are counted by
 * hand; every mode and worker count must agree.
 */
@Timeout(600)
class ConstantQueryPartsQueryTest {

  private static final List<CodegenOptions.Mode> MODES =
      List.of(
          CodegenOptions.Mode.INTERPRETED, CodegenOptions.Mode.EAGER, CodegenOptions.Mode.ADAPTIVE);

  private static final InMemoryStorage STORAGE = storage();
  private static final PlannerStatistics STATISTICS = InMemoryStatistics.of(STORAGE);

  private static InMemoryStorage storage() {
    CatalogSnapshot catalog =
        new TestCatalog()
            .node(
                "A", "id", property("id", LogicalTypeId.INT64), property("x", LogicalTypeId.INT64))
            .rel("E", "A", "A")
            .build();
    InMemoryTables.Builder builder = InMemoryTables.builder(catalog);
    builder.column("A", "id", 0L, 1L, 2L).column("A", "x", 5L, null, 7L);
    builder.edge("E", 0, 1);
    builder.edge("E", 1, 2);
    return InMemoryStorage.of(builder.build());
  }

  private static void assertRows(String query, QueryParameters parameters, List<String> expected) {
    for (CodegenOptions.Mode mode : MODES) {
      for (int threads : new int[] {1, 4}) {
        // Twice over one statement, so the adaptive mode also runs its compiled stage.
        List<InMemoryQueries.Outcome> runs =
            InMemoryQueries.executeRepeatedly(
                STORAGE,
                STATISTICS,
                query,
                parameters.toParameterValues(),
                ExecutionOptions.withThreads(threads),
                CodegenOptions.defaults().withMode(mode).withAdaptiveTimeBudget(Duration.ZERO),
                2);
        for (int run = 0; run < runs.size(); run++) {
          List<String> rows = new ArrayList<>();
          for (List<Object> row : runs.get(run).rows()) {
            rows.add(row.toString());
          }
          rows.sort(null);
          assertEquals(expected, rows, query + " " + mode + " threads " + threads + " run " + run);
        }
      }
    }
  }

  private static void assertRows(String query, List<String> expected) {
    assertRows(query, QueryParameters.empty(), expected);
  }

  private static String explain(String query) {
    return InMemoryQueries.map(STORAGE, STATISTICS, query).explain();
  }

  @Test
  void aWithPredicateThatFoldsFalseReplacesItsPartsWithAnEmptyResult() {
    assertRows("WITH 1 AS gate WHERE gate >= 2 RETURN gate", List.of());
    assertRows("WITH 1 AS gate WHERE gate >= 1 RETURN gate", List.of("[1]"));
    assertRows("WITH 1 AS gate WHERE gate >= 2 RETURN count(*) AS c", List.of("[0]"));
    assertRows("MATCH (a:A) WITH a WHERE 1 > 2 RETURN a.id", List.of());
    // A later part over a node the empty parts carried still plans and returns no row.
    assertRows("MATCH (w:A) WITH w WHERE false MATCH (w)-[:E]->(b:A) RETURN b.id", List.of());
    assertRows("MATCH (w:A) WHERE false WITH w MATCH (w)-[:E]->(b:A) RETURN b.id", List.of());
    String explain = explain("MATCH (a:A) WITH a WHERE 1 > 2 RETURN a.id");
    assertTrue(explain.contains("EMPTY_RESULT"), explain);
    assertFalse(explain.contains("SCAN_NODE_TABLE"), explain);
  }

  @Test
  void aDistinctOverConstantsOnlyReturnsOneRowOverANonEmptyInput() {
    assertRows("MATCH (a:A) WITH DISTINCT 1 AS v WITH count(v) AS c RETURN c", List.of("[1]"));
    assertRows("MATCH (a:A) WITH DISTINCT 1 AS v RETURN v", List.of("[1]"));
    assertRows("UNWIND [1, 2, 2] AS x WITH DISTINCT 1 AS v RETURN count(v) AS c", List.of("[1]"));
    assertRows(
        "MATCH (a:A) WHERE a.id > 10 WITH DISTINCT 1 AS v RETURN count(v) AS c", List.of("[0]"));
    assertRows("MATCH (a:A) WITH DISTINCT a.id AS i, 1 AS v RETURN count(v) AS c", List.of("[3]"));
  }

  @Test
  void aLimitOfZeroRunsNothingBelowIt() {
    for (String query :
        List.of(
            "RETURN 1 AS v LIMIT 0",
            "MATCH (w:A) RETURN w.id LIMIT 0",
            "MATCH (w:A) RETURN w.id ORDER BY w.id LIMIT 0",
            "MATCH (w:A) RETURN DISTINCT w.x SKIP 1 LIMIT 0",
            "MATCH (w:A) RETURN count(*) AS c LIMIT 0",
            "MATCH (w:A) WHERE EXISTS { MATCH (w)-[:E]->(b:A) } RETURN w.id LIMIT 0",
            "MATCH (w:A)-[:E]->(b:A) WITH w, b WHERE b.x > 0 RETURN w.id LIMIT 0")) {
      assertRows(query, List.of());
      String explain = explain(query);
      assertTrue(explain.contains("EMPTY_RESULT"), query + "\n" + explain);
      assertFalse(explain.contains("SCAN_NODE_TABLE"), query + "\n" + explain);
      assertFalse(explain.contains("LIMIT"), query + "\n" + explain);
    }
    assertRows("MATCH (w:A) WITH w LIMIT 0 RETURN count(*) AS c", List.of("[0]"));
    assertRows("MATCH (w:A) WITH w LIMIT 0 MATCH (w)-[:E]->(b:A) RETURN b.id", List.of());
    assertRows(
        "MATCH (w:A) RETURN w.id LIMIT $n", QueryParameters.empty().withInt64("n", 0), List.of());
    assertRows(
        "MATCH (w:A) RETURN w.id LIMIT $n",
        QueryParameters.empty().withInt64("n", 2),
        List.of("[0]", "[1]"));
  }

  @Test
  void anOperandTheSimplificationDropsIsNotEvaluated() {
    assertRows("RETURN CASE WHEN true OR 1 / 0 > 0 THEN 1 ELSE 2 END AS v", List.of("[1]"));
    assertRows("RETURN true OR 1 / 0 > 0 AS v", List.of("[true]"));
    assertRows("RETURN false AND 1 / 0 > 0 AS v", List.of("[false]"));
    assertRows("MATCH (a:A) WHERE false AND 1 / 0 > 0 RETURN a.id", List.of());
  }

  @Test
  void aNullTestOrItsComplementIsTrueForEveryRow() {
    String query = "MATCH (a:A) WHERE a.x IS NULL OR a.x IS NOT NULL RETURN a.id";
    assertRows(query, List.of("[0]", "[1]", "[2]"));
    assertRows(
        "MATCH (a:A) RETURN a.id, a.x IS NULL OR a.x IS NOT NULL AS v",
        List.of("[0, true]", "[1, true]", "[2, true]"));
    String explain = explain(query);
    assertFalse(explain.contains("FILTER"), explain);
    assertFalse(explain.contains("predicates="), explain);
  }
}
