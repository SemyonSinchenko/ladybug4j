package io.github.semyonsinchenko.ladybug4j.main.planner;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A conjunct of the first {@code MATCH} that reads a variable of an earlier {@code UNWIND} or
 * {@code WITH} is applied above the join with the plan before, where that variable is in scope;
 * native v0.22.1 returns the same rows.
 */
@Timeout(300)
class OuterVariablePredicateTest {

  private static final InMemoryTables TABLES = tables();

  private static final InMemoryStorage STORAGE = InMemoryStorage.of(TABLES);

  @AfterAll
  static void close() {
    TABLES.close();
  }

  private static InMemoryTables tables() {
    CatalogSnapshot catalog =
        new TestCatalog()
            .node(
                "Person",
                "id",
                property("id", LogicalTypeId.INT64),
                property("name", LogicalTypeId.STRING))
            .rel("KNOWS", "Person", "Person")
            .build();
    return InMemoryTables.builder(catalog)
        .column("Person", "id", 1L, 933L, 7L)
        .column("Person", "name", "a", "b", "c")
        .edge("KNOWS", 1, 0)
        .edge("KNOWS", 1, 2)
        .build();
  }

  private static List<List<Object>> rows(String cypher, CodegenOptions.Mode mode, int threads) {
    List<List<Object>> rows =
        new ArrayList<>(
            InMemoryQueries.execute(
                    STORAGE,
                    InMemoryStatistics.of(STORAGE),
                    cypher,
                    ExecutionOptions.withThreads(threads),
                    CodegenOptions.defaults().withMode(mode).withAdaptiveTimeBudget(Duration.ZERO))
                .rows());
    rows.sort(Comparator.comparing(r -> String.valueOf(r)));
    return rows;
  }

  private static void check(String cypher, List<List<Object>> expected) {
    for (CodegenOptions.Mode mode : CodegenOptions.Mode.values()) {
      for (int threads : new int[] {1, 4}) {
        assertEquals(expected, rows(cypher, mode, threads), cypher + " " + mode + " x" + threads);
      }
    }
  }

  @Test
  void anUnwindVariable() {
    check(
        "UNWIND [933, 2, 7] AS x MATCH (r:Person) WHERE r.id = x RETURN x, r.name",
        List.of(List.of(7L, "c"), List.of(933L, "b")));
  }

  @Test
  void aWithAliasOfAnUnwindVariable() {
    // SNB Interactive ic14 shape: the alias of a list element filters the scan.
    check(
        "UNWIND [[933, 5], [5, 933]] AS pair WITH pair[1] AS x MATCH (r:Person) WHERE r.id = x"
            + " RETURN x",
        List.of(List.of(933L)));
    check(
        "UNWIND [[933, 1]] AS pair WITH pair AS p2 MATCH (r:Person) WHERE r.id = p2[2] RETURN"
            + " r.name",
        List.of(List.of("a")));
  }

  @Test
  void twoNodePatternsEachFilteredByAnAlias() {
    check(
        "UNWIND [[933, 7], [7, 1]] AS pair WITH pair[1] AS a, pair[2] AS b"
            + " MATCH (r:Person), (s:Person) WHERE r.id = a AND s.id = b RETURN r.name, s.name",
        List.of(List.of("b", "c"), List.of("c", "a")));
    check(
        "WITH [933, 7] AS ids UNWIND [[ids[1], ids[2]]] AS pair"
            + " WITH ids, pair[1] AS a, pair[2] AS b"
            + " MATCH (r:Person), (s:Person) WHERE r.id = a AND s.id = b RETURN r.name, s.name",
        List.of(List.of("b", "c")));
  }

  @Test
  void aConjunctOfOnlyPatternVariablesStillFiltersTheScan() {
    check(
        "UNWIND [1, 2] AS x MATCH (r:Person) WHERE r.id > 5 AND r.id < x * 500 RETURN x, r.id",
        List.of(List.of(1L, 7L), List.of(2L, 7L), List.of(2L, 933L)));
  }

  @Test
  void aPropertyMapOverAnUnwindVariableBeforeAnOptionalMatch() {
    // SNB BI bi8 shape: the node's property map reads the UNWIND variable.
    check(
        "UNWIND [933, 7] AS x MATCH (r:Person {id: x}) OPTIONAL MATCH (r)-[:KNOWS]->(f:Person)"
            + " RETURN r.name, count(f)",
        List.of(List.of("b", 2L), List.of("c", 0L)));
  }
}
