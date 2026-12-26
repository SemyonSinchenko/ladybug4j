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
import io.github.semyonsinchenko.ladybug4j.optimizer.SemiMaskedNativeCostModel;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.CardinalityEstimator;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.CardinalityEstimator.Mode;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.planner.CanonicalRetention;
import io.github.semyonsinchenko.ladybug4j.planner.JoinOrderEnumerator;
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
 * The semi-masked join-order cost profile of the opt-in rule {@code SemiMaskedJoinCost} (optimizer
 * rules spec "Semi-masked join cost rule"): native's terms with a masked probe pipeline at the
 * build's share, builds inside it and build penalties whole, the same costs in the hash-join gate,
 * native's costs where no mask applies, a plan the profile changes, and equal rows.
 */
@Timeout(300)
class SemiMaskedJoinCostTest {

  private static final PassSequence RULE =
      OptimizerRules.none().withOptIn("SemiMaskedJoinCost").sequence();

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
  void aMaskedProbeScanCountsTheBuildShare() {
    // q12's shape: comments with content, probed against the comments of Berlin's persons.
    BoundStatement statement = PlannerFixtures.bind(PlannerFixtures.benchmarkQuery(12));
    HashJoin join =
        (HashJoin)
            BatchByteCostModelTest.enumerated(
                statement, "HJ(c._ID){Filter()S(c)}{E(c)E(p)Filter()S(l)}");
    CardinalityEstimator estimator = planning(statement);
    // Native: build 37 (Berlin keeps 50 * 0.01 -> 1 place; its 1500 / 50 = 30 persons cost 1 + 30;
    // their 5000 / 900 comments per person cost 1 + 5), probe 5000 * 0.1 = 500 comments, output
    // 500 * 5 / 5000 -> 1, build penalty 2 * 5.
    assertEquals(37 + 500 + 1 + 2 * 5, new NativeCostModel(estimator).cost(join));
    // The build has a filter, so its mask keeps 5 / 5000 of the comment scan: 500 * 0.001.
    assertEquals(
        Math.round(37 + 500 * 0.001 + 1 + 2 * 5),
        new SemiMaskedNativeCostModel(estimator).cost(join));
  }

  @Test
  void theBuildsInsideAMaskedProbePipelineCostInFull() {
    BoundStatement statement = PlannerFixtures.bind(PlannerFixtures.benchmarkQuery(12));
    HashJoin join =
        (HashJoin)
            BatchByteCostModelTest.enumerated(
                statement,
                "HJ(l._ID){HJ(p._ID){E(p)S(l)}{HJ(c._ID){E(c)S(p)}{Filter()S(c)}}}{Filter()S(l)}");
    CardinalityEstimator estimator = planning(statement);
    assertEquals(11_655, new NativeCostModel(estimator).cost(join));
    // The Berlin build masks the place scan of the probe pipeline to 1 / 50. Outer join: probe
    // 150 * 0.02, output 3, penalty 2 * 1. Inner join, in the pipeline: probe 1500 and output 150
    // at 0.02, penalty 2 * 100 and its build (8100, a pipeline of its own) whole. Extension of the
    // places: 50 + 1500 at 0.02.
    double expected = (150 * 0.02 + 3) + 2 + 0.02 * (1500 + 150) + 2 * 100 + 8100 + 0.02 * 1550;
    assertEquals(Math.round(expected), new SemiMaskedNativeCostModel(estimator).cost(join));
  }

  @Test
  void aMaskedRecursiveOutputCountsTheBuildShareAboveTheSearch() {
    BoundStatement statement = PlannerFixtures.bind(BatchByteCostModelTest.SINGLE_PAIR_SHORTEST);
    CardinalityEstimator estimator =
        CardinalityEstimator.of(
            statement, BatchByteCostModelTest.singlePairStatistics(), Mode.PLANNING);
    HashJoin join =
        (HashJoin)
            BatchByteCostModelTest.enumerated(
                statement, "HJ(b._ID){HJ(a._ID){}{Filter()S(a)}}{Filter()S(b)}");
    assertEquals(31_014, new NativeCostModel(estimator).cost(join));
    // b's one person masks the search's output node to 1 / 1000: the outer probe's 10,000 paths
    // count 10; the search below, a join over the recursive extend, stays whole.
    assertEquals(31_014 - 10_000 + 10, new SemiMaskedNativeCostModel(estimator).cost(join));
  }

  @Test
  void theHashJoinGateReadsTheMaskedCost() {
    BoundStatement statement = PlannerFixtures.bind(PlannerFixtures.benchmarkQuery(12));
    HashJoin join =
        (HashJoin)
            BatchByteCostModelTest.enumerated(
                statement, "HJ(c._ID){Filter()S(c)}{E(c)E(p)Filter()S(l)}");
    SemiMaskedNativeCostModel model = new SemiMaskedNativeCostModel(planning(statement));
    LogicalOperator probe = join.probe();
    while (probe instanceof Flatten flatten) {
      probe = flatten.child();
    }
    assertEquals(
        model.cost(join), model.hashJoinCandidateCost(probe, join.build(), join.joinNodeIds()));
  }

  @Test
  void withoutAMaskTheCostsAreNatives() {
    BoundStatement statement =
        PlannerFixtures.bind(
            "MATCH (p:Person)-[:knows]->(q:Person)-[:hasInterest]->(t:Tag)"
                + " RETURN p.firstName, t.ID");
    CardinalityEstimator estimator = planning(statement);
    NativeCostModel nativeModel = new NativeCostModel(estimator);
    SemiMaskedNativeCostModel masked = new SemiMaskedNativeCostModel(estimator);
    for (LogicalOperator plan :
        JoinOrderEnumerator.enumerate(statement, new CanonicalRetention()).getFirst().plans()) {
      assertEquals(nativeModel.cost(plan), masked.cost(plan));
    }
  }

  @Test
  void theProfileChangesAPlanAndTheDefaultKeepsNatives() {
    BoundStatement statement =
        PlannerFixtures.bind(
            "MATCH (c:Comment)-[:commentHasCreator]->(p:Person)-[:personIsLocatedIn]->(l:Place)"
                + " WHERE l.name = \"Berlin\" RETURN c.ID, p.firstName");
    OptimizedPlan defaults =
        Optimizer.optimize(statement, Optional.of(statistics()), TestStatistics.SNAPSHOT);
    OptimizedPlan ruled =
        Optimizer.optimize(statement, Optional.of(statistics()), TestStatistics.SNAPSHOT, RULE);
    assertEquals("LKP(p._ID)LKP(c._ID)E(c)E(p)Filter()S(l)", defaults.plan().encodeJoin());
    assertEquals("LKP(c._ID)HJ(p._ID){S(p)}{E(c)E(p)Filter()S(l)}", ruled.plan().encodeJoin());
    assertTrue(
        ruled
            .trace()
            .toString()
            .contains("join order costed with semi-masked probe pipelines at their masked share"),
        ruled.trace().toString());
  }

  @Test
  void bothProfilesReturnTheSameRows() {
    InMemoryStorage storage = BatchByteCostModelTest.storage();
    PlannerStatistics statistics = InMemoryStatistics.of(storage);
    for (String query :
        List.of(
            "MATCH (t:Tag)<-[:hasInterest]-(p:Person)-[:knows]->(q:Person)-[:hasInterest]->(t)"
                + " RETURN count(*)",
            "MATCH (p:Person)-[:knows]->(q:Person)-[:knows]->(r:Person)"
                + " WHERE p.age = 3 RETURN r.id, q.age",
            "MATCH (p:Person)-[:knows]->(q:Person)-[:hasInterest]->(t:Tag)"
                + " WHERE t.id = 5 RETURN p.id, q.id")) {
      List<List<Object>> expected = rows(storage, statistics, query, PassSequence.nativeOrder());
      assertNotEquals(List.of(), expected, query);
      assertEquals(expected, rows(storage, statistics, query, RULE), query);
    }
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
