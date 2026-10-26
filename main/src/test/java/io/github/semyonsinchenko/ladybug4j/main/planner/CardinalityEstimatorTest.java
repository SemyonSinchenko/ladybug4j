package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.optimizer.CardinalityEstimator;
import io.github.semyonsinchenko.ladybug4j.optimizer.CardinalityEstimator.Mode;
import io.github.semyonsinchenko.ladybug4j.optimizer.NativeCostModel;
import io.github.semyonsinchenko.ladybug4j.optimizer.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.planner.CanonicalRetention;
import io.github.semyonsinchenko.ladybug4j.planner.JoinOrderEnumerator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Aggregate;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.CrossProduct;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Extend;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Filter;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Intersect;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Limit;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import org.junit.jupiter.api.Test;

/**
 * Native estimator and cost formulas evaluated by hand with fixed statistics (task 4.3): node
 * scans, filters, extensions in planner and final mode, node-ID hash joins, intersections, cross
 * products, aggregates, limits, and saturation instead of overflow.
 */
class CardinalityEstimatorTest {

  private static PlannerStatistics statistics() {
    return new StatisticsBuilder()
        .node("Person", 1000, "firstName", 40, "gender", 2, "lastName", null)
        .node("Tag", 300)
        .node("Comment", 5000)
        .node("Place", 50)
        .rel("knows", 5000, 900, 40, 800, 30)
        .rel("personIsLocatedIn", 1500, 1000, 1, 50, 60)
        .rel("hasInterest", 2000, 700, 9, 250, 30)
        .build();
  }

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

  private static CardinalityEstimator estimator(BoundStatement statement, Mode mode) {
    return CardinalityEstimator.of(statement, statistics(), mode);
  }

  @Test
  void scansAndFilters() {
    BoundStatement statement =
        PlannerFixtures.bind(
            "MATCH (p:Person) WHERE p.firstName = \"A\" AND p.gender <> \"x\" AND p.ID = 3"
                + " AND p.lastName = \"B\" RETURN p.firstName");
    CardinalityEstimator estimator = estimator(statement, Mode.FINAL);
    LogicalOperator root = Planner.plan(statement).root();
    ScanNodeTable scan = first(root, ScanNodeTable.class);
    assertEquals(1000, estimator.cardinality(scan));
    assertEquals(0, estimator.cost(scan));
    Filter filter = first(root, Filter.class);
    // 1000 / NDV 40 = 25, then integer division and selectivities per conjunct.
    assertEquals(25, estimator.filterCardinality(1000, conjunct(root, "firstName")));
    assertEquals(100, estimator.filterCardinality(1000, conjunct(root, "gender")));
    assertEquals(1, estimator.filterCardinality(1000, conjunct(root, ".ID")));
    // A column without HyperLogLog counts 0 distinct values, raised to 1.
    assertEquals(1000, estimator.filterCardinality(1000, conjunct(root, "lastName")));
    assertEquals(0, estimator.cost(filter));
    BoundStatement noCount =
        PlannerFixtures.bind("MATCH (t:Tag) WHERE t.name = \"N\" RETURN t.url");
    // A property with no distinct count at all: native selectivity 0.01, truncated.
    CardinalityEstimator tags = estimator(noCount, Mode.FINAL);
    assertEquals(3, tags.filterCardinality(300, conjunct(Planner.plan(noCount).root(), "name")));
    assertEquals(1, tags.filterCardinality(99, conjunct(Planner.plan(noCount).root(), "name")));
    assertTrue(
        tags.heuristics().first().contains("selectivity 0.01"), tags.heuristics().toString());
  }

  private static io.github.semyonsinchenko.ladybug4j.binder.BoundExpression conjunct(
      LogicalOperator root, String property) {
    for (LogicalOperator current = root; ; current = current.children().getFirst()) {
      if (current instanceof Filter filter && filter.predicate().render().contains(property)) {
        return filter.predicate();
      }
    }
  }

  @Test
  void extensionsInPlannerAndFinalMode() {
    BoundStatement statement =
        PlannerFixtures.bind("MATCH (p:Person)-[:knows]->(q:Person) RETURN p.firstName");
    LogicalOperator root = Planner.plan(statement).root();
    Extend extend = first(root, Extend.class);
    CardinalityEstimator planning = estimator(statement, Mode.PLANNING);
    CardinalityEstimator last = estimator(statement, Mode.FINAL);
    assertEquals(5.0, planning.extensionRate(extend));
    // Planner: input cardinality kept; cost = child cost + child cardinality + rate * input.
    assertEquals(1000, planning.cardinality(extend));
    assertEquals(0 + 1000 + 5000, planning.cost(extend));
    // CardinalityUpdater: rate times input.
    assertEquals(5000, last.cardinality(extend));
    assertEquals(6000, last.cost(extend));

    BoundStatement unique =
        PlannerFixtures.bind("MATCH (p:Person)-[:personIsLocatedIn]->(l:Place) RETURN p.firstName");
    Extend located = first(Planner.plan(unique).root(), Extend.class);
    // 1500 rows / 1000 persons = 1.5, capped at 1 because every person has at most one place.
    assertEquals(1.0, estimator(unique, Mode.FINAL).extensionRate(located));
  }

  @Test
  void hashJoinCostsTheBuildPenalty() {
    BoundStatement statement =
        PlannerFixtures.bind(
            "MATCH (p:Person)-[:knows]->(q:Person) RETURN p.firstName, q.firstName");
    LogicalPlan plan = Planner.plan(statement);
    HashJoin join = first(plan.root(), HashJoin.class);
    assertEquals("HJ(q._ID){E(q)S(p)}{S(q)}", plan.encodeJoin());
    CardinalityEstimator last = estimator(statement, Mode.FINAL);
    // probe 5000 x flat build 1000 / dom(q) 1000.
    assertEquals(5000, last.cardinality(join));
    // probe cost 6000 + build cost 0 + probe 5000 + output 5000 + 2 x build 1000.
    assertEquals(6000 + 5000 + 5000 + 2000, last.cost(join));
    CardinalityEstimator planning = estimator(statement, Mode.PLANNING);
    assertEquals(1000, planning.cardinality(join));
    assertEquals(6000 + 1000 + 1000 + 2000, planning.cost(join));
    assertEquals(planning.cost(join), new NativeCostModel(planning).cost(join));
  }

  @Test
  void intersectionTakesTheSmallerFormula() {
    BoundStatement statement = PlanEquivalenceTest.bound(30);
    CardinalityEstimator last = CardinalityEstimator.of(statement, statistics(), Mode.FINAL);
    Intersect intersect = null;
    for (LogicalOperator plan :
        JoinOrderEnumerator.enumerate(statement, new CanonicalRetention()).getFirst().plans()) {
      intersect = first(plan, Intersect.class);
      if (intersect != null) {
        break;
      }
    }
    long probe = last.cardinality(intersect.probe());
    long numerator = probe;
    long cost = last.cost(intersect.probe()) + probe;
    for (LogicalOperator build : intersect.builds()) {
      numerator *= last.cardinality(build);
      cost += last.cost(build);
    }
    long denominator = 1;
    for (var key : intersect.keyNodeIds()) {
      denominator *= key.uniqueName().contains("creator") ? 1000 : 5000;
    }
    long expected = Math.max(1, Math.min((long) (probe * 0.1), numerator / denominator));
    assertEquals(expected, last.cardinality(intersect));
    assertEquals(cost, last.cost(intersect));
  }

  @Test
  void crossProductsAggregatesAndLimits() {
    BoundStatement statement =
        PlannerFixtures.bind("MATCH (p:Person), (t:Tag) RETURN p.gender, COUNT(*) LIMIT 7");
    LogicalOperator root = Planner.plan(statement).root();
    CardinalityEstimator last = estimator(statement, Mode.FINAL);
    CrossProduct crossProduct = first(root, CrossProduct.class);
    assertEquals(300_000, last.cardinality(crossProduct));
    assertEquals(1000 + 300, last.cost(crossProduct), "probe plus build, no child cost");
    Aggregate aggregate = first(root, Aggregate.class);
    assertEquals(2, last.cardinality(aggregate), "min(NDV(gender), input)");
    assertEquals(7, last.cardinality(first(root, Limit.class)));
    BoundStatement keyless = PlannerFixtures.bind("MATCH (p:Person) RETURN COUNT(*)");
    assertEquals(
        1,
        estimator(keyless, Mode.FINAL)
            .cardinality(first(Planner.plan(keyless).root(), Aggregate.class)));
    BoundStatement unknown = PlannerFixtures.bind("MATCH (t:Tag) RETURN t.name, COUNT(*)");
    assertEquals(
        300,
        estimator(unknown, Mode.FINAL)
            .cardinality(first(Planner.plan(unknown).root(), Aggregate.class)),
        "a key without a domain keeps the input");
  }

  @Test
  void estimatesSaturateInsteadOfOverflowing() {
    long huge = Long.MAX_VALUE / 2;
    PlannerStatistics statistics =
        new StatisticsBuilder()
            .node("Person", huge)
            .node("Tag", huge)
            .rel("knows", Long.MAX_VALUE, 1, Long.MAX_VALUE, 1, Long.MAX_VALUE)
            .build();
    BoundStatement cross = PlannerFixtures.bind("MATCH (p:Person), (t:Tag) RETURN p.ID, t.ID");
    CardinalityEstimator last = CardinalityEstimator.of(cross, statistics, Mode.FINAL);
    CrossProduct crossProduct = first(Planner.plan(cross).root(), CrossProduct.class);
    assertEquals(Long.MAX_VALUE, last.cardinality(crossProduct));
    assertEquals(Long.MAX_VALUE - 1, last.cost(crossProduct));
    BoundStatement join =
        PlannerFixtures.bind(
            "MATCH (p:Person)-[:knows]->(q:Person) RETURN p.firstName, q.firstName");
    LogicalPlan plan = Planner.plan(join);
    for (Mode mode : Mode.values()) {
      CardinalityEstimator estimator = CardinalityEstimator.of(join, statistics, mode);
      for (LogicalOperator operator : plan.operators()) {
        assertTrue(estimator.cardinality(operator) >= 0, mode + " " + operator.type());
        assertTrue(estimator.cost(operator) >= 0, mode + " " + operator.type());
      }
      assertEquals(Long.MAX_VALUE, estimator.cost(plan.root()), mode.name());
    }
  }
}
