package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.optimizer.NativeCostModel;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizedPlan;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerRules;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.CardinalityEstimator;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.CardinalityEstimator.Mode;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Flatten;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The join-order estimate corrections of the opt-in rules {@code NotNullAndInequalityShares} and
 * {@code SeedDegreeEstimates} (optimizer rules spec "Join-order estimate correction rules"): each
 * formula against a hand evaluation, the estimator the planner keeps unchanged, a plan each rule
 * changes, and equal rows.
 */
@Timeout(300)
class JoinOrderEstimateCorrectionsTest {

  private static final PassSequence SHARES =
      OptimizerRules.none().withOptIn("NotNullAndInequalityShares").sequence();
  private static final PassSequence SEEDS =
      OptimizerRules.none().withOptIn("SeedDegreeEstimates").sequence();

  private static PlannerStatistics statistics() {
    return new StatisticsBuilder()
        .node("Person", 1000, "firstName", 40, "gender", 2, "lastName", 100)
        .node("Tag", 300, "name", 300)
        .node("Comment", 5000)
        .node("Place", 50, "name", 50)
        .node("Organisation", 200, "name", 200)
        .rel("knows", 5000, 900, 40, 800, 30)
        .rel("personIsLocatedIn", 1500, 1000, 1, 50, 60)
        .rel("hasInterest", 2000, 700, 9, 250, 30)
        .rel("commentHasCreator", 5000, 5000, 1, 900, 40)
        .rel("studyAt", 800, 800, 1, 150, 30)
        .rel("organisationIsLocatedIn", 200, 200, 1, 40, 20)
        .build();
  }

  private static CardinalityEstimator planning(BoundStatement statement) {
    return CardinalityEstimator.of(statement, statistics(), Mode.PLANNING);
  }

  @Test
  void inequalityAndNullTestsKeepTheirRowsShares() {
    BoundStatement inequality =
        PlannerFixtures.bind("MATCH (p:Person) WHERE p.firstName <> \"Ann\" RETURN p.ID");
    LogicalOperator filtered = BatchByteCostModelTest.enumerated(inequality, "Filter()S(p)");
    // Native: 1000 * 0.1. Corrected: 1000 * (1 - 1/40), the firstName distinct count.
    assertEquals(100, planning(inequality).cardinality(filtered));
    assertEquals(975, planning(inequality).withCorrections(true, false).cardinality(filtered));

    BoundStatement notNull =
        PlannerFixtures.bind("MATCH (p:Person) WHERE p.gender IS NOT NULL RETURN p.ID");
    LogicalOperator kept = BatchByteCostModelTest.enumerated(notNull, "Filter()S(p)");
    assertEquals(100, planning(notNull).cardinality(kept));
    assertEquals(900, planning(notNull).withCorrections(true, false).cardinality(kept));
  }

  @Test
  void aSingleSeedExtendsAtTheGeometricMeanOfAverageAndMaximumDegree() {
    BoundStatement statement =
        PlannerFixtures.bind(
            "MATCH (p:Person {ID: 7})-[:knows]->(q:Person)-[:knows]->(r:Person)"
                + " RETURN r.firstName");
    LogicalOperator twoHops = probe(statement, "r", "E(r)E(q)Filter()S(p)");
    LogicalOperator oneHop = twoHops.children().getFirst();
    while (!(oneHop instanceof LogicalOperator.Extend)) {
      oneHop = oneHop.children().getFirst();
    }
    CardinalityEstimator nativeEstimator = planning(statement);
    CardinalityEstimator corrected = planning(statement).withCorrections(false, true);
    // Average forward degree 5000 / 1000 = 5; the seed's sqrt(5 * 40) = 14.14 -> 14.
    assertEquals(5, nativeEstimator.rows(oneHop));
    assertEquals(14, corrected.rows(oneHop));
    // The second hop starts from 14 rows, so it keeps the average: 14 * 5.
    assertEquals(25, nativeEstimator.rows(twoHops));
    assertEquals(70, corrected.rows(twoHops));
    // Native cost of the first hop: the seed's cost 0, its one row and the hop's output.
    assertEquals(0 + 1 + 5, new NativeCostModel(nativeEstimator).cost(oneHop));
    assertEquals(0 + 1 + 14, new NativeCostModel(corrected).cost(oneHop));
  }

  @Test
  void bothDirectionsAddTheirSeedDegreesAndUniqueKeysStayAtOne() {
    BoundStatement both =
        PlannerFixtures.bind("MATCH (p:Person {ID: 7})-[:knows]-(q:Person) RETURN q.firstName");
    LogicalOperator plan = probe(both, "q", "E(q)Filter()S(p)");
    // sqrt(5 * 40) + sqrt(5 * 30) = 14.14 + 12.25 -> 26, against 5 + 5.
    assertEquals(10, planning(both).rows(plan));
    assertEquals(26, planning(both).withCorrections(false, true).rows(plan));

    BoundStatement located =
        PlannerFixtures.bind(
            "MATCH (p:Person {ID: 7})-[:personIsLocatedIn]->(l:Place) RETURN l.ID");
    LogicalOperator place = probe(located, "l", "E(l)Filter()S(p)");
    // At most one place per person: the average is capped at 1 and the maximum degree is 1.
    assertEquals(1, planning(located).withCorrections(false, true).rows(place));
  }

  @Test
  void theCorrectionsLeaveThePlannersEstimatorNative() {
    BoundStatement statement =
        PlannerFixtures.bind(
            "MATCH (p:Person {ID: 7})-[:knows]->(q:Person)-[:knows]->(r:Person)"
                + " RETURN r.firstName");
    CardinalityEstimator estimator = planning(statement);
    LogicalOperator plan = probe(statement, "r", "E(r)E(q)Filter()S(p)");
    long before = estimator.rows(plan);
    assertNotEquals(before, estimator.withCorrections(true, true).rows(plan));
    assertEquals(before, estimator.rows(plan));
  }

  @Test
  void inequalitySharesChangeAPlanAndTheDefaultKeepsNatives() {
    BoundStatement statement =
        PlannerFixtures.bind(
            "MATCH (p:Person)-[:knows]->(f:Person)<-[:commentHasCreator]-(c:Comment)"
                + " WHERE p.firstName <> \"Ann\" AND f.gender = \"x\" RETURN c.ID");
    OptimizedPlan defaults =
        Optimizer.optimize(statement, Optional.of(statistics()), TestStatistics.SNAPSHOT);
    OptimizedPlan ruled =
        Optimizer.optimize(statement, Optional.of(statistics()), TestStatistics.SNAPSHOT, SHARES);
    assertEquals(
        "HJ(c._ID){S(c)}{HJ(f._ID){Filter()S(f)}{E(c)E(f)Filter()S(p)}}",
        defaults.plan().encodeJoin());
    assertEquals(
        "HJ(c._ID){HJ(p._ID){E(c)E(p)Filter()S(f)}{Filter()S(p)}}{S(c)}",
        ruled.plan().encodeJoin());
    assertTrue(
        ruled.trace().toString().contains("IS NOT NULL and 1 - 1/distinct for <>"),
        ruled.trace().toString());
  }

  @Test
  void seedDegreesChangeAPlanAndTheDefaultKeepsNatives() {
    // q18: persons who studied at one organisation and are interested in one tag. Native starts
    // from the organisation (800 / 200 = 4 students against 2000 / 300 = 6.7 fans); the seed
    // degrees sqrt(4 * 30) = 11 and sqrt(6.7 * 30) = 14.1 bring the tag's side ahead.
    BoundStatement statement = PlannerFixtures.bind(PlannerFixtures.benchmarkQuery(18));
    OptimizedPlan defaults =
        Optimizer.optimize(statement, Optional.of(statistics()), TestStatistics.SNAPSHOT);
    OptimizedPlan ruled =
        Optimizer.optimize(statement, Optional.of(statistics()), TestStatistics.SNAPSHOT, SEEDS);
    assertEquals("HJ(o._ID){Filter()S(o)}{E(o)E(p)Filter()S(t)}", defaults.plan().encodeJoin());
    assertEquals("HJ(t._ID){E(t)E(p)Filter()S(o)}{Filter()S(t)}", ruled.plan().encodeJoin());
    assertTrue(
        ruled.trace().toString().contains("single-node extensions the seed degree"),
        ruled.trace().toString());
  }

  @Test
  void bothCorrectionsReturnTheSameRows() {
    InMemoryStorage storage = BatchByteCostModelTest.storage();
    PlannerStatistics statistics = InMemoryStatistics.of(storage);
    for (String query :
        List.of(
            "MATCH (p:Person {id: 4})-[:knows]->(q:Person)-[:hasInterest]->(t:Tag)"
                + " RETURN q.id, t.id",
            "MATCH (p:Person)-[:knows]->(q:Person)-[:knows]->(r:Person)"
                + " WHERE p.age <> 3 AND r.age = 2 RETURN p.id, r.id",
            "MATCH (p:Person)-[:knows]->(q:Person)-[:hasInterest]->(t:Tag)"
                + " WHERE q.age IS NOT NULL AND t.id = 5 RETURN p.id, q.id")) {
      List<List<Object>> expected = rows(storage, statistics, query, PassSequence.nativeOrder());
      assertNotEquals(List.of(), expected, query);
      assertEquals(expected, rows(storage, statistics, query, SHARES), query);
      assertEquals(expected, rows(storage, statistics, query, SEEDS), query);
    }
  }

  /**
   * The probe side, flattens removed, of the enumerated plan joining {@code chain} to node's scan.
   */
  private static LogicalOperator probe(BoundStatement statement, String node, String chain) {
    HashJoin join =
        (HashJoin)
            BatchByteCostModelTest.enumerated(
                statement, "HJ(" + node + "._ID){" + chain + "}{S(" + node + ")}");
    LogicalOperator probe = join.probe();
    while (probe instanceof Flatten flatten) {
      probe = flatten.child();
    }
    return probe;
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
