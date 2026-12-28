package io.github.semyonsinchenko.ladybug4j.main;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Paths read only in parts (lengths, null tests, {@code properties(rels(p), 'x')}, {@code
 * properties(nodes(p), 'x')}, element IDs) return what reading the whole value returns, in every
 * execution tier with one and four workers, over the chain 1 -> 2 -> 3 -> 4 and an isolated node 5.
 */
@Timeout(300)
class PathPartReadsQueryTest {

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
                "P",
                "id",
                property("id", LogicalTypeId.INT64),
                property("name", LogicalTypeId.STRING))
            .rel("K", "P", "P", property("w", LogicalTypeId.INT64))
            .build();
    return InMemoryTables.builder(catalog)
        .column("P", "id", 1L, 2L, 3L, 4L, 5L)
        .column("P", "name", "ann", "bob", "cid", "dan", "eve")
        .edge("K", 0, 1, 10L)
        .edge("K", 1, 2, 20L)
        .edge("K", 2, 3, 30L)
        .build();
  }

  private static List<List<Object>> rows(String cypher, CodegenOptions.Mode mode, int threads) {
    List<List<Object>> rows = new ArrayList<>();
    for (List<Object> row :
        InMemoryQueries.execute(
                STORAGE,
                InMemoryStatistics.of(STORAGE),
                cypher,
                ExecutionOptions.withThreads(threads),
                CodegenOptions.defaults().withMode(mode).withAdaptiveTimeBudget(Duration.ZERO))
            .rows()) {
      List<Object> sorted = new ArrayList<>();
      for (Object value : row) {
        if (value instanceof List<?> list) {
          List<Object> elements = new ArrayList<>(list);
          elements.sort(Comparator.comparing(String::valueOf));
          sorted.add(elements);
        } else {
          sorted.add(value);
        }
      }
      rows.add(sorted);
    }
    rows.sort(Comparator.comparing(String::valueOf));
    return rows;
  }

  private static void check(String cypher, List<List<Object>> expected) {
    for (CodegenOptions.Mode mode : CodegenOptions.Mode.values()) {
      for (int threads : new int[] {1, 4}) {
        assertEquals(expected, rows(cypher, mode, threads), cypher + " " + mode + " x" + threads);
      }
    }
  }

  private static List<Object> row(Object... values) {
    return new ArrayList<>(Arrays.asList(values));
  }

  @Test
  void partsOfARecursivePath() {
    check(
        "MATCH p = (a:P)-[:K*1..2]->(b:P) WHERE a.id <= 2 RETURN a.id, b.id,"
            + " properties(rels(p), 'w'), properties(nodes(p), 'name'), length(p)",
        List.of(
            row(1L, 2L, List.of(10L), List.of("ann", "bob"), 1L),
            row(1L, 3L, List.of(10L, 20L), List.of("ann", "bob", "cid"), 2L),
            row(2L, 3L, List.of(20L), List.of("bob", "cid"), 1L),
            row(2L, 4L, List.of(20L, 30L), List.of("bob", "cid", "dan"), 2L)));
  }

  @Test
  void partsOfACarriedPath() {
    check(
        "MATCH p = (a:P)-[:K*1..3]->(b:P) WITH p, a, properties(rels(p), 'w') AS ws"
            + " WHERE a.id = 1 AND all(i IN range(1, size(ws) - 1) WHERE ws[i] < ws[i + 1])"
            + " RETURN length(p), ws, properties(nodes(p), 'id'), id(nodes(p)[1]) IS NOT NULL",
        List.of(
            row(1L, List.of(10L), List.of(1L, 2L), true),
            row(2L, List.of(10L, 20L), List.of(1L, 2L, 3L), true),
            row(3L, List.of(10L, 20L, 30L), List.of(1L, 2L, 3L, 4L), true)));
  }

  @Test
  void aRecursivePredicateFiltersTheReadRelationships() {
    check(
        "MATCH p = (a:P)-[:K*1..3 (r, _ | WHERE r.w > 10)]->(b:P)"
            + " RETURN a.id, properties(rels(p), 'w')",
        List.of(row(2L, List.of(20L, 30L)), row(2L, List.of(20L)), row(3L, List.of(30L))));
  }

  @Test
  void partsOfAnUndirectedPath() {
    check(
        "MATCH p = (a:P {id: 2})-[:K*1..1]-(b:P)"
            + " RETURN b.id, properties(rels(p), 'w'), properties(nodes(p), 'name')",
        List.of(
            row(1L, List.of(10L), List.of("ann", "bob")),
            row(3L, List.of(20L), List.of("bob", "cid"))));
  }

  @Test
  void partsOfAnOptionalFixedPath() {
    check(
        "MATCH (a:P) OPTIONAL MATCH p = (a)-[:K]->(b:P)"
            + " RETURN a.id, p IS NULL, properties(nodes(p), 'name'), properties(rels(p), 'w')",
        List.of(
            row(1L, false, List.of("ann", "bob"), List.of(10L)),
            row(2L, false, List.of("bob", "cid"), List.of(20L)),
            row(3L, false, List.of("cid", "dan"), List.of(30L)),
            row(4L, true, null, null),
            row(5L, true, null, null)));
  }

  @Test
  void partsAgreeWithAWholeRead() {
    List<List<Object>> expected = List.of(row(List.of("ann", "bob", "cid"), 3L));
    check(
        "MATCH p = (a:P {id: 1})-[:K*2..2]->(b:P)"
            + " RETURN properties(nodes(p), 'name'), size(nodes(p))",
        expected);
    check(
        "MATCH p = (a:P {id: 1})-[:K*2..2]->(b:P)"
            + " RETURN list_transform(nodes(p), x -> x.name), size(nodes(p))",
        expected);
  }
}
