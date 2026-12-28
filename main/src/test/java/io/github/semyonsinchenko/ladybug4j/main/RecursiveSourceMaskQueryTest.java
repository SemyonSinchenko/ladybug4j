package io.github.semyonsinchenko.ladybug4j.main;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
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
 * Probe-to-build SIP masks the sources of a recursive extend on the build side: 2,000 nodes on a
 * ring with steps of 1 and 7, and a one-row probe side, so the extend starts from one node instead
 * of all of them, and a top-k probe side whose estimate is capped at its limit. Results equal those
 * of the plan without SIP in every execution tier with one and four workers.
 */
@Timeout(300)
class RecursiveSourceMaskQueryTest {

  private static final int NODES = 2000;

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
    Object[] ids = new Object[NODES];
    Object[] names = new Object[NODES];
    for (int i = 0; i < NODES; i++) {
      ids[i] = (long) i + 1;
      names[i] = "n" + (i + 1);
    }
    InMemoryTables.Builder builder =
        InMemoryTables.builder(catalog).column("P", "id", ids).column("P", "name", names);
    for (int i = 0; i < NODES; i++) {
      builder.edge("K", i, (i + 1) % NODES, 1L);
      builder.edge("K", i, (i + 7) % NODES, 7L);
    }
    return builder.build();
  }

  /** Stands in for the SIP pass and leaves the plan unchanged. */
  private static final OptimizerRule NO_SIP =
      new OptimizerRule() {
        @Override
        public String name() {
          return "HashJoinSIPOptimizer";
        }

        @Override
        public LogicalOperator apply(LogicalOperator root, RuleContext context) {
          return root;
        }
      };

  private static List<String> rows(
      String cypher, PassSequence sequence, CodegenOptions.Mode mode, int threads) {
    PlannerStatistics statistics = InMemoryStatistics.of(STORAGE);
    List<String> rows = new ArrayList<>();
    for (List<Object> row :
        InMemoryQueries.execute(
                STORAGE,
                statistics,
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

  private static void check(String cypher, List<String> expected) {
    String explain =
        InMemoryQueries.map(
                STORAGE,
                InMemoryStatistics.of(STORAGE),
                cypher,
                io.github.semyonsinchenko.ladybug4j.binder.bound.ParameterValues.empty(),
                "UTC",
                PassSequence.nativeOrder())
            .explain();
    assertTrue(
        explain.contains("targetType=RECURSIVE_EXTEND_INPUT_NODE sip=PROBE_TO_BUILD"), explain);
    PassSequence withoutSip = PassSequence.nativeOrder().replace("HashJoinSIPOptimizer", NO_SIP);
    for (CodegenOptions.Mode mode : CodegenOptions.Mode.values()) {
      for (int threads : new int[] {1, 4}) {
        String what = cypher + " " + mode + " x" + threads;
        assertEquals(expected, rows(cypher, PassSequence.nativeOrder(), mode, threads), what);
        assertEquals(expected, rows(cypher, withoutSip, mode, threads), what + " without SIP");
      }
    }
  }

  @Test
  void aSmallProbeMasksTheSourcesOfARecursiveBuild() {
    check(
        "MATCH (a:P) WHERE a.id = 5 WITH a, a.name AS name"
            + " MATCH (a)-[:K*1..2]->(b:P) RETURN name, b.id",
        List.of("[n5, 12]", "[n5, 13]", "[n5, 13]", "[n5, 19]", "[n5, 6]", "[n5, 7]"));
  }

  @Test
  void aTopKProbeMasksTheSourcesOfARecursiveBuild() {
    check(
        "MATCH (a:P) WITH a ORDER BY a.id DESC LIMIT 2"
            + " MATCH (a)-[:K*1..2]->(b:P) RETURN a.id, b.id",
        List.of(
            "[1999, 13]",
            "[1999, 1]",
            "[1999, 2000]",
            "[1999, 6]",
            "[1999, 7]",
            "[1999, 7]",
            "[2000, 14]",
            "[2000, 1]",
            "[2000, 2]",
            "[2000, 7]",
            "[2000, 8]",
            "[2000, 8]"));
  }
}
