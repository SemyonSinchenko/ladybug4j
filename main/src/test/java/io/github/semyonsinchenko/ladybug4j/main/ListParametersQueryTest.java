package io.github.semyonsinchenko.ladybug4j.main;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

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
 * List query parameters (change 156.3) end to end: native's typing of a list parameter (captured
 * from the native library through {@code lbug_value_create_list}), {@code UNWIND $p}, {@code x IN
 * $p} and list functions over a parameter, in every codegen mode with 1 and 4 workers, and the
 * rebinding of a statement whose list parameter changes its element type.
 */
@Timeout(600)
class ListParametersQueryTest {

  private static final List<CodegenOptions.Mode> MODES =
      List.of(
          CodegenOptions.Mode.INTERPRETED, CodegenOptions.Mode.EAGER, CodegenOptions.Mode.ADAPTIVE);

  private static final int ROWS = 3000;

  /** {@code items(id INT64, name STRING)} with {@code ROWS} rows named {@code n<id>}. */
  private static final InMemoryStorage STORAGE = storage();

  private static final PlannerStatistics STATISTICS = InMemoryStatistics.of(STORAGE);

  private static InMemoryStorage storage() {
    CatalogSnapshot catalog =
        new TestCatalog()
            .node(
                "items",
                "id",
                property("id", LogicalTypeId.INT64),
                property("name", LogicalTypeId.STRING))
            .build();
    Object[] ids = new Object[ROWS];
    Object[] names = new Object[ROWS];
    for (int i = 0; i < ROWS; i++) {
      ids[i] = (long) i;
      names[i] = "n" + i;
    }
    return InMemoryStorage.of(
        InMemoryTables.builder(catalog)
            .column("items", "id", ids)
            .column("items", "name", names)
            .build());
  }

  private static List<List<String>> run(
      String query, QueryParameters parameters, CodegenOptions.Mode mode, int threads) {
    List<InMemoryQueries.Outcome> runs =
        InMemoryQueries.executeRepeatedly(
            STORAGE,
            STATISTICS,
            query,
            parameters.toParameterValues(),
            ExecutionOptions.withThreads(threads),
            CodegenOptions.defaults()
                .withMode(mode)
                .withAdaptiveTimeBudget(java.time.Duration.ZERO),
            2);
    List<List<String>> first = text(runs.getFirst().rows());
    assertEquals(first, text(runs.getLast().rows()), query + " " + mode + " second run");
    return first;
  }

  private static List<List<String>> once(String query, QueryParameters parameters) {
    return run(query, parameters, CodegenOptions.Mode.INTERPRETED, 1);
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

  private static void assertEveryMode(
      String query, QueryParameters parameters, List<List<String>> expected) {
    for (CodegenOptions.Mode mode : MODES) {
      for (int threads : new int[] {1, 4}) {
        assertEquals(expected, run(query, parameters, mode, threads), query + " " + mode);
      }
    }
  }

  private static QueryParameters list(Object... values) {
    return QueryParameters.empty().withList("p", Arrays.asList(values));
  }

  private static List<List<String>> rows(String... values) {
    List<List<String>> out = new ArrayList<>();
    for (String value : values) {
      out.add(Arrays.asList(value));
    }
    return out;
  }

  @Test
  void listsAreTypedAsNativeTypesThem() {
    assertEquals(rows("[1, 2, 3]"), once("RETURN $p", list(1L, 2L, 3L)));
    // The test reader decodes nested 8-byte values as INT64, so DOUBLE lists compare elements.
    assertEquals(
        List.of(Arrays.asList("true", "true")),
        once("RETURN $p[1] = 1.0, $p[2] = 2.5", list(1L, 2.5)));
    assertEquals(rows("[2.500000, a]"), once("RETURN $p", list(2.5, "a")));
    assertEquals(rows("[True, a]"), once("RETURN $p", list(true, "a")));
    assertEquals(rows("[[1, a], [b]]"), once("RETURN $p", list(List.of(1L, "a"), List.of("b"))));
    assertEquals(
        List.of(Arrays.asList("true", "true")),
        once("RETURN $p[1][1] = 1.0, $p[2][1] = 2.5", list(List.of(1L), List.of(2.5))));
    assertEquals(rows("[[1], []]"), once("RETURN $p", list(List.of(1L), List.of())));
    assertEquals(rows("[null, 1]"), once("RETURN $p", list(null, 1L)));
    assertEquals(rows("[]"), once("RETURN $p", list()));
    IllegalArgumentException mixed =
        assertThrows(IllegalArgumentException.class, () -> list(1L, true));
    assertEquals(
        "Runtime exception: Cannot convert Python object to Lbug value : INT64  is incompatible"
            + " with BOOL",
        mixed.getMessage());
    assertThrows(
        IllegalArgumentException.class, () -> list(List.of(1L), List.of("a")), "nested join");
  }

  @Test
  void unwindAndMembershipOverAParameter() {
    List<List<String>> unwound = new ArrayList<>();
    Object[] values = new Object[ROWS];
    for (int i = 0; i < ROWS; i++) {
      values[i] = i % 5 == 0 ? null : (long) i;
      unwound.add(Arrays.asList(Long.toString(i), i % 5 == 0 ? null : Long.toString(i)));
    }
    assertEveryMode(
        "UNWIND range(0, " + (ROWS - 1) + ") AS i WITH i UNWIND [$p[i + 1]] AS x RETURN i, x",
        list(values),
        unwound);
    assertEveryMode("UNWIND $p AS x RETURN x", list(), List.of());
    assertEveryMode(
        "MATCH (n:items) WHERE n.id IN $p RETURN n.id, n.name ORDER BY n.id",
        list(7L, 2999L, 4000L, 2L),
        List.of(
            Arrays.asList("2", "n2"), Arrays.asList("7", "n7"), Arrays.asList("2999", "n2999")));
    assertEveryMode(
        "MATCH (n:items) WHERE n.name IN $p RETURN count(*)",
        QueryParameters.empty().withList("p", List.of("n1", "n2", "x")),
        rows("2"));
    assertEveryMode(
        "RETURN size($p), list_concat($p, [9]), $p[2]",
        list(1L, 2L),
        List.of(Arrays.asList("2", "[1, 2, 9]", "2")));
  }

  @Test
  void aChangedElementTypeRebinds() {
    assertEquals(rows("2"), once("UNWIND $p AS x RETURN count(x)", list(1L, 2L)));
    assertEquals(rows("2"), once("UNWIND $p AS x RETURN count(x)", list("a", "b")));
    assertEquals(rows("a"), once("UNWIND $p AS x RETURN x", list("a")));
  }
}
