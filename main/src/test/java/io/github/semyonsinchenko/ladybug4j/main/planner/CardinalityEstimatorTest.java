package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.ScalarFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.main.pipeline.PipelineFixture;
import io.github.semyonsinchenko.ladybug4j.optimizer.NativeCostModel;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizedPlan;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.CardinalityEstimator;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.CardinalityEstimator.Mode;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.planner.CanonicalRetention;
import io.github.semyonsinchenko.ladybug4j.planner.CostBasedRetention;
import io.github.semyonsinchenko.ladybug4j.planner.JoinOrderEnumerator;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Aggregate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.CrossProduct;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Extend;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Filter;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Intersect;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Limit;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.QueryPrimaryKeyLookup;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PlanEstimates;
import java.math.BigInteger;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Native estimator and cost formulas evaluated by hand with fixed statistics: node scans, filters,
 * extensions in planner and final mode, node-ID hash joins, intersections, cross products,
 * aggregates, limits, and saturation instead of overflow.
 */
class CardinalityEstimatorTest {

  private static PlannerStatistics statistics() {
    return statistics(1);
  }

  /** The fixed statistics with every row and node count multiplied by {@code scale}. */
  private static PlannerStatistics statistics(long scale) {
    return new StatisticsBuilder()
        .node("Person", 1000 * scale, "firstName", 40, "gender", 2, "lastName", null)
        .node("Tag", 300 * scale)
        .node("Comment", 5000 * scale)
        .node("Place", 50 * scale)
        .node("Post", 3000 * scale)
        .rel("knows", 5000 * scale, 900 * scale, 40, 800 * scale, 30)
        .rel("personIsLocatedIn", 1500 * scale, 1000 * scale, 1, 50 * scale, 60)
        .rel("hasInterest", 2000 * scale, 700 * scale, 9, 250 * scale, 30)
        .rel("commentHasCreator", 5000 * scale, 5000 * scale, 1, 900 * scale, 40)
        .rel("replyOfPost", 2000 * scale, 2000 * scale, 1, 1500 * scale, 6)
        .rel("postHasCreator", 3000 * scale, 3000 * scale, 1, 800 * scale, 20)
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

  private static io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression conjunct(
      LogicalOperator root, String property) {
    for (LogicalOperator current = root; ; current = current.children().getFirst()) {
      if (current instanceof Filter filter && filter.predicate().render().contains(property)) {
        return filter.predicate();
      }
    }
  }

  /** Person 1000 rows, ID in [100, 1100], birthday in days [0, 10000]; Tag ID single-valued 5. */
  private static PlannerStatistics rangeStatistics() {
    return new StatisticsBuilder()
        .node("Person", 1000, "firstName", 40)
        .range("Person", "ID", 100, 1100)
        .range("Person", "birthday", 0, 10000)
        .node("Tag", 300)
        .range("Tag", "ID", 5, 5)
        .build();
  }

  private static long rangeEstimate(String query) {
    BoundStatement statement = PlannerFixtures.bind(query);
    LogicalOperator root = Planner.plan(statement).root();
    Filter filter = first(root, Filter.class);
    CardinalityEstimator estimator =
        CardinalityEstimator.of(statement, rangeStatistics(), Mode.FINAL);
    long input = estimator.cardinality(first(root, ScanNodeTable.class));
    return estimator.filterCardinality(input, filter.predicate());
  }

  @Test
  void orderedComparisonsUseThePersistedRange() {
    // (max - c) / (max - min) for > and >=, (c - min) / (max - min) for < and <=, times 1000 rows.
    assertEquals(500, rangeEstimate("MATCH (p:Person) WHERE p.ID > 600 RETURN p.firstName"));
    assertEquals(500, rangeEstimate("MATCH (p:Person) WHERE p.ID >= 600 RETURN p.firstName"));
    assertEquals(250, rangeEstimate("MATCH (p:Person) WHERE p.ID < 350 RETURN p.firstName"));
    assertEquals(250, rangeEstimate("MATCH (p:Person) WHERE p.ID <= 350 RETURN p.firstName"));
    // (1100 - 601) / 1000 * 1000 rows = 499.0 in doubles.
    assertEquals(499, rangeEstimate("MATCH (p:Person) WHERE p.ID > 601 RETURN p.firstName"));
    // DATE literals compare as days since the epoch: 1970-04-11 is day 100.
    assertEquals(
        10,
        rangeEstimate(
            "MATCH (p:Person) WHERE p.birthday < date(\"1970-04-11\") RETURN p.firstName"));
  }

  @Test
  void aLiteralOnTheLeftMirrorsTheComparison() {
    assertEquals(500, rangeEstimate("MATCH (p:Person) WHERE 600 < p.ID RETURN p.firstName"));
    assertEquals(250, rangeEstimate("MATCH (p:Person) WHERE 350 >= p.ID RETURN p.firstName"));
  }

  @Test
  void rangeSelectivityIsClampedAndAtLeastOneRow() {
    assertEquals(1, rangeEstimate("MATCH (p:Person) WHERE p.ID > 5000 RETURN p.firstName"));
    assertEquals(1000, rangeEstimate("MATCH (p:Person) WHERE p.ID < 5000 RETURN p.firstName"));
    assertEquals(1000, rangeEstimate("MATCH (p:Person) WHERE p.ID >= 100 RETURN p.firstName"));
  }

  @Test
  void aSingleValuedColumnDecidesThePredicate() {
    assertEquals(300, rangeEstimate("MATCH (t:Tag) WHERE t.ID > 4 RETURN t.name"));
    assertEquals(300, rangeEstimate("MATCH (t:Tag) WHERE t.ID >= 5 RETURN t.name"));
    assertEquals(1, rangeEstimate("MATCH (t:Tag) WHERE t.ID > 5 RETURN t.name"));
    assertEquals(1, rangeEstimate("MATCH (t:Tag) WHERE t.ID < 5 RETURN t.name"));
  }

  @Test
  void withoutARangeTheFixedSelectivityStays() {
    // STRING literals have no range domain: the fixed 0.1 applies.
    assertEquals(
        100, rangeEstimate("MATCH (p:Person) WHERE p.firstName > \"A\" RETURN p.firstName"));
    assertEquals(30, rangeEstimate("MATCH (t:Tag) WHERE t.name > \"A\" RETURN t.name"));
    // An equality never uses the range.
    assertEquals(
        25, rangeEstimate("MATCH (p:Person) WHERE p.firstName = \"A\" RETURN p.firstName"));
  }

  @Test
  void aCastWrappedPropertyUsesItsRange() {
    BoundStatement statement =
        PlannerFixtures.bind("MATCH (p:Person) WHERE p.ID > 600 RETURN p.firstName");
    LogicalOperator root = Planner.plan(statement).root();
    ScalarFunctionExpression comparison =
        (ScalarFunctionExpression) first(root, Filter.class).predicate();
    BoundExpression castComparison = CastExpressions.castLeftOperand(comparison);
    CardinalityEstimator estimator =
        CardinalityEstimator.of(statement, rangeStatistics(), Mode.FINAL);
    assertEquals(500, estimator.filterCardinality(1000, castComparison));
  }

  @Test
  void averageDegreeIsTheVisibleDegreeOverActiveBoundNodes() {
    // csr-deletes-db dr forward at v0.22.1: 12 visible relationships over 5 bound nodes.
    assertEquals(2.4, new PlannerStatistics.DirectionStatistics(12, 5, 6).avgDegree());
    assertEquals(1.5, new PlannerStatistics.DirectionStatistics(12, 8, 3).avgDegree());
    assertEquals(0.0, new PlannerStatistics.DirectionStatistics(0, 0, 0).avgDegree());
  }

  @Test
  void aLookupJoinCostsTheOuterCostPlusItsProbes() {
    BoundStatement statement =
        PlannerFixtures.bind(
            "MATCH (c:Comment)-[:commentHasCreator]->(p:Person) WHERE c.ID = 1 RETURN p.firstName");
    CardinalityEstimator planning = estimator(statement, Mode.PLANNING);
    NativeCostModel model = new NativeCostModel(planning);
    QueryPrimaryKeyLookup lookup = null;
    for (LogicalOperator plan :
        JoinOrderEnumerator.enumerate(statement, new CostBasedRetention(model), model)
            .getFirst()
            .plans()) {
      lookup = lookup != null ? lookup : first(plan, QueryPrimaryKeyLookup.class);
    }
    assertTrue(lookup != null, "a lookup join is offered");
    // Outer: Filter(c.ID = 1) is one row, extended at rate 1 (cost 0 + 1 + 1); one probe.
    assertEquals(1, planning.cardinality(lookup));
    assertEquals(2 + 1, planning.cost(lookup));
    assertEquals(planning.cost(lookup.child()) + 1, model.cost(lookup));
    // The chosen plan is the lookup: the hash join would pay the build penalty over 1000 persons.
    LogicalPlan chosen =
        Optimizer.optimize(statement, Optional.of(statistics()), TestStatistics.SNAPSHOT).plan();
    QueryPrimaryKeyLookup mapped = first(chosen.root(), QueryPrimaryKeyLookup.class);
    assertTrue(mapped != null && first(chosen.root(), HashJoin.class) == null, chosen.explain());
    PlanEstimates estimates = chosen.estimates().orElseThrow();
    assertEquals(
        estimates.cardinality(chosen.operatorId(mapped.child())),
        estimates.cardinality(chosen.operatorId(mapped)),
        "the final estimate copies the child's");
  }

  @Test
  void theFanOutUncertaintyIsTheWorstMaximumToAverageDegree() {
    BoundStatement statement =
        PlannerFixtures.bind("MATCH (p:Person)-[:knows]->(q:Person) RETURN q.firstName");
    Extend extend = first(Planner.plan(statement).root(), Extend.class);
    // knows forward: 5000 rows over 900 bound persons, maximum degree 40.
    assertEquals(
        40 / (5000.0 / 900),
        estimator(statement, Mode.PLANNING).extendFanoutUncertainty(extend).getAsDouble(),
        1e-12);
    PlannerStatistics empty =
        new StatisticsBuilder().node("Person", 1000).rel("knows", 0, 0, 0, 0, 0).build();
    assertTrue(
        CardinalityEstimator.of(statement, empty, Mode.PLANNING)
            .extendFanoutUncertainty(extend)
            .isEmpty(),
        "no relationship in the direction fails closed");
    PlannerStatistics none = new StatisticsBuilder().node("Person", 1000).build();
    assertTrue(
        CardinalityEstimator.of(statement, none, Mode.PLANNING)
            .extendFanoutUncertainty(extend)
            .isEmpty(),
        "no degree statistics fails closed");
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
    assertTrue(probe > 1 && expected > 1, "query 30's tables have statistics: " + probe);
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
    // Planning caps the child's cardinality at the limit; a limit above it keeps the child's.
    assertEquals(2, estimator(statement, Mode.PLANNING).cardinality(first(root, Limit.class)));
    BoundStatement topK =
        PlannerFixtures.bind("MATCH (p:Person), (t:Tag) RETURN p.id ORDER BY p.id SKIP 3 LIMIT 7");
    LogicalOperator topKRoot = Planner.plan(topK).root();
    assertEquals(7, estimator(topK, Mode.PLANNING).cardinality(first(topKRoot, Limit.class)));
    assertEquals(7, estimator(topK, Mode.FINAL).cardinality(first(topKRoot, Limit.class)));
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

  /**
   * The final plan of {@code query} with {@link #statistics()}, joined as the cost model chooses.
   */
  private static OptimizedPlan optimized(String query) {
    PlannerStatistics statistics = statistics();
    return Optimizer.optimize(
        PlannerFixtures.bind(query), Optional.of(statistics), statistics.snapshotId());
  }

  /** The attached cardinality and cost of the first operator of {@code type} in plan order. */
  private static long[] estimate(LogicalPlan plan, LogicalOperatorType type) {
    PlanEstimates estimates = plan.estimates().orElseThrow();
    for (int id = 0; id < plan.operators().size(); id++) {
      if (plan.operator(id).type() == type) {
        return new long[] {estimates.cardinality(id), estimates.cost(id)};
      }
    }
    throw new AssertionError("no " + type + " in\n" + plan.explain());
  }

  private static void assertEstimate(
      long cardinality, long cost, LogicalPlan plan, LogicalOperatorType type) {
    assertArrayEquals(
        new long[] {cardinality, cost}, estimate(plan, type), type + "\n" + plan.explain());
  }

  /**
   * End to end through {@link Optimizer#optimize}: every operator of the final plan carries the
   * native cost formulas evaluated by hand over the final (CardinalityUpdater) cardinalities, and
   * the root carries the whole plan's. Native keeps only the planner-time plan cost, which the
   * join-order trace line reports; the final costs are a recorded Ladybug4j divergence.
   */
  @Test
  void finalPlanCostsAreTheNativeFormulasOverFinalCardinalities() {
    LogicalPlan scan = optimized("MATCH (p:Person) RETURN p.firstName").plan();
    assertEstimate(1000, 0, scan, LogicalOperatorType.SCAN_NODE_TABLE);
    assertEquals(0, scan.estimates().orElseThrow().cost(0), "a scan plan costs nothing");

    // 1000 persons at rate 5000 / 1000 = 5: 5000 rows, cost 0 + 1000 + 5000.
    LogicalPlan extend =
        optimized("MATCH (p:Person)-[:knows]->(q:Person) RETURN p.firstName").plan();
    assertEstimate(5000, 6000, extend, LogicalOperatorType.EXTEND);
    assertEquals(6000, extend.estimates().orElseThrow().cost(0));

    // Probe extend (5000 rows, cost 6000) joined with the scan of q (1000 rows, cost 0):
    // 5000 x 1000 / dom(q) 1000 = 5000 rows; cost 6000 + 0 + 5000 + 5000 + 2 x 1000 = 18000.
    OptimizedPlan joined =
        optimized("MATCH (p:Person)-[:knows]->(q:Person) RETURN p.firstName, q.firstName");
    assertEstimate(5000, 18000, joined.plan(), LogicalOperatorType.HASH_JOIN);
    assertEquals(18000, joined.plan().estimates().orElseThrow().cost(0));
    String trace = joined.trace().render();
    // Planner time: the extension keeps 1000 rows, so 6000 + 0 + 1000 + 1000 + 2 x 1000.
    assertTrue(trace.contains("cost 10000, HJ(q._ID)"), trace);
    assertTrue(trace.contains("root cost 18000"), trace);

    // 1000 x 300 rows; the cost is probe plus build cardinality, without child costs.
    LogicalPlan cross = optimized("MATCH (p:Person), (t:Tag) RETURN p.gender, t.name").plan();
    assertEstimate(300_000, 1300, cross, LogicalOperatorType.CROSS_PRODUCT);
    assertEquals(1300, cross.estimates().orElseThrow().cost(0));

    // A literal limit estimates its count on the final plan and adds no cost.
    LogicalPlan limited = optimized("MATCH (p:Person) RETURN p.firstName LIMIT 7").plan();
    assertEstimate(7, 0, limited, LogicalOperatorType.LIMIT);
    // Native sets LIMIT 0 to its count, the one estimate below one; the default sequence folds
    // such a limit away (EmptyLimitFolding), so the estimate is checked without that step.
    PlannerStatistics statistics = statistics();
    LogicalPlan empty =
        Optimizer.optimize(
                PlannerFixtures.bind("MATCH (p:Person) RETURN p.firstName LIMIT 0"),
                Optional.of(statistics),
                statistics.snapshotId(),
                PipelineFixture.keepingZeroLimits())
            .plan();
    assertEstimate(0, 0, empty, LogicalOperatorType.LIMIT);
  }

  @Test
  void finalIntersectionCostIsTheNativeFormula() {
    BoundStatement statement =
        PlannerFixtures.bind(
            "MATCH (a:Person)-[:knows]->(b:Person)-[:knows]->(c:Person), (a)-[:knows]->(c)"
                + " RETURN COUNT(*)");
    LogicalOperator graphPlan = null;
    for (LogicalOperator candidate :
        JoinOrderEnumerator.enumerate(statement, new CanonicalRetention()).getFirst().plans()) {
      if (first(candidate, Intersect.class) != null) {
        graphPlan = candidate;
        break;
      }
    }
    PlannerStatistics statistics = statistics();
    LogicalPlan plan =
        Optimizer.optimize(
                statement,
                Optional.of(statistics),
                statistics.snapshotId(),
                PassSequence.nativeOrder()
                    .replace("JoinOrder", NativeEstimateParityTest.forced(List.of(graphPlan))))
            .plan();
    assertEquals("I(b._ID){E(c)S(a)}{E(b)S(a)}{E(b)S(c)}", plan.encodeJoin());
    // Probe a -> c and builds a -> b and c <- b each extend 1000 persons at rate 5:
    // 5000 rows at cost 0 + 1000 + 5000 = 6000.
    assertEstimate(5000, 6000, plan, LogicalOperatorType.EXTEND);
    // min(5000 x 0.1, 5000 x 5000 x 5000 / (dom(a) 1000 x dom(c) 1000)) = min(500, 125000);
    // cost: probe cost 6000 + probe 5000 + build costs 6000 + 6000.
    assertEstimate(500, 23000, plan, LogicalOperatorType.INTERSECT);
    assertEstimate(1, 23000, plan, LogicalOperatorType.AGGREGATE);
    assertEquals(23000, plan.estimates().orElseThrow().cost(0));
  }

  @Test
  void joinQuotientsOfOverflowingProductsAreExact() {
    long persons = 1L << 40;
    PlannerStatistics statistics =
        new StatisticsBuilder()
            .node("Person", persons)
            .rel("knows", 1L << 50, persons, 2048, persons, 2048)
            .build();
    BoundStatement join =
        PlannerFixtures.bind(
            "MATCH (p:Person)-[:knows]->(q:Person) RETURN p.firstName, q.firstName");
    HashJoin hashJoin = first(Planner.plan(join).root(), HashJoin.class);
    CardinalityEstimator last = CardinalityEstimator.of(join, statistics, Mode.FINAL);
    // probe 2^50 x flat build 2^40 overflows; divided by dom(q) 2^40 it is 2^50 again.
    assertEquals(1L << 50, last.cardinality(hashJoin.probe()));
    assertEquals(1L << 50, last.cardinality(hashJoin));

    long scale = 1L << 20;
    BoundStatement triangle =
        PlannerFixtures.bind(
            "MATCH (a:Person)-[:knows]->(b:Person)-[:knows]->(c:Person), (a)-[:knows]->(c)"
                + " RETURN COUNT(*)");
    CardinalityEstimator scaled = CardinalityEstimator.of(triangle, statistics(scale), Mode.FINAL);
    Intersect intersect = null;
    for (LogicalOperator plan :
        JoinOrderEnumerator.enumerate(triangle, new CanonicalRetention()).getFirst().plans()) {
      intersect = first(plan, Intersect.class);
      if (intersect != null) {
        break;
      }
    }
    long probe = scaled.cardinality(intersect.probe());
    BigInteger numerator = BigInteger.valueOf(probe);
    for (LogicalOperator build : intersect.builds()) {
      numerator = numerator.multiply(BigInteger.valueOf(scaled.cardinality(build)));
    }
    BigInteger denominator = BigInteger.ONE;
    for (int i = 0; i < intersect.keyNodeIds().size(); i++) {
      denominator = denominator.multiply(BigInteger.valueOf(1000 * scale));
    }
    assertTrue(numerator.bitLength() >= Long.SIZE, "the build product overflows");
    long independent = numerator.divide(denominator).longValueExact();
    // Probe and builds extend 2^20 x 1000 persons at rate 5; min(probe x 0.1, independent).
    assertEquals(5000 * scale, probe);
    assertEquals(Math.min((long) (probe * 0.1), independent), scaled.cardinality(intersect));
    assertEquals(500 * scale, scaled.cardinality(intersect));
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
