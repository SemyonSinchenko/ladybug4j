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
 * Recursive relationships inside {@code OPTIONAL MATCH} legs and {@code EXISTS}/{@code COUNT}
 * subqueries, in every execution tier with one and four workers, over the chain 1 -> 2 -> 3 -> 4
 * and an isolated node 5.
 */
@Timeout(300)
class OptionalRecursiveQueryTest {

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
  void anOptionalLegExtendsRecursively() {
    check(
        "MATCH (a:P) OPTIONAL MATCH (a)-[:K*1..2]->(b:P) RETURN a.id, b.id",
        List.of(
            row(1L, 2L),
            row(1L, 3L),
            row(2L, 3L),
            row(2L, 4L),
            row(3L, 4L),
            row(4L, null),
            row(5L, null)));
  }

  @Test
  void aZeroLengthOptionalLegFiltersItsEndNode() {
    check(
        "MATCH (a:P) OPTIONAL MATCH (a)-[:K*0..2]->(b:P) WHERE b.id > 2 RETURN a.id, count(b)",
        List.of(row(1L, 1L), row(2L, 2L), row(3L, 2L), row(4L, 1L), row(5L, 1L)));
  }

  @Test
  void aRecursiveStepAfterAFixedStepInAnOptionalLeg() {
    check(
        "MATCH (a:P) OPTIONAL MATCH (a)<-[:K]-(m:P)-[:K*0..2]->(post:P) WHERE post.id > 3"
            + " WITH a, count(m) AS c RETURN c, count(a)",
        List.of(row(0L, 3L), row(1L, 2L)));
  }

  @Test
  void subqueriesExtendRecursively() {
    check(
        "MATCH (a:P) WHERE EXISTS { MATCH (a)-[:K*2..2]->(:P) } RETURN a.id",
        List.of(row(1L), row(2L)));
    check(
        "MATCH (a:P) RETURN a.id, COUNT { MATCH (a)-[:K*1..3]->(b:P) }",
        List.of(row(1L, 3L), row(2L, 2L), row(3L, 1L), row(4L, 0L), row(5L, 0L)));
  }

  /** As native: an unmatched named recursive relationship is null. */
  @Test
  void anUnmatchedRecursiveRelationshipIsNull() {
    check(
        "MATCH (a:P) OPTIONAL MATCH (a)-[e:K*1..2]->(b:P)"
            + " RETURN a.id, length(e), size(rels(e)), e IS NULL",
        List.of(
            row(1L, 1L, 1L, false),
            row(1L, 2L, 2L, false),
            row(2L, 1L, 1L, false),
            row(2L, 2L, 2L, false),
            row(3L, 1L, 1L, false),
            row(4L, null, null, true),
            row(5L, null, null, true)));
  }

  /**
   * An unmatched named path is null, its length too, whether the leg is recursive or fixed; native
   * returns a partial path (and the fixed pattern's length) instead.
   */
  @Test
  void anUnmatchedNamedPathIsNull() {
    check(
        "MATCH (a:P) OPTIONAL MATCH p = (a)-[:K*1..2]->(b:P)"
            + " RETURN a.id, length(p), p IS NULL, size(nodes(p))",
        List.of(
            row(1L, 1L, false, 2L),
            row(1L, 2L, false, 3L),
            row(2L, 1L, false, 2L),
            row(2L, 2L, false, 3L),
            row(3L, 1L, false, 2L),
            row(4L, null, true, null),
            row(5L, null, true, null)));
    check(
        "MATCH (a:P) OPTIONAL MATCH p = (a)-[:K]->(b:P)"
            + " RETURN a.id, length(p), p IS NULL, size(nodes(p))",
        List.of(
            row(1L, 1L, false, 2L),
            row(2L, 1L, false, 2L),
            row(3L, 1L, false, 2L),
            row(4L, null, true, null),
            row(5L, null, true, null)));
    check(
        "OPTIONAL MATCH p = (s:P {id: 1})-[:K* SHORTEST 1..3]->(d:P {id: 5})"
            + " RETURN CASE WHEN p IS NULL THEN -1 ELSE length(p) END",
        List.of(row(-1L)));
    check(
        "OPTIONAL MATCH p = (s:P {id: 1})-[:K* SHORTEST 1..3]->(d:P {id: 4})"
            + " RETURN CASE WHEN p IS NULL THEN -1 ELSE length(p) END",
        List.of(row(3L)));
  }

  @Test
  void aNamedPathInASubquery() {
    check(
        "MATCH (a:P) WHERE EXISTS { MATCH p = (a)-[:K*2..2]->(:P) } RETURN a.id",
        List.of(row(1L), row(2L)));
  }

  @Test
  void pathsAndRecursiveRelationshipsAreCarriedThroughWith() {
    check(
        "MATCH p = (a:P)-[:K*1..2]->(b:P) WITH p, a WHERE a.id < 3"
            + " RETURN a.id, length(p), size(nodes(p))",
        List.of(row(1L, 1L, 2L), row(1L, 2L, 3L), row(2L, 1L, 2L), row(2L, 2L, 3L)));
    check(
        "MATCH (a:P)-[e:K*1..2]->(b:P) WITH a, e RETURN a.id, length(e)",
        List.of(row(1L, 1L), row(1L, 2L), row(2L, 1L), row(2L, 2L), row(3L, 1L)));
    check(
        "MATCH p = (a:P)-[:K*1..2]->(b:P) WITH p, length(p) AS l RETURN l, count(*)",
        List.of(row(1L, 3L), row(2L, 2L)));
    check(
        "MATCH (a:P) OPTIONAL MATCH p = (a)-[:K*1..2]->(b:P) WITH a, p RETURN a.id, length(p)",
        List.of(
            row(1L, 1L),
            row(1L, 2L),
            row(2L, 1L),
            row(2L, 2L),
            row(3L, 1L),
            row(4L, null),
            row(5L, null)));
    // FinBench tcr1's shape: rising weights along a trail, then the distance per end node.
    check(
        "MATCH p = (a:P {id: 1})-[:K* TRAIL 1..3]->(o:P)"
            + " WITH p, o, properties(rels(p), 'w') AS ws"
            + " WHERE all(i IN range(1, size(ws) - 1) WHERE ws[i] < ws[i + 1])"
            + " WITH DISTINCT o, length(p) AS d RETURN o.id, d",
        List.of(row(2L, 1L), row(3L, 2L), row(4L, 3L)));
  }
}
