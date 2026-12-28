package io.github.semyonsinchenko.ladybug4j.main.planner;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
 * An equality between properties of two disconnected patterns, or between a property and a carried
 * value, joins them by value instead of a cross product with a filter; null keys never match, and
 * other conjuncts stay filters above.
 */
@Timeout(300)
class InnerValueJoinTest {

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
                property("x", LogicalTypeId.INT64),
                property("s", LogicalTypeId.STRING),
                property("d", LogicalTypeId.DOUBLE))
            .node(
                "Q",
                "id",
                property("id", LogicalTypeId.INT64),
                property("x", LogicalTypeId.INT64),
                property("s", LogicalTypeId.STRING),
                property("d", LogicalTypeId.DOUBLE))
            .build();
    return InMemoryTables.builder(catalog)
        .column("P", "id", 1L, 2L, 3L, 4L)
        .column("P", "x", 10L, 20L, null, 10L)
        .column("P", "s", "a", null, "c", "a")
        .column("P", "d", 0.0, 1.0, 2.0, 3.0)
        .column("Q", "id", 11L, 12L, 13L)
        .column("Q", "x", 10L, null, 30L)
        .column("Q", "s", "a", "c", null)
        .column("Q", "d", -0.0, 1.0, 5.0)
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

  private static String explain(String cypher) {
    return InMemoryQueries.map(STORAGE, InMemoryStatistics.of(STORAGE), cypher).explain();
  }

  @Test
  void anIntegerPropertyEqualityJoinsByValue() {
    String cypher = "MATCH (a:P), (b:Q) WHERE a.x = b.x RETURN a.id, b.id";
    assertTrue(explain(cypher).contains("HASH_JOIN"), explain(cypher));
    assertFalse(explain(cypher).contains("CROSS_PRODUCT"), explain(cypher));
    check(cypher, List.of(List.of(1L, 11L), List.of(4L, 11L)));
  }

  @Test
  void eitherOperandOrderAndAStringKey() {
    check(
        "MATCH (a:P), (b:Q) WHERE b.s = a.s RETURN a.id, b.id",
        List.of(List.of(1L, 11L), List.of(3L, 12L), List.of(4L, 11L)));
  }

  @Test
  void otherConjunctsStayAboveTheJoin() {
    check(
        "MATCH (a:P), (b:Q) WHERE a.x = b.x AND a.id + b.id > 13 AND b.id > 10 RETURN a.id, b.id",
        List.of(List.of(4L, 11L)));
    check(
        "MATCH (a:P), (b:Q) WHERE a.x = b.x AND a.s = b.s RETURN a.id, b.id",
        List.of(List.of(1L, 11L), List.of(4L, 11L)));
  }

  @Test
  void floatingKeysStayAFilter() {
    String cypher = "MATCH (a:P), (b:Q) WHERE a.d = b.d RETURN a.id, b.id";
    assertTrue(explain(cypher).contains("CROSS_PRODUCT"), explain(cypher));
    check(cypher, List.of(List.of(1L, 11L), List.of(2L, 12L)));
  }

  @Test
  void anOptionalMatchKeepsItsFilter() {
    check(
        "MATCH (a:P) OPTIONAL MATCH (b:Q) WHERE a.x = b.x RETURN a.id, b.id",
        List.of(
            List.of(1L, 11L),
            new ArrayList<>(java.util.Arrays.asList(2L, null)),
            new ArrayList<>(java.util.Arrays.asList(3L, null)),
            List.of(4L, 11L)));
  }

  @Test
  void aCarriedValueJoinsByValue() {
    String aggregate = "MATCH (a:P) WITH min(a.x) AS m MATCH (b:Q) WHERE b.x = m RETURN m, b.id";
    assertTrue(explain(aggregate).contains("HASH_JOIN"), explain(aggregate));
    assertFalse(explain(aggregate).contains("CROSS_PRODUCT"), explain(aggregate));
    check(aggregate, List.of(List.of(10L, 11L)));
    String carried = "MATCH (a:P) WITH a.x AS v, a.id AS i MATCH (b:Q {x: v}) RETURN i, b.id";
    assertFalse(explain(carried).contains("CROSS_PRODUCT"), explain(carried));
    check(carried, List.of(List.of(1L, 11L), List.of(4L, 11L)));
  }

  @Test
  void anUncomputedExpressionStaysAFilter() {
    String cypher = "MATCH (a:P), (b:Q) WHERE b.x = a.id * 10 RETURN a.id, b.id";
    assertTrue(explain(cypher).contains("CROSS_PRODUCT"), explain(cypher));
    check(cypher, List.of(List.of(1L, 11L), List.of(3L, 13L)));
  }

  @Test
  void keysOfAnotherBuildGroupStayFilters() {
    // b and c are separate groups of the build side; joining on both would flatten their product.
    String cypher =
        "MATCH (a:P) WITH a.x AS v, a.s AS t MATCH (b:Q), (c:P) WHERE b.x = v AND c.s = t"
            + " RETURN v, b.id, c.id";
    String explain = explain(cypher);
    assertTrue(explain.contains("FILTER predicate=EQUALS"), explain);
    assertFalse(explain.contains("CROSS_PRODUCT build=#0"), explain);
    check(
        cypher,
        List.of(
            List.of(10L, 11L, 1L),
            List.of(10L, 11L, 1L),
            List.of(10L, 11L, 4L),
            List.of(10L, 11L, 4L)));
  }
}
