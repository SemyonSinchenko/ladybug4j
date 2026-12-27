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
 * {@code COLLECT} over nodes, relationships, structs and lists end to end, with the unwind of a
 * collected node list binding a later pattern, in every execution tier with one and four workers.
 * Element order within a list is arrival order, which parallel execution does not fix, so lists are
 * compared sorted by their text.
 */
@Timeout(300)
class CollectNestedQueryTest {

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
                property("name", LogicalTypeId.STRING),
                property("city", LogicalTypeId.STRING))
            .rel("K", "P", "P", property("w", LogicalTypeId.INT64))
            .build();
    return InMemoryTables.builder(catalog)
        .column("P", "id", 1L, 2L, 3L, 4L)
        .column("P", "name", "ann", "a rather long name over twelve", null, "dan")
        .column("P", "city", "x", "x", "y", null)
        .edge("K", 0, 1, 10L)
        .edge("K", 0, 2, 20L)
        .edge("K", 1, 2, 30L)
        .edge("K", 3, 2, 40L)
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
  void collectedNodesUnwindWithTheirProperties() {
    check(
        "MATCH (p:P) WITH p.city AS c, collect(p) AS ps UNWIND ps AS q RETURN c, q.id, q.name",
        List.of(
            row(null, 4L, "dan"),
            row("x", 1L, "ann"),
            row("x", 2L, "a rather long name over twelve"),
            row("y", 3L, null)));
    check(
        "MATCH (p:P) RETURN p.city, size(collect(p))",
        List.of(row(null, 1L), row("x", 2L), row("y", 1L)));
  }

  @Test
  void anUnwoundNodeBindsALaterPattern() {
    check(
        "MATCH (p:P) WHERE p.city = 'x' WITH collect(p) AS ps UNWIND ps AS q"
            + " MATCH (q)-[k:K]->(f:P) RETURN q.id, f.id, k.w",
        List.of(row(1L, 2L, 10L), row(1L, 3L, 20L), row(2L, 3L, 30L)));
  }

  @Test
  void anUnwoundNodeKeysAnAggregateAndMatchesAgainAfterIt() {
    check(
        "MATCH (p:P) WHERE p.city = 'x' WITH collect(p) AS ps UNWIND ps AS z"
            + " OPTIONAL MATCH (z)-[:K]->(a:P) WHERE a IN ps WITH z, count(a) AS c"
            + " OPTIONAL MATCH (z)-[:K]->(b:P) RETURN z.id, label(z), c, count(b)",
        List.of(row(1L, "P", 1L, 2L), row(2L, "P", 0L, 1L)));
  }

  @Test
  void distinctNodesAndRelationships() {
    check(
        "MATCH (p:P)-[:K]->(f:P) WITH collect(DISTINCT f) AS fs UNWIND fs AS x RETURN x.id",
        List.of(row(2L), row(3L)));
    check(
        "MATCH (p:P)-[k:K]->(f:P) WITH f, collect(DISTINCT k) AS ks RETURN f.id, size(ks)",
        List.of(row(2L, 1L), row(3L, 3L)));
  }

  @Test
  void collectedRelationshipsKeepTheirProperties() {
    check(
        "MATCH (p:P)-[k:K]->(f:P) WITH p, collect(k) AS ks UNWIND ks AS r RETURN p.id, r.w",
        List.of(row(1L, 10L), row(1L, 20L), row(2L, 30L), row(4L, 40L)));
  }

  @Test
  void structAndListElements() {
    check(
        "MATCH (p:P) WITH p.city AS c, collect({id: p.id, name: p.name}) AS s"
            + " UNWIND s AS e RETURN c, e.id, e.name",
        List.of(
            row(null, 4L, "dan"),
            row("x", 1L, "ann"),
            row("x", 2L, "a rather long name over twelve"),
            row("y", 3L, null)));
    check(
        "MATCH (p:P) WHERE p.id < 3 RETURN collect([p.id, p.id * 10])",
        List.of(row(List.of(List.of(1L, 10L), List.of(2L, 20L)))));
  }

  @Test
  void membershipInACollectedNodeListComparesInternalIds() {
    check(
        "MATCH (p:P) WHERE p.city = 'x' WITH collect(p) AS ps"
            + " MATCH (a:P)-[:K]->(b:P) WHERE b IN ps RETURN a.id, b.id",
        List.of(row(1L, 2L)));
    check(
        "MATCH (p:P) WHERE p.city = 'x' WITH collect(p) AS ps"
            + " OPTIONAL MATCH (a:P)-[:K]->(b:P) WHERE a IN ps RETURN count(b)",
        List.of(row(3L)));
  }

  @Test
  void aCorrelatedValueListKeysTheOptionalLeg() {
    check(
        "MATCH (p:P) WHERE p.city = 'x' WITH p, collect(p.id) AS ids"
            + " OPTIONAL MATCH (p)-[:K]->(b:P) WHERE b.id IN ids RETURN p.id, b.id",
        List.of(row(1L, null), row(2L, null)));
    check(
        "MATCH (p:P) WHERE p.city = 'x' WITH collect(p.id) AS ids UNWIND ids AS i"
            + " MATCH (a:P) WHERE a.id = i"
            + " OPTIONAL MATCH (a)-[:K]->(b:P) WHERE b.id IN ids RETURN a.id, b.id",
        List.of(row(1L, 2L), row(2L, null)));
  }

  @Test
  void emptyGroupsAreEmptyLists() {
    check("MATCH (p:P) WHERE p.id > 100 RETURN size(collect(p))", List.of(row(0L)));
  }
}
