package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.planner.PlanValidator;
import io.github.semyonsinchenko.ladybug4j.planner.PlanValidator.Checkpoint;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Every benchmark query optimizes with the statistics collected from the native optimizer fixture
 * database, a native default guard, and releases every page pin.
 */
class BenchmarkOptimizationStatisticsTest {

  @Test
  void everyQueryOptimizesWithTheFixtureDatabaseStatistics() {
    MemoryGovernor governor = new MemoryGovernor(256L << 20, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("benchmark-optimization", ScopeRole.QUERY);
        OptimizerFixtureDatabase database = NativeFixtures.optimizerDatabase(governor, scope)) {
      for (int query = 1; query <= 30; query++) {
        BoundStatement statement = database.bind(PlannerFixtures.benchmarkQuery(query));
        PlannerStatistics statistics = database.collector.collect(statement);
        LogicalPlan plan =
            Optimizer.optimize(statement, Optional.of(statistics), statistics.snapshotId()).plan();
        PlanValidator.validate(plan, statement, Checkpoint.PHYSICAL_MAPPING);
        BenchmarkOptimizationTest.assertEveryOperatorHasOneEstimate(plan, "q" + query);
      }
      assertEquals(1, database.file.outstandingLeases(), "only the page cache's lease");
      assertEquals(0, database.pageCache.status().outstandingPins());
    }
  }
}
