package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.optimizer.NativeCostModel;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizedPlan;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.CardinalityEstimator;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.CardinalityEstimator.Mode;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.planner.CanonicalRetention;
import io.github.semyonsinchenko.ladybug4j.planner.JoinOrderEnumerator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ExpressionsScan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Flatten;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Intersect;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The rule {@code MaskedClosingBuilds}, on by default (optimizer rules spec "Masked closing builds
 * rule"): native's costs with the build of a two-key closing join that probe-to-build masks would
 * filter counted at the share its probe names, plus the probe's flat key tuples; masked
 * intersection builds credited alike; the same credit in the hash-join gate; native's costs for a
 * probe that reads an earlier query part and for joins on one key; a plan the rule changes; and
 * equal rows with the rule on and off.
 */
@Timeout(300)
class MaskedClosingBuildsTest {

  private static final String TAG_CYCLE =
      "MATCH (t:Tag)<-[:hasInterest]-(p:Person)-[:knows]->(q:Person)-[:hasInterest]->(t)"
          + " WHERE p.firstName = \"Ann\" RETURN count(*)";

  private static final PassSequence ON = PlannerFixtures.nativeEstimateRules().sequence();
  private static final PassSequence OFF =
      PlannerFixtures.nativeEstimateRules().withOptOut("MaskedClosingBuilds").sequence();

  private static PlannerStatistics statistics() {
    return new StatisticsBuilder()
        .node("Person", 1000, "firstName", 40, "gender", 2)
        .node("Tag", 300)
        .node("Comment", 5000)
        .node("Place", 50)
        .node("Post", 3000)
        .rel("knows", 5000, 900, 40, 800, 30)
        .rel("personIsLocatedIn", 1500, 1000, 1, 50, 60)
        .rel("hasInterest", 2000, 700, 9, 250, 30)
        .rel("commentHasCreator", 5000, 5000, 1, 900, 40)
        .rel("replyOfPost", 2000, 2000, 1, 1500, 6)
        .rel("postHasCreator", 3000, 3000, 1, 800, 20)
        .build();
  }

  private static CardinalityEstimator planning(BoundStatement statement) {
    return CardinalityEstimator.of(statement, statistics(), Mode.PLANNING);
  }

  @Test
  void aMaskedClosingBuildCountsTheShareItsProbeNames() {
    BoundStatement statement = PlannerFixtures.bind(TAG_CYCLE);
    HashJoin join =
        (HashJoin)
            BatchByteCostModelTest.enumerated(
                statement, "HJ(q._ID,t._ID){E(q)E(t)Filter()S(p)}{E(t)S(q)}");
    CardinalityEstimator estimator = planning(statement);
    LogicalOperator probe = unflattened(join.probe());
    // The build scans 1000 persons q and extends them to 2000 interests; its penalty is 2 * 2000.
    // The filtered probe names 250 (q, t) tuples, a quarter of the persons.
    assertEquals(3000, estimator.cost(join.build()));
    assertEquals(2000, estimator.joinKeyTuples(join.build(), join.joinNodeIds()));
    assertEquals(250, estimator.joinKeyTuples(probe, join.joinNodeIds()));
    long nativeCost = new NativeCostModel(estimator).cost(join);
    assertEquals(7476, nativeCost);
    // Three quarters of build and penalty are saved, less the 250 accumulated probe tuples.
    double credit = (1 - 250 / 1000.0) * (3000 + 2 * 2000) - 250;
    assertEquals(Math.round(nativeCost - credit), new NativeCostModel(estimator, true).cost(join));
  }

  @Test
  void theScannedKeysDomainSetsTheShare() {
    BoundStatement statement = PlannerFixtures.bind(TAG_CYCLE);
    HashJoin join =
        (HashJoin)
            BatchByteCostModelTest.enumerated(
                statement, "HJ(q._ID,t._ID){E(q)E(t)Filter()S(p)}{E(q)S(t)}");
    CardinalityEstimator estimator = planning(statement);
    // The build scans the 300 tags; the probe's 250 tuples name 250 / 300 of them.
    assertEquals(2300, estimator.cost(join.build()));
    double credit = (1 - 250 / 300.0) * (2300 + 2 * 2000) - 250;
    assertEquals(
        Math.round(new NativeCostModel(estimator).cost(join) - credit),
        new NativeCostModel(estimator, true).cost(join));
  }

  @Test
  void maskedIntersectionBuildsCountTheShareTheirProbeNames() {
    BoundStatement statement = PlannerFixtures.bind(TAG_CYCLE);
    Intersect intersect =
        (Intersect)
            BatchByteCostModelTest.enumerated(
                statement, "I(q._ID){E(t)Filter()S(p)}{E(q)S(p)}{E(q)S(t)}");
    CardinalityEstimator estimator = planning(statement);
    LogicalOperator probe = unflattened(intersect.probe());
    PropertyExpression p =
        ((ScanNodeTable) rootScan(intersect.builds().get(0))).node().internalId();
    PropertyExpression t =
        ((ScanNodeTable) rootScan(intersect.builds().get(1))).node().internalId();
    // The filtered probe names 25 of the 1000 persons p and 50 of the 300 tags t. The build from p
    // scans the persons and extends them along 5000 knows edges; the build from t scans the tags
    // and extends them along 2000 interests. Intersection builds carry no build penalty.
    assertEquals(25, estimator.joinKeyTuples(probe, List.of(p)));
    assertEquals(50, estimator.joinKeyTuples(probe, List.of(t)));
    assertEquals(6000, estimator.cost(intersect.builds().get(0)));
    assertEquals(2300, estimator.cost(intersect.builds().get(1)));
    long nativeCost = new NativeCostModel(estimator).cost(intersect);
    assertEquals(8425, nativeCost);
    // Each build keeps the share its key's domain is named by, and the accumulated probe is paid
    // once: its 50 key tuples.
    double credit = (1 - 25 / 1000.0) * 6000 + (1 - 50 / 300.0) * 2300 - 50;
    assertEquals(
        Math.round(nativeCost - credit), new NativeCostModel(estimator, true).cost(intersect));
  }

  private static LogicalOperator rootScan(LogicalOperator plan) {
    LogicalOperator current = plan;
    while (current instanceof Flatten || current instanceof LogicalOperator.Extend) {
      current = current.children().getFirst();
    }
    return current;
  }

  @Test
  void theHashJoinGateReadsTheSameCredit() {
    BoundStatement statement = PlannerFixtures.bind(TAG_CYCLE);
    HashJoin join =
        (HashJoin)
            BatchByteCostModelTest.enumerated(
                statement, "HJ(q._ID,t._ID){E(q)E(t)Filter()S(p)}{E(t)S(q)}");
    CardinalityEstimator estimator = planning(statement);
    NativeCostModel nativeModel = new NativeCostModel(estimator);
    NativeCostModel masked = new NativeCostModel(estimator, true);
    LogicalOperator probe = unflattened(join.probe());
    // Native's gate reads the candidate before the join flattens its inputs, so it is below the
    // joined plan's cost; the credit is the same in both.
    assertEquals(
        nativeModel.cost(join) - masked.cost(join),
        nativeModel.hashJoinCandidateCost(probe, join.build(), join.joinNodeIds())
            - masked.hashJoinCandidateCost(probe, join.build(), join.joinNodeIds()));
  }

  @Test
  void aProbeReadingAnEarlierPartKeepsNativesPlan() {
    // An optional leg closing a cycle between two nodes of the first part: its probe reads the
    // part's rows, whose estimate is native's cap, so its closing joins keep native's costs.
    BoundStatement statement =
        PlannerFixtures.bind(
            "MATCH (p:Person)-[:knows]->(q:Person) WHERE p.firstName = \"Ann\""
                + " OPTIONAL MATCH (p)<-[:commentHasCreator]-(c:Comment)-[:replyOfPost]->(m:Post)"
                + "-[:postHasCreator]->(q)"
                + " RETURN count(*)");
    OptimizedPlan on =
        Optimizer.optimize(statement, Optional.of(statistics()), TestStatistics.SNAPSHOT, ON);
    OptimizedPlan off =
        Optimizer.optimize(statement, Optional.of(statistics()), TestStatistics.SNAPSHOT, OFF);
    assertTrue(contains(on.plan().root(), ExpressionsScan.class), on.plan().encodeJoin());
    assertEquals(off.plan().encodeJoin(), on.plan().encodeJoin());
  }

  @Test
  void joinsOnOneKeyKeepNativesCosts() {
    BoundStatement statement =
        PlannerFixtures.bind(
            "MATCH (p:Person)-[:knows]->(q:Person)-[:hasInterest]->(t:Tag)"
                + " WHERE p.firstName = \"Ann\" RETURN t.ID");
    CardinalityEstimator estimator = planning(statement);
    NativeCostModel nativeModel = new NativeCostModel(estimator);
    NativeCostModel masked = new NativeCostModel(estimator, true);
    for (LogicalOperator plan :
        JoinOrderEnumerator.enumerate(statement, new CanonicalRetention()).getFirst().plans()) {
      assertEquals(nativeModel.cost(plan), masked.cost(plan));
    }
  }

  @Test
  void theRuleMovesTheSelectiveSideToTheProbe() {
    BoundStatement statement = PlannerFixtures.bind(TAG_CYCLE);
    OptimizedPlan on =
        Optimizer.optimize(statement, Optional.of(statistics()), TestStatistics.SNAPSHOT, ON);
    OptimizedPlan off =
        Optimizer.optimize(statement, Optional.of(statistics()), TestStatistics.SNAPSHOT, OFF);
    assertEquals("HJ(p._ID,t._ID){E(p)S(t)}{E(t)E(q)Filter()S(p)}", off.plan().encodeJoin());
    // Both closings are credited: the masked intersection from the selective side beats the masked
    // closing join.
    assertEquals("I(q._ID){E(t)Filter()S(p)}{E(q)S(p)}{E(q)S(t)}", on.plan().encodeJoin());
    assertTrue(
        on.trace()
            .toString()
            .contains("join order counts probe-masked closing builds at their masked share"),
        on.trace().toString());
  }

  @Test
  void theRuleOnAndOffReturnTheSameRows() {
    InMemoryStorage storage = BatchByteCostModelTest.storage();
    PlannerStatistics statistics = InMemoryStatistics.of(storage);
    for (String query :
        List.of(
            "MATCH (t:Tag)<-[:hasInterest]-(p:Person)-[:knows]->(q:Person)-[:hasInterest]->(t)"
                + " RETURN count(*)",
            "MATCH (t:Tag)<-[:hasInterest]-(p:Person)-[:knows]->(q:Person)-[:hasInterest]->(t)"
                + " WHERE p.age = 3 RETURN p.id, q.id, t.id",
            "MATCH (p:Person)-[:knows]->(q:Person)-[:knows]->(r:Person), (p)-[:knows]->(r)"
                + " WHERE p.age = 3 RETURN p.id, q.id, r.id")) {
      List<List<Object>> expected = rows(storage, statistics, query, OFF);
      assertNotEquals(List.of(), expected, query);
      assertEquals(expected, rows(storage, statistics, query, ON), query);
    }
  }

  private static LogicalOperator unflattened(LogicalOperator plan) {
    LogicalOperator current = plan;
    while (current instanceof Flatten flatten) {
      current = flatten.child();
    }
    return current;
  }

  private static boolean contains(LogicalOperator plan, Class<?> type) {
    if (type.isInstance(plan)) {
      return true;
    }
    for (LogicalOperator child : plan.children()) {
      if (contains(child, type)) {
        return true;
      }
    }
    return false;
  }

  private static List<List<Object>> rows(
      InMemoryStorage storage, PlannerStatistics statistics, String query, PassSequence sequence) {
    List<List<Object>> rows =
        new ArrayList<>(
            InMemoryQueries.execute(
                    storage,
                    statistics,
                    query,
                    ExecutionOptions.withThreads(2),
                    CodegenOptions.defaults(),
                    sequence)
                .rows());
    rows.sort(Comparator.comparing(Object::toString));
    return rows;
  }
}
