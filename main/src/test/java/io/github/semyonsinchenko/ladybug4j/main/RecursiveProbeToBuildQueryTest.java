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
 * Probe-to-build SIP over a probe side holding a recursive extend: 4,000 nodes, of which only the
 * chain 1 -> 2 -> 3 -> 4 has edges, so the extend's output is the small side and masks the build
 * side's scan. Results equal those of the plan without SIP in every execution tier with one and
 * four workers.
 */
@Timeout(300)
class RecursiveProbeToBuildQueryTest {

  private static final int NODES = 4000;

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
    return InMemoryTables.builder(catalog)
        .column("P", "id", ids)
        .column("P", "name", names)
        .edge("K", 0, 1, 10L)
        .edge("K", 1, 2, 20L)
        .edge("K", 2, 3, 30L)
        .build();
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
    assertTrue(explain.contains("sip=PROBE_TO_BUILD"), explain);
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
  void aRecursiveProbeMasksTheBuildScan() {
    check(
        "MATCH (a:P)-[:K*1..2 (r, n | WHERE n.id > 1)]->(b:P) RETURN a.name, b.id",
        List.of("[n1, 2]", "[n1, 3]", "[n2, 3]", "[n2, 4]", "[n3, 4]"));
  }

  @Test
  void aTrackedPathProbeMasksTheBuildScan() {
    check(
        "MATCH p = (a:P)-[:K*1..3 (r, n | WHERE n.id > 1)]->(b:P)"
            + " RETURN a.name, properties(rels(p), 'w')",
        List.of(
            "[n1, [10, 20, 30]]",
            "[n1, [10, 20]]",
            "[n1, [10]]",
            "[n2, [20, 30]]",
            "[n2, [20]]",
            "[n3, [30]]"));
  }
}
