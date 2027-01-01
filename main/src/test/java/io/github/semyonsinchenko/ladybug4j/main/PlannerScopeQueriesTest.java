package io.github.semyonsinchenko.ladybug4j.main;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.binder.bound.ParameterValues;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Valid queries whose expressions live in another scope than the operator that reads them, end to
 * end in every codegen mode with one and four workers: parameters and outer columns inside lambda
 * bodies, inline maps after a WITH, correlated subqueries over computed outer values, WITH
 * predicates over subqueries, lambdas and null tests in recursive predicates, a projection over an
 * ORDER BY key a WITH dropped, and UNION ALL arms that repeat a column.
 *
 * <p>Graph: {@code A} 1..4 with flags 20, 30, 20, 40; {@code B} 10..12; {@code C} 7 with an INT32
 * {@code id}; {@code E} 1->2 (w 20), 2->3 (w 30), 3->4 (w 20); {@code S} 1->2, 3->4; empty {@code
 * Team}, {@code Node} and {@code R1}.
 */
@Timeout(600)
class PlannerScopeQueriesTest {

  private static final List<CodegenOptions.Mode> MODES =
      List.of(
          CodegenOptions.Mode.INTERPRETED, CodegenOptions.Mode.EAGER, CodegenOptions.Mode.ADAPTIVE);

  private static final InMemoryTables TABLES = tables();
  private static final InMemoryStorage STORAGE = InMemoryStorage.of(TABLES);
  private static final PlannerStatistics STATISTICS = InMemoryStatistics.of(STORAGE);

  private static InMemoryTables tables() {
    TestCatalog catalog =
        new TestCatalog()
            .node(
                "A",
                "id",
                property("id", LogicalTypeId.INT64),
                property("flag", LogicalTypeId.INT64))
            .node("B", "id", property("id", LogicalTypeId.INT64))
            .node("C", "id", property("id", LogicalTypeId.INT32))
            .node("Team", "id", property("id", LogicalTypeId.INT64))
            .node(
                "Node",
                "id",
                property("id", LogicalTypeId.INT64),
                property("score", LogicalTypeId.INT64))
            .rel("E", "A", "A", property("w", LogicalTypeId.INT64))
            .rel("S", "A", "A")
            .rel("R1", "Team", "Node");
    InMemoryTables.Builder builder =
        InMemoryTables.builder(catalog)
            .column("A", "id", 1L, 2L, 3L, 4L)
            .column("A", "flag", 20L, 30L, 20L, 40L)
            .column("B", "id", 10L, 11L, 12L)
            .column("C", "id", 7)
            .column("Team", "id")
            .column("Node", "id")
            .column("Node", "score");
    builder.edge("E", 0, 1, 20L);
    builder.edge("E", 1, 2, 30L);
    builder.edge("E", 2, 3, 20L);
    builder.edge("S", 0, 1);
    builder.edge("S", 2, 3);
    return builder.build();
  }

  @AfterAll
  static void close() {
    TABLES.close();
  }

  /** Runs {@code query} twice per mode and worker count and returns the agreed rows as text. */
  private static List<List<String>> rows(String query, ParameterValues values, boolean ordered) {
    List<List<String>> agreed = null;
    for (CodegenOptions.Mode mode : MODES) {
      for (int threads : new int[] {1, 4}) {
        // Twice over one statement, so the adaptive mode also runs its compiled stage.
        for (InMemoryQueries.Outcome outcome :
            InMemoryQueries.executeRepeatedly(
                STORAGE,
                STATISTICS,
                query,
                values,
                ExecutionOptions.withThreads(threads),
                CodegenOptions.defaults().withMode(mode).withAdaptiveTimeBudget(Duration.ZERO),
                2)) {
          List<List<String>> text = text(outcome.rows(), ordered);
          if (agreed == null) {
            agreed = text;
          }
          assertEquals(agreed, text, query + " " + mode + " threads " + threads);
        }
      }
    }
    return agreed;
  }

  private static List<List<String>> rows(String query) {
    return rows(query, ParameterValues.empty(), false);
  }

  private static List<List<String>> text(List<List<Object>> rows, boolean ordered) {
    List<List<String>> out = new ArrayList<>();
    for (List<Object> row : rows) {
      List<String> values = new ArrayList<>();
      for (Object value : row) {
        values.add(String.valueOf(value));
      }
      out.add(values);
    }
    if (!ordered) {
      out.sort(Comparator.comparing(Object::toString));
    }
    return out;
  }

  private static List<List<String>> expected(String... rows) {
    List<List<String>> out = new ArrayList<>();
    for (String row : rows) {
      out.add(List.of(row.split("\\|", -1)));
    }
    return out;
  }

  @Test
  void parametersInsideLambdaBodiesAreRead() {
    ParameterValues n = ParameterValues.of(Map.of("n", BoundValue.IntegerValue.int64(2)));
    assertEquals(
        expected("true|[3, 4]|[2]"),
        rows(
            "RETURN any(x IN [1, 2] WHERE x = $n), list_transform([1, 2], x -> x + $n),"
                + " list_filter([1, 2], x -> x = $n)",
            n,
            false));
    ParameterValues f = ParameterValues.of(Map.of("f", BoundValue.IntegerValue.int64(20)));
    assertEquals(
        expected("1|true", "2|false", "3|true", "4|false"),
        rows("MATCH (a:A) RETURN a.id, any(x IN [a.flag] WHERE x = $f)", f, false));
  }

  /** Native applies the map again after the WITH, where {@code v} is out of scope. */
  @Test
  void anInlineMapBelongsToItsOwnClause() {
    assertEquals(
        expected("1|2", "3|4"),
        rows(
            "UNWIND [20, 30] AS v MATCH (a:A {flag: v}) WITH a MATCH (a)-[:S]->(b)"
                + " RETURN a.id, b.id"));
    assertEquals(
        expected(),
        rows(
            "UNWIND [20, 30] AS v MATCH (a:A {flag: v}) WITH a, v"
                + " MATCH (a)-[:S]->(b {flag: v}) RETURN a.id, b.id"));
  }

  /**
   * A subquery in the clause's own {@code WHERE} naming the mapped variable leaves the clause's
   * equality in place; a map the subquery writes on the outer variable stays in the subquery.
   */
  @Test
  void anInlineMapSurvivesASubqueryInItsClause() {
    assertEquals(
        expected("3"),
        rows(
            "MATCH (a:A {id: 1})-[:E*1..2]->(c:A) WHERE NOT EXISTS { MATCH (a)-[:S]->(c) }"
                + " RETURN c.id"));
    assertEquals(
        expected(),
        rows(
            "MATCH (a:A {id: 3})-[:E]->(c:A) WHERE NOT EXISTS { MATCH (a)-[:S]->(c) }"
                + " RETURN c.id"));
    assertEquals(
        expected(),
        rows("MATCH (a:A {flag: 20}) WHERE COUNT { MATCH (a)-[:S]->(b) } = 0 RETURN a.id"));
    assertEquals(
        expected("2", "4"),
        rows("MATCH (a:A) WHERE NOT EXISTS { MATCH (a {flag: 20})-[:S]->(b) } RETURN a.id"));
  }

  /** A count of the key of a node that label pruning narrows to {@code A} counts its rows. */
  @Test
  void aCountOfAPrunedNodesPrimaryKeyCountsItsRows() {
    assertEquals(
        expected("2|2|2"),
        rows("MATCH (a:A)-[:S]->(b) RETURN count(b.id), count(DISTINCT b.id), count(*)"));
    assertEquals(
        expected("1|1", "3|1"),
        rows("MATCH (a:A)-[:S]->(b) RETURN a.id, count(DISTINCT b.id) ORDER BY a.id"));
    // The key carried as a value has no internal ID in scope after the WITH.
    assertEquals(
        expected("2"),
        rows("MATCH (a:A)-[:S]->(b) WITH b.id AS k, count(*) AS c RETURN count(DISTINCT k)"));
  }

  @Test
  void correlatedSubqueriesReadComputedOuterValues() {
    assertEquals(
        expected("10|1", "null|0"),
        rows("UNWIND [10, NULL] AS x RETURN x, COUNT { MATCH (b:B) WHERE b.id = x + 1 }"));
    assertEquals(
        expected("2"),
        rows(
            "UNWIND [10, 12] AS x RETURN sum(COUNT { MATCH (b:B) WHERE b.id = coalesce(x, 11) })"));
    assertEquals(
        expected("1|1", "3|1"),
        rows(
            "UNWIND [1, 3] AS x MATCH (a:A) WHERE a.id = x"
                + " RETURN a.id, COUNT { MATCH (a)-[:S]->(b:A) WHERE b.id = x + 1 }"));
    assertEquals(
        expected("1|2", "3|4"),
        rows(
            "UNWIND [1, 3] AS x MATCH (a:A) WHERE a.id = x"
                + " OPTIONAL MATCH (a)-[:S]->(b:A) WHERE b.id = x + 1 RETURN a.id, b.id"));
  }

  @Test
  void withPredicatesOverSubqueries() {
    assertEquals(
        expected("4"),
        rows(
            "MATCH (a:A) OPTIONAL MATCH (a)-[:E]->(b) WITH a, b WHERE NOT EXISTS { MATCH (b) }"
                + " RETURN a.id"));
    assertEquals(
        expected("2"),
        rows(
            "MATCH (a:A) WITH a WHERE COUNT { MATCH (a)-[:E]->(b:A) WHERE b.flag = 20 } > 0"
                + " RETURN a.id"));
    assertEquals(
        expected("1", "3"),
        rows("UNWIND [1, 3] AS x WITH x WHERE EXISTS { MATCH (b:A) WHERE b.id = x + 1 } RETURN x"));
  }

  @Test
  void recursivePredicatesTakeLambdasAndNullTests() {
    assertEquals(
        expected("1|2", "3|4"),
        rows(
            "MATCH (a:A)-[e:E*1..1 (r, n | WHERE any(x IN [20] WHERE x = r.w))]->(b:A)"
                + " RETURN a.id, b.id"));
    assertEquals(
        expected("1|2", "2|3", "2|4", "3|4"),
        rows(
            "MATCH (a:A)-[e:E*1..2 (r, n | WHERE any(x IN [20] WHERE x = n.flag))]->(b:A)"
                + " RETURN a.id, b.id"));
    assertEquals(
        expected("1|2", "1|3", "2|3", "2|4", "3|4"),
        rows(
            "MATCH (a:A)-[e:E*1..2 (r, n | WHERE r IS NOT NULL AND n IS NOT NULL)]->(b:A)"
                + " RETURN a.id, b.id"));
  }

  /** An optionally bound node's internal ID, nullable, captured by a lambda body. */
  @Test
  void lambdaBodiesReadOptionalColumns() {
    assertEquals(
        expected("1|true|[false]", "2|true|[false]", "3|true|[false]", "4|false|[true]"),
        rows(
            "MATCH (a:A) OPTIONAL MATCH (a)-[:E]->(b:A)"
                + " RETURN a.id, any(x IN [1] WHERE b.flag IS NOT NULL),"
                + " list_transform([1], x -> id(b) IS NULL)"));
  }

  /** The ORDER BY scan already holds {@code x + x}, which the WITH dropped from scope. */
  @Test
  void aProjectionReadsAnOrderKeyTheWithDropped() {
    assertEquals(
        expected("10", "20", "40", "null"),
        rows(
            "UNWIND [10, 20, NULL, 5] AS x WITH x ORDER BY x + x SKIP 0 RETURN x + x AS y",
            ParameterValues.empty(),
            true));
    assertEquals(
        expected("10|5", "20|10"),
        rows(
            "UNWIND [10, 20, NULL, 5] AS x WITH x ORDER BY x + x LIMIT 2 RETURN x + x AS y, x",
            ParameterValues.empty(),
            true));
  }

  /** Native maps the arms by expression and returns the first column twice: 0, 0. */
  @Test
  void unionArmsLineUpByPosition() {
    assertEquals(
        expected("0|50"),
        rows(
            "MATCH (n:Team)-[:R1]->(m:Node) RETURN m.score AS c0, m.score AS c1"
                + " UNION ALL RETURN 0 AS c0, 50 AS c1"));
    assertEquals(
        expected("1|1", "2|2", "3|3", "4|4", "7|8"),
        rows("MATCH (a:A) RETURN a.id AS c0, a.id AS c1 UNION RETURN 7 AS c0, 8 AS c1"));
  }

  /** A multi-table scan decodes every table into one vector, so differing widths fail early. */
  @Test
  void aPropertyStoredWithDifferentPhysicalTypesIsUnsupported() {
    UnsupportedFeatureException failure =
        assertThrows(
            UnsupportedFeatureException.class,
            () -> InMemoryQueries.execute(STORAGE, STATISTICS, "MATCH (n) RETURN sum(n.id)"));
    assertEquals("LBJ-processor-scan-node-table", failure.diagnosticId());
    assertEquals(expected("5"), rows("MATCH (n:A:C) RETURN count(*)"));
    // The extension reaches only A, so the neighbour's scan reads A's id alone.
    assertEquals(expected("2", "4"), rows("MATCH (a:A)-[:S]->(b) RETURN b.id"));
  }
}
