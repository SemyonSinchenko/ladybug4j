package io.github.semyonsinchenko.ladybug4j.main.planner;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.QueryPrimaryKeyLookup;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperatorType;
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
 * A plain {@code MATCH} after other clauses whose primary-key equality reads a value of the plan
 * before: a leg with relationships is planned from the distinct keys (native {@code
 * tryPlanScalarSeededChain}), and a single-node graph binds its node by a primary-key lookup
 * (native {@code tryPlanQueryPrimaryKeyLookup}). Rows equal those of the same query written so that
 * neither applies.
 */
@Timeout(300)
class SeededKeyLookupQueryTest {

  private static final InMemoryTables TABLES = tables();

  private static final InMemoryStorage STORAGE = InMemoryStorage.of(TABLES);

  /** The ic6 shape: posts of the given people tagged with the known tag, by their other tags. */
  private static final String CO_TAGS =
      "UNWIND [%s] AS k WITH k AS knownTagId, collect(DISTINCT p) AS people"
          + " UNWIND people AS f"
          + " MATCH (f)<-[:HAS_CREATOR]-(post:Post), (post)-[:HAS_TAG]->(t:Tag {id: %s}),"
          + " (post)-[:HAS_TAG]->(tag:Tag) WHERE NOT t = tag"
          + " RETURN knownTagId, tag.name, count(post)";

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
            .node("Post", "id", property("id", LogicalTypeId.INT64))
            .node(
                "Tag",
                "id",
                property("id", LogicalTypeId.INT64),
                property("name", LogicalTypeId.STRING))
            .rel("HAS_CREATOR", "Post", "Person")
            .rel("HAS_TAG", "Post", "Tag")
            .build();
    return InMemoryTables.builder(catalog)
        .column("Person", "id", 1L, 2L, 3L)
        .column("Person", "name", "ann", "bob", "cid")
        .column("Post", "id", 10L, 11L, 12L, 13L)
        .column("Tag", "id", 100L, 101L, 102L)
        .column("Tag", "name", "red", "green", "blue")
        // Posts 10 and 11 by ann, 12 by bob, 13 by cid.
        .edge("HAS_CREATOR", 0, 0)
        .edge("HAS_CREATOR", 1, 0)
        .edge("HAS_CREATOR", 2, 1)
        .edge("HAS_CREATOR", 3, 2)
        // 10: red, green; 11: red, blue; 12: red, green; 13: green.
        .edge("HAS_TAG", 0, 0)
        .edge("HAS_TAG", 0, 1)
        .edge("HAS_TAG", 1, 0)
        .edge("HAS_TAG", 1, 2)
        .edge("HAS_TAG", 2, 0)
        .edge("HAS_TAG", 2, 1)
        .edge("HAS_TAG", 3, 1)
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

  private static String coTags(String keys, String key) {
    return "MATCH (p:Person) WHERE p.id <= 2 " + String.format(CO_TAGS, keys, key);
  }

  private static List<LogicalOperator> operators(String cypher) {
    List<LogicalOperator> result = new ArrayList<>();
    collect(InMemoryQueries.plan(STORAGE, cypher).root(), result);
    return result;
  }

  private static void collect(LogicalOperator operator, List<LogicalOperator> out) {
    out.add(operator);
    for (LogicalOperator child : operator.children()) {
      collect(child, out);
    }
  }

  private static long count(List<LogicalOperator> operators, LogicalOperatorType type) {
    return operators.stream().filter(operator -> operator.type() == type).count();
  }

  private static boolean scans(List<LogicalOperator> operators, String alias) {
    return operators.stream()
        .anyMatch(
            operator ->
                operator instanceof ScanNodeTable scan && scan.node().variableName().equals(alias));
  }

  @Test
  void aKeyedLegIsPlannedFromTheDistinctKeys() {
    String cypher = coTags("100, 100", "knownTagId");
    List<LogicalOperator> plan = operators(cypher);
    assertEquals(1, count(plan, LogicalOperatorType.EXPRESSIONS_SCAN), cypher);
    assertEquals(1, count(plan, LogicalOperatorType.ACCUMULATE), cypher);
    QueryPrimaryKeyLookup lookup =
        plan.stream()
            .filter(QueryPrimaryKeyLookup.class::isInstance)
            .map(QueryPrimaryKeyLookup.class::cast)
            .findFirst()
            .orElseThrow();
    assertTrue(lookup.bindsNode(), cypher);
    assertEquals("t", lookup.node().variableName());
    assertFalse(scans(plan, "t"), cypher);
    assertFalse(scans(plan, "post"), cypher);
    // tag.name comes from a scan of Tag joined on the tag's ID.
    assertTrue(scans(plan, "tag"), cypher);
    // ann's posts 10 and 11 and bob's post 12 carry red (100): green twice, blue once.
    List<List<Object>> expected = List.of(List.of(100L, "blue", 1L), List.of(100L, "green", 2L));
    check(cypher, expected);
    // The same rows when the key is computed, which seeds nothing.
    String unseeded = coTags("100, 100", "knownTagId + 0");
    assertEquals(0, count(operators(unseeded), LogicalOperatorType.EXPRESSIONS_SCAN), unseeded);
    check(unseeded, expected);
  }

  @Test
  void everyDistinctKeyJoinsItsOwnRows() {
    check(
        coTags("100, 101", "knownTagId"),
        List.of(List.of(100L, "blue", 1L), List.of(100L, "green", 2L), List.of(101L, "red", 2L)));
  }

  @Test
  void aNullOrMissingKeyMatchesNothing() {
    check(coTags("CAST(NULL AS INT64)", "knownTagId"), List.of());
    check(coTags("999", "knownTagId"), List.of());
    check(coTags("CAST(NULL AS INT64), 101", "knownTagId"), List.of(List.of(101L, "red", 2L)));
  }

  @Test
  void aSecondKeyEqualityPlansTheLegFromScans() {
    String cypher =
        "MATCH (p:Person) WHERE p.id <= 2 WITH 100 AS a, 101 AS b, collect(p) AS people"
            + " UNWIND people AS f"
            + " MATCH (f)<-[:HAS_CREATOR]-(post:Post)-[:HAS_TAG]->(t:Tag {id: a}),"
            + " (post)-[:HAS_TAG]->(tag:Tag {id: b})"
            + " RETURN f.name, post.id";
    assertEquals(0, count(operators(cypher), LogicalOperatorType.EXPRESSIONS_SCAN), cypher);
    check(cypher, List.of(List.of("ann", 10L), List.of("bob", 12L)));
  }

  @Test
  void singleNodeGraphsAreLookedUpPerRow() {
    // Upstream #1349: two keyed single-node graphs over UNWIND rows, with no cross product.
    String cypher =
        "UNWIND [[1, 2], [3, 1], [2, 9], [NULL, 1]] AS r WITH r[1] AS s, r[2] AS d"
            + " MATCH (a:Person {id: s}), (b:Person {id: d}) RETURN a.name, b.name";
    List<LogicalOperator> plan = operators(cypher);
    assertEquals(2, count(plan, LogicalOperatorType.QUERY_PRIMARY_KEY_LOOKUP), cypher);
    assertEquals(0, count(plan, LogicalOperatorType.CROSS_PRODUCT), cypher);
    assertFalse(scans(plan, "a") || scans(plan, "b"), cypher);
    check(cypher, List.of(List.of("ann", "bob"), List.of("cid", "ann")));
  }

  @Test
  void aLookedUpNodeKeepsItsOtherConjuncts() {
    check(
        "UNWIND [1, 2, 3] AS s MATCH (a:Person {id: s}) WHERE a.name <> 'bob' RETURN a.name",
        List.of(List.of("ann"), List.of("cid")));
    check(
        "UNWIND [1, 2] AS s MATCH (a:Person {id: s}), (b:Person) WHERE b.id = a.id + 1"
            + " RETURN a.name, b.name",
        List.of(List.of("ann", "bob"), List.of("bob", "cid")));
  }

  @Test
  void aKeyOfAnotherTypeIsCastAndStillMatches() {
    check(
        "UNWIND [CAST(1 AS INT32), CAST(3 AS INT32)] AS s MATCH (a:Person {id: s}) RETURN a.name",
        List.of(List.of("ann"), List.of("cid")));
  }
}
