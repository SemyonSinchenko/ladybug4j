package io.github.semyonsinchenko.ladybug4j.main;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;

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
 * Three-valued list membership and quantifiers over lists built per row, beyond native {@code
 * v0.22.1} (upstream #1816, #1217, #1769), which counts a null element or body as a non-match. Node
 * table {@code A}: ids 0 to 3 with {@code x} 5, null, 7, 1 and {@code y} 5, 1, null, 2. Expected
 * rows are worked out by hand; every mode and worker count must agree.
 */
@Timeout(600)
class ListMembershipNullsQueryTest {

  private static final List<CodegenOptions.Mode> MODES =
      List.of(
          CodegenOptions.Mode.INTERPRETED, CodegenOptions.Mode.EAGER, CodegenOptions.Mode.ADAPTIVE);

  private static final InMemoryStorage STORAGE = storage();
  private static final PlannerStatistics STATISTICS = InMemoryStatistics.of(STORAGE);

  private static InMemoryStorage storage() {
    CatalogSnapshot catalog =
        new TestCatalog()
            .node(
                "A",
                "id",
                property("id", LogicalTypeId.INT64),
                property("x", LogicalTypeId.INT64),
                property("y", LogicalTypeId.INT64))
            .build();
    InMemoryTables.Builder builder = InMemoryTables.builder(catalog);
    builder
        .column("A", "id", 0L, 1L, 2L, 3L)
        .column("A", "x", 5L, null, 7L, 1L)
        .column("A", "y", 5L, 1L, null, 2L);
    return InMemoryStorage.of(builder.build());
  }

  private static void assertRows(String query, List<String> expected) {
    for (CodegenOptions.Mode mode : MODES) {
      for (int threads : new int[] {1, 4}) {
        // Twice over one statement, so the adaptive mode also runs its compiled stage.
        List<InMemoryQueries.Outcome> runs =
            InMemoryQueries.executeRepeatedly(
                STORAGE,
                STATISTICS,
                query,
                QueryParameters.empty().toParameterValues(),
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

  @Test
  void aMissOverANullElementIsNull() {
    assertRows(
        "RETURN 0 IN [1, NULL], 0 IN [NULL], '' IN ['a', NULL], false IN [true, NULL],"
            + " 1 IN [1, NULL], 0 IN [1, 2], NULL IN [1], 0 IN []",
        List.of("[null, null, null, null, true, false, null, false]"));
    assertRows(
        "MATCH (a:A) RETURN a.id, 5 IN [a.x, 3], a.y IN [a.x, 1], list_contains([a.x, 2], a.y)",
        List.of(
            "[0, true, true, true]",
            "[1, null, true, null]",
            "[2, false, null, null]",
            "[3, false, false, true]"));
  }

  @Test
  void aNegatedOrFilteredUnknownMembershipKeepsNoRow() {
    assertRows(
        "MATCH (a:A) RETURN a.id, NOT (2 IN [a.x, 3])",
        List.of("[0, true]", "[1, null]", "[2, true]", "[3, true]"));
    assertRows("MATCH (a:A) WHERE NOT (9 IN [a.x, 3]) RETURN a.id", List.of("[0]", "[2]", "[3]"));
    assertRows("MATCH (a:A) WHERE 1 IN [a.x, a.y] RETURN a.id", List.of("[1]", "[3]"));
  }

  @Test
  void quantifiersOverANullBodyAreNullUnlessTheOtherBodiesDecide() {
    assertRows(
        "MATCH (a:A) RETURN a.id, none(v IN [a.x, a.y] WHERE v = 1),"
            + " all(v IN [a.x, a.y] WHERE v > 2), any(v IN [a.x, a.y] WHERE v > 6),"
            + " single(v IN [a.x, a.y] WHERE v >= 5)",
        List.of(
            "[0, true, true, false, false]",
            "[1, false, false, null, null]",
            "[2, null, null, true, null]",
            "[3, false, false, false, false]"));
    assertRows(
        "MATCH (a:A) WHERE NOT any(v IN [a.x, a.y] WHERE v > 6) RETURN a.id",
        List.of("[0]", "[3]"));
  }
}
