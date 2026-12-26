package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizedPlan;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.DistinctValues;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.StatisticsSource;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Aggregate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Distinct;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Filter;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Limit;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.OrderBy;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * Missing, stale, and partial statistics: without usable statistics the reference join order stays,
 * no estimate is attached, cardinality-free rewrites still apply, and the trace says why; a column
 * without HyperLogLog and a property without any distinct count are estimated as native does and
 * reported as heuristics.
 */
class StatisticsSnapshotTest {

  private static <T extends LogicalOperator> T first(LogicalOperator root, Class<T> type) {
    if (type.isInstance(root)) {
      return type.cast(root);
    }
    for (LogicalOperator child : root.children()) {
      T found = first(child, type);
      if (found != null) {
        return found;
      }
    }
    return null;
  }

  @Test
  void missingStatisticsKeepTheReferenceOrderAndStillRewrite() {
    for (int query : new int[] {5, 11, 30}) {
      BoundStatement statement = PlanEquivalenceTest.bound(query);
      OptimizedPlan optimized =
          Optimizer.optimize(statement, Optional.empty(), TestStatistics.SNAPSHOT);
      LogicalPlan plan = optimized.plan();
      assertEquals(Planner.plan(statement).encodeJoin(), plan.encodeJoin());
      assertTrue(plan.estimates().isEmpty());
      String trace = optimized.trace().render();
      assertTrue(trace.startsWith("statistics missing\n"), trace);
      assertTrue(trace.contains("statistics missing: reference join order kept"), trace);
      assertTrue(trace.contains("statistics missing: no estimates attached"), trace);
      switch (query) {
        case 5 -> assertTrue(first(plan.root(), Distinct.class).limit().isPresent(), trace);
        case 11 -> assertTrue(first(plan.root(), OrderBy.class).topK(), trace);
        default -> assertTrue(first(plan.root(), Aggregate.class).child() instanceof Limit, trace);
      }
    }
  }

  @Test
  void staleStatisticsAreIgnoredAndReported() {
    BoundStatement statement = PlanEquivalenceTest.bound(3);
    PlannerStatistics stale = TestStatistics.of(BenchmarkOptimizationTest.graph(statement, 3, 1));
    OptimizedPlan withStale =
        Optimizer.optimize(statement, Optional.of(stale), TestStatistics.SNAPSHOT + 1);
    OptimizedPlan without =
        Optimizer.optimize(statement, Optional.empty(), TestStatistics.SNAPSHOT + 1);
    assertEquals(without.plan(), withStale.plan());
    assertEquals(without.plan().explain(), withStale.plan().explain());
    String trace = withStale.trace().render();
    assertTrue(
        trace.startsWith("statistics stale: collected for snapshot 17, optimizing snapshot 18\n"),
        trace);
    assertTrue(trace.contains("primary-key index mode unknown"), trace);
  }

  @Test
  void aDistinctValueEntryStatesItsSource() {
    assertEquals(StatisticsSource.NATIVE, DistinctValues.estimated(4).source());
    assertEquals(StatisticsSource.HEURISTIC, DistinctValues.withoutHyperLogLog().source());
    assertThrows(
        IllegalArgumentException.class,
        () -> new DistinctValues(OptionalLong.empty(), StatisticsSource.NATIVE));
    assertThrows(
        IllegalArgumentException.class,
        () -> new DistinctValues(OptionalLong.of(4), StatisticsSource.HEURISTIC));
  }

  @Test
  void partialStatisticsUseTheNativeFallbacksAndReportThem() {
    BoundStatement statement =
        PlannerFixtures.bind(
            "MATCH (p:Person) WHERE p.lastName = \"A\" AND p.gender = \"m\" RETURN p.firstName");
    PlannerStatistics partial =
        new StatisticsBuilder().node("Person", 1000, "lastName", null).build();
    DistinctValues lastName =
        partial.nodeTables().values().iterator().next().distinctValues().values().iterator().next();
    assertEquals(StatisticsSource.HEURISTIC, lastName.source());
    assertEquals(OptionalLong.empty(), lastName.estimate());
    OptimizedPlan optimized =
        Optimizer.optimize(statement, Optional.of(partial), TestStatistics.SNAPSHOT);
    LogicalPlan plan = optimized.plan();
    String trace = optimized.trace().render();
    assertTrue(trace.contains("heuristic: p.lastName: no HyperLogLog"), trace);
    assertTrue(
        trace.contains(
            "heuristic: equality EQUALS(p.gender,m): no distinct count, selectivity 0.01"),
        trace);
    // gender (1000 * 0.01 = 10) is applied below lastName (1000 / max(1, 0) = 1000).
    Filter top = first(plan.root(), Filter.class);
    assertTrue(top.predicate().render().contains("lastName"), plan.explain());
    assertTrue(((Filter) top.child()).predicate().render().contains("gender"), plan.explain());
    int topId = plan.operatorId(top);
    assertEquals(10, plan.estimates().orElseThrow().cardinality(topId));
    assertEquals(10, plan.estimates().orElseThrow().cardinality(topId + 1));
  }
}
