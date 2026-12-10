package io.github.semyonsinchenko.ladybug4j.main.planner;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Change 153: {@code UNWIND} end to end through {@link InMemoryQueries}, with the results of
 * native's {@code unwind.test} cases on a small node table, and native's binder errors.
 */
class UnwindQueriesTest {

  private static InMemoryTables tables() {
    TestCatalog catalog =
        new TestCatalog()
            .node(
                "N",
                "id",
                property("id", LogicalTypeId.INT64),
                property("name", LogicalTypeId.STRING));
    return InMemoryTables.builder(catalog)
        .column("N", "id", 0L, 1L, 2L)
        .column("N", "name", "a", "b", "c")
        .build();
  }

  private static List<String> run(InMemoryStorage storage, String query, int threads) {
    PhysicalPlan plan = InMemoryQueries.map(storage, InMemoryStatistics.of(storage), query);
    List<String> rows = new ArrayList<>();
    for (List<Object> row :
        InMemoryQueries.execute(storage, plan, ExecutionOptions.withThreads(threads))) {
      rows.add(row.toString());
    }
    return rows;
  }

  private static void assertRows(InMemoryStorage storage, String query, String... expected) {
    for (int threads : new int[] {1, 3}) {
      List<String> actual = run(storage, query, threads);
      List<String> sortedActual = new ArrayList<>(actual);
      sortedActual.sort(null);
      List<String> sortedExpected = new ArrayList<>(List.of(expected));
      sortedExpected.sort(null);
      assertEquals(sortedExpected, sortedActual, threads + " workers: " + query);
    }
  }

  @Test
  void literalLists() {
    try (InMemoryTables tables = tables()) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      assertRows(storage, "UNWIND [1, 2, 3, 4] AS x RETURN x", "[1]", "[2]", "[3]", "[4]");
      assertRows(storage, "UNWIND [1, 2, 3, 4] AS x RETURN x + 2", "[3]", "[4]", "[5]", "[6]");
      assertRows(storage, "UNWIND ['p', 'q'] AS x RETURN x", "[p]", "[q]");
      assertRows(storage, "UNWIND [[1, 2], [3]] AS x RETURN size(x)", "[2]", "[1]");
      assertRows(
          storage, "UNWIND [1, 2, 3, 4] AS x WITH x AS b WHERE b > 2 RETURN b", "[3]", "[4]");
      assertRows(
          storage,
          "UNWIND [1, 2, 3] AS x UNWIND [5, 6] AS y RETURN x, y",
          "[1, 5]",
          "[1, 6]",
          "[2, 5]",
          "[2, 6]",
          "[3, 5]",
          "[3, 6]");
    }
  }

  /**
   * Native {@code UnwindNull}: a null and an empty list unwind to no row, {@code [NULL]} to one.
   */
  @Test
  void nullAndEmptyLists() {
    try (InMemoryTables tables = tables()) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      assertRows(storage, "UNWIND NULL AS t RETURN t");
      assertRows(storage, "UNWIND [] AS t RETURN t");
      assertRows(storage, "UNWIND [NULL] AS t RETURN t", "[null]");
      assertRows(storage, "UNWIND [] AS t RETURN count(*)", "[0]");
    }
  }

  /** Lists over node properties, which the planner flattens before the unwind. */
  @Test
  void listsOverColumns() {
    try (InMemoryTables tables = tables()) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      assertRows(
          storage,
          "MATCH (a:N) UNWIND [a.id, a.id * 10] AS x RETURN a.name, x",
          "[a, 0]",
          "[a, 0]",
          "[b, 1]",
          "[b, 10]",
          "[c, 2]",
          "[c, 20]");
      assertRows(
          storage,
          "MATCH (a:N) WITH a.name AS n, [a.id, -a.id] AS l UNWIND l AS x RETURN n, x",
          "[a, 0]",
          "[a, 0]",
          "[b, 1]",
          "[b, -1]",
          "[c, 2]",
          "[c, -2]");
      assertRows(
          storage,
          "WITH [1, 1, 2, 2] AS coll UNWIND coll AS x WITH DISTINCT x RETURN x",
          "[1]",
          "[2]");
      assertRows(storage, "UNWIND range(1, 5000) AS i RETURN count(*), sum(i)", "[5000, 12502500]");
    }
  }

  /** Planner scenario "Unwind over a match". */
  @Test
  void theUnwindFlattensItsListsGroupAndOpensANewOne() {
    try (InMemoryTables tables = tables()) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      var plan =
          InMemoryQueries.plan(
              storage, "MATCH (a:N) UNWIND [a.id, a.id * 10] AS x RETURN a.name, x");
      LogicalOperator.Unwind unwind = null;
      for (LogicalOperator operator : plan.operators()) {
        if (operator instanceof LogicalOperator.Unwind found) {
          unwind = found;
        }
      }
      assertNotNull(unwind, plan.explain());
      assertInstanceOf(LogicalOperator.Flatten.class, unwind.child(), plan.explain());
      var schema = unwind.schema();
      var group = schema.group(schema.groupPos(unwind.out()));
      assertFalse(group.flat(), plan.explain());
      assertEquals(List.of(unwind.out()), group.expressions(), plan.explain());
    }
  }

  @Test
  void bindingErrorsUseNativeTexts() {
    try (InMemoryTables tables = tables()) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      String[][] cases = {
        {
          "UNWIND 1 AS a RETURN a", "Binder exception: 1 has data type INT64 but LIST was expected."
        },
        {"MATCH (a:N) UNWIND [1, 2] AS a RETURN a", "Binder exception: Variable a already exists."},
      };
      for (String[] c : cases) {
        RuntimeException failure =
            assertThrows(RuntimeException.class, () -> run(storage, c[0], 1), c[0]);
        assertEquals(c[1], failure.getMessage(), c[0]);
      }
    }
  }
}
