package io.github.semyonsinchenko.ladybug4j.main;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.ParameterValues;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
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
 * Aggregate and distinct keys that other keys determine are carried as payloads: properties of a
 * node whose primary key or internal ID is a key, and a collected list whose group keys are keys.
 * Names repeat across nodes, and the two node tables share primary-key values, so a key that is
 * wrongly carried changes the groups. Results equal those without the pass in every execution tier
 * with one and four workers.
 */
@Timeout(300)
class AggKeyDependencyQueryTest {

  private static final int PEOPLE = 40;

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
                property("age", LogicalTypeId.INT64))
            .node(
                "Q",
                "id",
                property("id", LogicalTypeId.INT64),
                property("name", LogicalTypeId.STRING),
                property("age", LogicalTypeId.INT64))
            .rel("K", "P", "P", property("w", LogicalTypeId.INT64))
            .build();
    Object[] ids = new Object[PEOPLE];
    Object[] names = new Object[PEOPLE];
    Object[] ages = new Object[PEOPLE];
    Object[] otherNames = new Object[PEOPLE];
    for (int i = 0; i < PEOPLE; i++) {
      ids[i] = (long) i;
      names[i] = i % 7 == 3 ? null : "n" + (i % 5);
      ages[i] = (long) (i % 3);
      otherNames[i] = "q" + (i % 4);
    }
    InMemoryTables.Builder builder =
        InMemoryTables.builder(catalog)
            .column("P", "id", ids)
            .column("P", "name", names)
            .column("P", "age", ages)
            .column("Q", "id", ids)
            .column("Q", "name", otherNames)
            .column("Q", "age", ages);
    for (int i = 0; i < PEOPLE; i++) {
      for (int step = 1; step <= i % 4; step++) {
        builder.edge("K", i, (i * 3 + step) % PEOPLE, (long) step);
      }
    }
    return builder.build();
  }

  /** Stands in for the pass and leaves the plan unchanged. */
  private static final OptimizerRule NO_DEPENDENCY =
      new OptimizerRule() {
        @Override
        public String name() {
          return "AggKeyDependencyOptimizer";
        }

        @Override
        public LogicalOperator apply(LogicalOperator root, RuleContext context) {
          return root;
        }
      };

  private static List<String> rows(
      String cypher, PassSequence sequence, CodegenOptions.Mode mode, int threads) {
    List<String> rows = new ArrayList<>();
    for (List<Object> row :
        InMemoryQueries.execute(
                STORAGE,
                InMemoryStatistics.of(STORAGE),
                cypher,
                ExecutionOptions.withThreads(threads),
                CodegenOptions.defaults().withMode(mode).withAdaptiveTimeBudget(Duration.ZERO),
                sequence)
            .rows()) {
      rows.add(String.valueOf(row));
    }
    rows.sort(Comparator.naturalOrder());
    return rows;
  }

  private static String explain(String cypher) {
    return InMemoryQueries.map(
            STORAGE,
            InMemoryStatistics.of(STORAGE),
            cypher,
            ParameterValues.empty(),
            "UTC",
            PassSequence.nativeOrder())
        .explain();
  }

  private static void check(String cypher, boolean carried) {
    String explain = explain(cypher);
    assertEquals(carried, explain.contains(" payloads at "), explain);
    PassSequence without =
        PassSequence.nativeOrder().replace("AggKeyDependencyOptimizer", NO_DEPENDENCY);
    List<String> expected = rows(cypher, without, CodegenOptions.Mode.INTERPRETED, 1);
    assertFalse(expected.isEmpty(), cypher);
    for (CodegenOptions.Mode mode : CodegenOptions.Mode.values()) {
      for (int threads : new int[] {1, 4}) {
        String what = cypher + " " + mode + " x" + threads;
        assertEquals(expected, rows(cypher, PassSequence.nativeOrder(), mode, threads), what);
        assertEquals(expected, rows(cypher, without, mode, threads), what + " without the pass");
      }
    }
  }

  @Test
  void propertiesOfAKeyedNodeAreCarried() {
    check("MATCH (a:P)-[:K]->(b:P) RETURN a.id, a.name, a.age, count(*)", true);
    check("MATCH (a:P)-[:K]->(b:P) WITH DISTINCT a.name AS n, a.id AS i RETURN n, i", true);
    check("MATCH (a:P)-[:K]->(b:P) WITH DISTINCT b RETURN b.name, count(*)", true);
  }

  @Test
  void aCollectedListIsCarriedByItsGroupKeys() {
    String cypher =
        "MATCH (a:P)-[:K]->(b:P) WITH a, collect(b) AS bs"
            + " OPTIONAL MATCH (c:P)-[:K]->(a) WHERE c IN bs RETURN a.id, count(c)";
    check(cypher, true);
    assertTrue(explain(cypher).contains("bs"), explain(cypher));
  }

  @Test
  void otherKeysStayKeys() {
    // The primary key of two tables does not identify a node: both tables hold id 0 to 39.
    check("MATCH (n) WHERE n.age = 1 RETURN n.id, n.name, count(*)", false);
    check("MATCH (a:P)-[:K]->(b:P) RETURN a.name, b.name, count(*)", false);
    // A distinct whose keys are the result columns keeps them.
    check("MATCH (a:P)-[:K]->(b:P) RETURN DISTINCT a.name, a.id", false);
  }
}
