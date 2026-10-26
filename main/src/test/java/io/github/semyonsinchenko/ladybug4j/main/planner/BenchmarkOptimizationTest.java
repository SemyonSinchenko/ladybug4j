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
 * every optimized plan passes the before-physical-mapping checkpoint with an estimate per operator,
 * and on seeded graphs each returns the reference result with the graph's statistics and without
 * statistics, where its join encoding equals the reference plan's. Determinism under repeated and
 * concurrent optimization is {@code OptimizerPipelineTest}'s.
 */
class BenchmarkOptimizationTest {

  static InMemoryGraph graph(BoundStatement statement, int query, long seed) {
    Map<String, List<Planted>> planted = PlanEquivalenceTest.planted(statement);
    return InMemoryGraph.random(PlanEquivalenceTest.catalog(), seed * 7919 + query, planted);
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
        PlanEstimates estimates = plan.estimates().orElseThrow();
        for (int id = 0; id < plan.operators().size(); id++) {
          assertTrue(estimates.has(id), "q" + query + " #" + id + "\n" + plan.explain());
        }
      }
      assertEquals(0, database.file.outstandingLeases());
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
                        PlanEstimates estimates = plan.estimates().orElseThrow();
                        for (int id = 0; id < plan.operators().size(); id++) {
                          assertTrue(estimates.has(id), "estimate for #" + id);
                        }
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
