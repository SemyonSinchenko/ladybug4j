package io.github.semyonsinchenko.ladybug4j.main;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.binder.bound.ParameterValues;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizedPlan;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.parser.Parser;
import io.github.semyonsinchenko.ladybug4j.planner.PlanRewrites;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.PathPropertyProbe;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.join.SemiMasker;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.processor.testing.TestConstants;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Path masks of path-property builds: 4,000 {@code P} nodes and 3 {@code Q} nodes, of which only
 * the {@code K} chain 1 -> 2 -> 3 -> 4, the branch 2 -> 5, the {@code L} edges 3 -> q1 and 5 -> q2
 * and a {@code K} chain 1001 -> ... -> 1021 that no anchored path reaches have edges. A path
 * query's build scans read only the nodes on its emitted paths, its relationship build reads only
 * the relationships between them, and every result equals the plan without path masks in every
 * execution tier with one and four workers.
 */
@Timeout(300)
class PathPropertyMaskQueryTest {

  private static final int NODES = 4000;

  private static final int OFF_PATH_EDGES = 20;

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
            .node("Q", "id", property("id", LogicalTypeId.INT64))
            .rel("K", "P", "P", property("w", LogicalTypeId.INT64))
            .rel("L", "P", "Q", property("w", LogicalTypeId.INT64))
            .build();
    Object[] ids = new Object[NODES];
    Object[] names = new Object[NODES];
    for (int i = 0; i < NODES; i++) {
      ids[i] = (long) i + 1;
      names[i] = "n" + (i + 1);
    }
    InMemoryTables.Builder builder =
        InMemoryTables.builder(catalog)
            .column("P", "id", ids)
            .column("P", "name", names)
            .column("Q", "id", new Object[] {101L, 102L, 103L})
            .edge("K", 0, 1, 10L)
            .edge("K", 1, 2, 20L)
            .edge("K", 2, 3, 30L)
            .edge("K", 1, 4, 40L)
            .edge("L", 2, 0, 50L)
            .edge("L", 4, 1, 60L);
    // A chain of edges on no anchored path, which a masked relationship build never reads.
    for (int i = 0; i < OFF_PATH_EDGES; i++) {
      builder.edge("K", 1000 + i, 1001 + i, 1000L + i);
    }
    return builder.build();
  }

  /** Runs after the SIP pass and removes every path mask. */
  private static final OptimizerRule NO_PATH_MASK =
      new OptimizerRule() {
        @Override
        public String name() {
          return "StripPathMasks";
        }

        @Override
        public LogicalOperator apply(LogicalOperator root, RuleContext context) {
          return PlanRewrites.transformUp(
              root,
              operator ->
                  operator instanceof PathPropertyProbe probe
                      ? probe.withPathMaskTables(List.of())
                      : operator);
        }
      };

  private static InMemoryQueries.Outcome outcome(
      String cypher, PassSequence sequence, CodegenOptions.Mode mode, int threads) {
    PlannerStatistics statistics = InMemoryStatistics.of(STORAGE);
    return InMemoryQueries.execute(
        STORAGE,
        statistics,
        cypher,
        ExecutionOptions.withThreads(threads),
        CodegenOptions.defaults().withMode(mode).withAdaptiveTimeBudget(Duration.ZERO),
        sequence);
  }

  private static List<String> rows(InMemoryQueries.Outcome outcome) {
    List<String> rows = new ArrayList<>();
    for (List<Object> row : outcome.rows()) {
      rows.add(String.valueOf(row));
    }
    rows.sort(Comparator.naturalOrder());
    return rows;
  }

  private static PhysicalPlan plan(String cypher) {
    return InMemoryQueries.map(
        STORAGE,
        InMemoryStatistics.of(STORAGE),
        cypher,
        ParameterValues.empty(),
        "UTC",
        PassSequence.nativeOrder());
  }

  private static List<SemiMasker> pathMaskers(PhysicalPlan plan) {
    List<SemiMasker> maskers = new ArrayList<>();
    for (int id = 0; id < plan.operatorCount(); id++) {
      PhysicalOperator operator = plan.operator(id);
      if (operator instanceof SemiMasker masker && masker.describe().startsWith("nodeIdList")) {
        maskers.add(masker);
      }
    }
    return maskers;
  }

  /**
   * Checks the results with and without path masks in every tier, that the mask also targets the
   * relationship build's extension, and that every masked build scan and extension reads at most
   * {@code maxScanned} rows.
   */
  private static void check(String cypher, List<String> expected, long maxScanned) {
    PhysicalPlan plan = plan(cypher);
    List<SemiMasker> maskers = pathMaskers(plan);
    assertEquals(1, maskers.size(), plan.explain());
    PassSequence unmasked =
        PassSequence.nativeOrder().insertAfter("HashJoinSIPOptimizer", NO_PATH_MASK);
    assertTrue(
        pathMaskers(
                InMemoryQueries.map(
                    STORAGE,
                    InMemoryStatistics.of(STORAGE),
                    cypher,
                    ParameterValues.empty(),
                    "UTC",
                    unmasked))
            .isEmpty());
    for (CodegenOptions.Mode mode : CodegenOptions.Mode.values()) {
      for (int threads : new int[] {1, 4}) {
        String what = cypher + " " + mode + " x" + threads;
        InMemoryQueries.Outcome masked = outcome(cypher, PassSequence.nativeOrder(), mode, threads);
        assertEquals(expected, rows(masked), what);
        assertEquals(expected, rows(outcome(cypher, unmasked, mode, threads)), what + " unmasked");
        SemiMasker masker = pathMaskers(masked.plan()).getFirst();
        assertFalse(masker.targetIds().isEmpty(), what);
        assertTrue(
            masker.targetIds().stream()
                .anyMatch(
                    target ->
                        masked.plan().operator(target).type()
                            == PhysicalOperatorType.SCAN_REL_TABLE),
            what + " " + masked.plan().explain());
        for (int target : masker.targetIds()) {
          long scanned = masked.profile().get(QueryProfile.Metric.OUTPUT_ROWS, target);
          assertTrue(scanned <= maxScanned, what + ": target #" + target + " read " + scanned);
        }
        for (int id = 0; id < masked.plan().operatorCount(); id++) {
          if (masked.plan().operator(id).type() == PhysicalOperatorType.PATH_PROPERTY_PROBE) {
            assertEquals(
                expected.size(),
                masked.profile().get(QueryProfile.Metric.OUTPUT_ROWS, id),
                what + ": the probe's output rows");
          }
        }
      }
    }
  }

  @Test
  void anchoredPathsReadOnlyTheirNodes() {
    check(
        "MATCH p = (a:P)-[:K*1..3]->(b:P) WHERE a.id = 1"
            + " RETURN properties(nodes(p), 'name'), properties(rels(p), 'w')",
        List.of(
            "[[n1, n2, n3, n4], [10, 20, 30]]",
            "[[n1, n2, n3], [10, 20]]",
            "[[n1, n2, n5], [10, 40]]",
            "[[n1, n2], [10]]"),
        5);
  }

  @Test
  void undirectedPathsKeepTheirOrientation() {
    check(
        "MATCH p = (a:P)-[:K*1..2]-(b:P) WHERE a.id = 3"
            + " RETURN properties(nodes(p), 'name'), properties(rels(p), 'w')",
        List.of(
            "[[n3, n2, n1], [20, 10]]",
            "[[n3, n2, n3], [20, 20]]",
            "[[n3, n2, n5], [20, 40]]",
            "[[n3, n2], [20]]",
            "[[n3, n4, n3], [30, 30]]",
            "[[n3, n4], [30]]"),
        5);
  }

  @Test
  void zeroLengthAndEmptyExtends() {
    check(
        "MATCH p = (a:P)-[:K*0..1]->(b:P) WHERE a.id = 4 OR a.id = 4000"
            + " RETURN properties(nodes(p), 'name'), properties(rels(p), 'w')",
        List.of("[[n4000], []]", "[[n4], []]"),
        2);
    check(
        "MATCH p = (a:P)-[:K*1..2]->(b:P) WHERE a.id = 4000"
            + " RETURN properties(nodes(p), 'name'), properties(rels(p), 'w')",
        List.of(),
        0);
  }

  @Test
  void multiTableNodesAreMaskedPerTable() {
    check(
        "MATCH p = (a:P)-[:K|L*1..3]->(b) WHERE a.id = 2"
            + " RETURN properties(nodes(p), 'id'), properties(rels(p), 'w')",
        List.of(
            "[[2, 3, 101], [20, 50]]",
            "[[2, 3, 4], [20, 30]]",
            "[[2, 3], [20]]",
            "[[2, 5, 102], [40, 60]]",
            "[[2, 5], [40]]"),
        6);
  }

  private static OptimizedPlan optimized(String query) {
    BoundStatement bound =
        Binder.bind(
            Parser.parseQuery(query).getFirst(),
            STORAGE.catalog(),
            FunctionRegistry.builtIn(),
            TestConstants.evaluator(),
            ParameterValues.empty(),
            "UTC");
    PlannerStatistics statistics = InMemoryStatistics.of(STORAGE);
    return Optimizer.optimize(bound, Optional.of(statistics), statistics.snapshotId());
  }

  private static List<PathPropertyProbe> probes(LogicalOperator operator) {
    List<PathPropertyProbe> probes = new ArrayList<>();
    if (operator instanceof PathPropertyProbe probe) {
      probes.add(probe);
    }
    for (LogicalOperator child : operator.children()) {
      probes.addAll(probes(child));
    }
    return probes;
  }

  @Test
  void theTraceNamesEachProbesMaskOrItsAbsence() {
    OptimizedPlan masked = optimized("MATCH p = (a:P)-[:K*1..2]->(b:P) WHERE a.id = 1 RETURN p");
    PathPropertyProbe probe = probes(masked.plan().root()).getFirst();
    assertEquals(List.of(0L), probe.pathMaskTables(), masked.plan().explain());
    assertEquals(2, probe.pathMaskTargets().size());
    assertEquals(1, probe.pathMaskExtends().size());
    assertTrue(
        masked.trace().render().contains(": path mask over [0], 2 build scans, 1 build extensions"),
        masked.trace().render());

    OptimizedPlan unmasked =
        optimized("MATCH p = (a:P)-[:K*1..2]->(b:P) WHERE a.id = 1 RETURN size(nodes(p))");
    PathPropertyProbe bare = probes(unmasked.plan().root()).getFirst();
    assertTrue(bare.nodeBuild().isEmpty() && bare.relBuild().isEmpty(), unmasked.plan().explain());
    assertTrue(bare.pathMaskTables().isEmpty());
    assertTrue(
        unmasked
            .trace()
            .render()
            .contains(": path mask declined, no build side scans the recursive node"),
        unmasked.trace().render());
    assertTrue(
        pathMaskers(plan("MATCH p = (a:P)-[:K*1..2]->(b:P) WHERE a.id = 1 RETURN size(nodes(p))"))
            .isEmpty());
  }
}
