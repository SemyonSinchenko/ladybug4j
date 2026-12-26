package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.optimizer.NativeCostModel;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.CardinalityEstimator;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.planner.CostBasedRetention;
import io.github.semyonsinchenko.ladybug4j.planner.EnumeratedPlans;
import io.github.semyonsinchenko.ladybug4j.planner.JoinOrderEnumerator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Intersect;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Cost-based enumeration offers intersections where native's DP drops them: a wide query whose
 * levels fill with one-relationship hash joins, and an intersection whose build must start at the
 * endpoint that the one-relationship subgraph's retention did not keep.
 */
class IntersectionEnumerationTest {

  /** The recorded LSQB q3 shape: three located persons in one country closing a knows triangle. */
  private static final String WIDE_CYCLE =
      "MATCH (country:Place) MATCH (person1:Person)-[:personIsLocatedIn]->(city1:Place)"
          + "-[:isPartOf]->(country) MATCH (person2:Person)-[:personIsLocatedIn]->(city2:Place)"
          + "-[:isPartOf]->(country) MATCH (person3:Person)-[:personIsLocatedIn]->(city3:Place)"
          + "-[:isPartOf]->(country) MATCH (person1)-[:knows]->(person2)-[:knows]->(person3)"
          + "-[:knows]->(person1) RETURN count(*) AS count;";

  /** Every intersection on a directed triangle needs one forward and one backward build. */
  private static final String DIRECTED_TRIANGLE =
      "MATCH (a:Person)-[:knows]->(b:Person)-[:knows]->(c:Person)-[:knows]->(a)"
          + " RETURN count(*) AS count;";

  @Test
  void aWideCycleKeepsItsIntersectionsWhenItsLevelsFill() {
    EnumeratedPlans plans = enumerate(WIDE_CYCLE);
    assertTrue(
        plans.truncatedPerLevel().stream().anyMatch(count -> count > 0),
        "the shape must fill a level: " + plans.truncatedPerLevel());
    assertTrue(intersections(plans) > 0, "no complete plan intersects");
  }

  @Test
  void aDirectedTriangleClosesThroughAnIntersection() {
    assertTrue(intersections(enumerate(DIRECTED_TRIANGLE)) > 0, "no complete plan intersects");
  }

  private static EnumeratedPlans enumerate(String query) {
    MemoryGovernor governor = new MemoryGovernor(256L << 20, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("intersection-enumeration", ScopeRole.QUERY);
        OptimizerFixtureDatabase database = NativeFixtures.optimizerDatabase(governor, scope)) {
      BoundStatement statement = database.bind(query);
      PlannerStatistics statistics = database.collector.collect(statement);
      NativeCostModel model =
          new NativeCostModel(
              CardinalityEstimator.of(statement, statistics, CardinalityEstimator.Mode.PLANNING));
      List<EnumeratedPlans> all =
          JoinOrderEnumerator.enumerate(statement, new CostBasedRetention(model), model);
      assertEquals(1, all.size(), "one connected query graph");
      return all.getFirst();
    }
  }

  private static int intersections(EnumeratedPlans plans) {
    int count = 0;
    for (LogicalOperator plan : plans.plans()) {
      if (intersect(plan) != null) {
        count++;
      }
    }
    return count;
  }

  private static Intersect intersect(LogicalOperator operator) {
    if (operator instanceof Intersect intersect) {
      return intersect;
    }
    for (LogicalOperator child : operator.children()) {
      Intersect found = intersect(child);
      if (found != null) {
        return found;
      }
    }
    return null;
  }
}
