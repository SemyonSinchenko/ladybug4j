package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryGraph.Planted;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizedPlan;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.optimizer.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.CountRelTable;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.CrossProduct;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.DummyScan;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.EmptyResult;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Extend;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Intersect;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.QueryPrimaryKeyLookup;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.RecursiveExtend;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.PlanEstimates;
import io.github.semyonsinchenko.ladybug4j.planner.PlanValidator;
import io.github.semyonsinchenko.ladybug4j.planner.PlanValidator.Checkpoint;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/**
 * The 30 benchmark queries through the optimizer (task 7.1): with the fixture database's statistics
 * every optimized plan passes the before-physical-mapping checkpoint with one estimate per
 * operator, and on seeded graphs each returns the reference result with the graph's statistics and
 * without statistics, where its join encoding equals the reference plan's. Determinism under
 * repeated and concurrent optimization is {@code OptimizerPipelineTest}'s.
 */
class BenchmarkOptimizationTest {

  static InMemoryGraph graph(BoundStatement statement, int query, long seed) {
    Map<String, List<Planted>> planted = PlanEquivalenceTest.planted(statement);
    return InMemoryGraph.random(PlanEquivalenceTest.catalog(), seed * 7919 + query, planted);
  }

  /**
   * Every operator carries a non-negative estimate whose cost is the native cost formula over the
   * final cardinalities and costs of its children, and explain prints exactly one estimate line per
   * operator.
   */
  static void assertEveryOperatorHasOneEstimate(LogicalPlan plan, String label) {
    PlanEstimates estimates = plan.estimates().orElseThrow();
    for (int id = 0; id < plan.operators().size(); id++) {
      assertTrue(estimates.has(id), label + " #" + id + "\n" + plan.explain());
      assertTrue(
          estimates.cardinality(id) >= 1 && estimates.cost(id) >= 0,
          label + " #" + id + "\n" + plan.explain());
    }
    for (int id = 0; id < plan.operators().size(); id++) {
      assertEquals(
          expectedFinalCost(plan, estimates, plan.operator(id)),
          estimates.cost(id),
          label + " cost of #" + id + "\n" + plan.explain());
    }
    String explain = plan.explain();
    int lines = 0;
    for (String line : explain.split("\n")) {
      if (line.strip().startsWith("estimate: cardinality=")) {
        lines++;
      }
    }
    assertEquals(plan.operators().size(), lines, label + "\n" + explain);
  }

  /**
   * Native cost formulas over final estimates, where every group multiplier is one: scans cost
   * nothing, an extension adds input and output cardinality, a hash join adds probe and output
   * cardinality and twice the build cardinality, an intersection adds probe cardinality and build
   * costs, a cross product costs both cardinalities, a primary-key lookup join adds its probes, and
   * any other operator keeps its child's cost.
   */
  private static long expectedFinalCost(
      LogicalPlan plan, PlanEstimates estimates, LogicalOperator operator) {
    return switch (operator) {
      case ScanNodeTable ignored -> 0;
      case CountRelTable ignored -> 0;
      case DummyScan ignored -> 0;
      case EmptyResult ignored -> 0;
      case Extend extend ->
          cost(plan, estimates, extend.child())
              + cardinality(plan, estimates, extend.child())
              + cardinality(plan, estimates, extend);
      case RecursiveExtend ignored -> 0;
      case HashJoin join ->
          cost(plan, estimates, join.probe())
              + cost(plan, estimates, join.build())
              + cardinality(plan, estimates, join.probe())
              + cardinality(plan, estimates, join)
              + 2 * cardinality(plan, estimates, join.build());
      case Intersect intersect -> {
        long cost =
            cost(plan, estimates, intersect.probe())
                + cardinality(plan, estimates, intersect.probe());
        for (LogicalOperator build : intersect.builds()) {
          cost += cost(plan, estimates, build);
        }
        yield cost;
      }
      case CrossProduct crossProduct ->
          cardinality(plan, estimates, crossProduct.probe())
              + cardinality(plan, estimates, crossProduct.build());
      case QueryPrimaryKeyLookup lookup ->
          cost(plan, estimates, lookup.child()) + cardinality(plan, estimates, lookup);
      default -> cost(plan, estimates, operator.children().getFirst());
    };
  }

  private static long cost(LogicalPlan plan, PlanEstimates estimates, LogicalOperator operator) {
    return estimates.cost(plan.operatorId(operator));
  }

  private static long cardinality(
      LogicalPlan plan, PlanEstimates estimates, LogicalOperator operator) {
    return estimates.cardinality(plan.operatorId(operator));
  }

  @Test
  void everyQueryOptimizesWithTheFixtureDatabaseStatistics() {
    MemoryGovernor governor = new MemoryGovernor(256L << 20, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("benchmark-optimization", ScopeRole.QUERY);
        OptimizerFixtureDatabase database = OptimizerFixtureDatabase.open(governor, scope)) {
      for (int query = 1; query <= 30; query++) {
        BoundStatement statement = database.bind(PlannerFixtures.benchmarkQuery(query));
        PlannerStatistics statistics = database.collector.collect(statement);
        LogicalPlan plan =
            Optimizer.optimize(statement, Optional.of(statistics), statistics.snapshotId()).plan();
        PlanValidator.validate(plan, statement, Checkpoint.PHYSICAL_MAPPING);
        assertEveryOperatorHasOneEstimate(plan, "q" + query);
      }
      assertEquals(1, database.file.outstandingLeases(), "only the page cache's lease");
      assertEquals(0, database.pageCache.status().outstandingPins());
    }
  }

  @TestFactory
  Stream<DynamicTest> optimizedPlansKeepReferenceResults() {
    return IntStream.rangeClosed(1, 30)
        .mapToObj(
            query ->
                DynamicTest.dynamicTest(
                    "q%02d".formatted(query),
                    () -> {
                      BoundStatement statement = PlanEquivalenceTest.bound(query);
                      LogicalPlan reference = Planner.plan(statement);
                      for (long seed = 1; seed <= PlanEquivalenceTest.SEEDS; seed++) {
                        InMemoryGraph graph = graph(statement, query, seed);
                        PlannerStatistics statistics = TestStatistics.of(graph);
                        OptimizedPlan optimized =
                            Optimizer.optimize(
                                statement, Optional.of(statistics), TestStatistics.SNAPSHOT);
                        LogicalPlan plan = optimized.plan();
                        PlanValidator.validate(plan, statement, Checkpoint.PHYSICAL_MAPPING);
                        assertEveryOperatorHasOneEstimate(plan, "q" + query + " seed " + seed);
                        String label = "q" + query + " seed " + seed + "\n" + plan.explain();
                        PlanEquivalenceTest.assertSameResult(
                            PlanEquivalenceTest.part(statement).projectionBody(),
                            LogicalPlanInterpreter.execute(reference, graph),
                            LogicalPlanInterpreter.execute(plan, graph),
                            label);
                        LogicalPlan unoptimized =
                            Optimizer.optimize(statement, Optional.empty(), TestStatistics.SNAPSHOT)
                                .plan();
                        assertEquals(reference.encodeJoin(), unoptimized.encodeJoin());
                        PlanEquivalenceTest.assertSameResult(
                            PlanEquivalenceTest.part(statement).projectionBody(),
                            LogicalPlanInterpreter.execute(reference, graph),
                            LogicalPlanInterpreter.execute(unoptimized, graph),
                            "no statistics " + label);
                      }
                    }));
  }
}
