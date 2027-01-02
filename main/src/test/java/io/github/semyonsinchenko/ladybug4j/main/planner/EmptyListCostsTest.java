package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizedPlan;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerRules;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.CardinalityEstimator;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.CardinalityEstimator.Mode;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.DegreeMoments;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.DegreeSlot;
import io.github.semyonsinchenko.ladybug4j.planner.plan.ExtendDirection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The opt-in rule {@code EmptyListCosts} (optimizer rules spec "Empty-list extension costs"): with
 * degree moments, an extension is charged only for the input rows whose earlier unflat lists from
 * the same bound node are not empty, so the extension that most often finds nothing goes first;
 * without moments, or without the rule, costs stay as they were.
 */
@Timeout(300)
class EmptyListCostsTest {

  private static final PassSequence MOMENTS =
      OptimizerRules.none().withOptIn("DegreeMomentEstimates").sequence();

  private static final PassSequence EMPTY_LISTS =
      OptimizerRules.none()
          .withOptIn("DegreeMomentEstimates")
          .withOptIn("EmptyListCosts")
          .sequence();

  private static final String QUERY =
      "MATCH (q:Person)<-[:knows]-(p:Person)<-[:commentHasCreator]-(c:Comment)"
          + " RETURN p.firstName, count(*)";

  /**
   * Person moments over knows forward and commentHasCreator backward, 5 per person on average and
   * uncorrelated ({@code 1000 * 25000 / (5000 * 5000) = 1}); every person knows someone, one in ten
   * wrote a comment.
   */
  private static PlannerStatistics statistics() {
    StatisticsBuilder builder =
        new StatisticsBuilder()
            .node("Person", 1000, "firstName", 40)
            .node("Comment", 5000)
            .rel("knows", 5000, 1000, 5, 1000, 5)
            .rel("commentHasCreator", 5000, 5000, 1, 100, 50);
    long person = builder.tableId("Person");
    long knows = builder.tableId("knows");
    long creator = builder.tableId("commentHasCreator");
    DegreeMoments moments =
        new DegreeMoments(
            person,
            1000,
            List.of(
                new DegreeSlot(knows, ExtendDirection.FWD),
                new DegreeSlot(creator, ExtendDirection.BWD)),
            new double[] {5000, 5000},
            // (K,K) (K,C) (C,C)
            new double[] {25000, 25000, 250000});
    return builder.build().withDegreeMoments(Map.of(person, moments));
  }

  private static CardinalityEstimator nativeEstimator(BoundStatement statement) {
    return CardinalityEstimator.of(statement, statistics(), Mode.PLANNING);
  }

  private static CardinalityEstimator moments(BoundStatement statement) {
    return nativeEstimator(statement).withCorrections(false, false, true);
  }

  @Test
  void anExtensionIsChargedOnlyForTheRowsWhoseEarlierListsAreNotEmpty() {
    BoundStatement statement = PlannerFixtures.bind(QUERY);
    LogicalOperator commentsFirst = BatchByteCostModelTest.enumerated(statement, "E(q)E(c)S(p)");
    LogicalOperator friendsFirst = BatchByteCostModelTest.enumerated(statement, "E(c)E(q)S(p)");
    // Moments: each extension from the 1000 flat persons costs 1000 + 5 * 1000, in either order.
    assertEquals(12_000, moments(statement).cost(commentsFirst));
    assertEquals(12_000, moments(statement).cost(friendsFirst));
    // After the comments, only the 100 persons with one reach the friends: 6000 + 0.1 * 6000.
    assertEquals(6_600, moments(statement).withEmptyLists().cost(commentsFirst));
    // Every person knows someone: the comments after the friends cost in full.
    assertEquals(12_000, moments(statement).withEmptyLists().cost(friendsFirst));
    // Rows do not change.
    assertEquals(
        moments(statement).cardinality(commentsFirst),
        moments(statement).withEmptyLists().cardinality(commentsFirst));
  }

  @Test
  void withoutMomentsTheCostsStayNative() {
    BoundStatement statement = PlannerFixtures.bind(QUERY);
    LogicalOperator commentsFirst = BatchByteCostModelTest.enumerated(statement, "E(q)E(c)S(p)");
    assertEquals(
        nativeEstimator(statement).cost(commentsFirst),
        nativeEstimator(statement).withEmptyLists().cost(commentsFirst));
    BoundStatement grouped = PlannerFixtures.bind(QUERY);
    assertEquals(
        Optimizer.optimize(grouped, Optional.of(statistics()), TestStatistics.SNAPSHOT)
            .plan()
            .encodeJoin(),
        Optimizer.optimize(
                grouped,
                Optional.of(statistics()),
                TestStatistics.SNAPSHOT,
                PlannerFixtures.nativeEstimateRules().withOptIn("EmptyListCosts").sequence())
            .plan()
            .encodeJoin());
  }

  @Test
  void theExtensionThatMostOftenFindsNothingGoesFirst() {
    BoundStatement statement = PlannerFixtures.bind(QUERY);
    OptimizedPlan moments =
        Optimizer.optimize(statement, Optional.of(statistics()), TestStatistics.SNAPSHOT, MOMENTS);
    OptimizedPlan ruled =
        Optimizer.optimize(
            statement, Optional.of(statistics()), TestStatistics.SNAPSHOT, EMPTY_LISTS);
    assertEquals("E(c)E(q)S(p)", moments.plan().encodeJoin());
    assertEquals("E(q)E(c)S(p)", ruled.plan().encodeJoin());
    assertTrue(
        ruled.trace().toString().contains("earlier lists are not empty"), ruled.trace().toString());
  }

  @Test
  void theRuleReturnsTheSameRows() {
    InMemoryStorage storage = BatchByteCostModelTest.storage();
    PlannerStatistics statistics = InMemoryStatistics.of(storage);
    for (String query :
        List.of(
            "MATCH (q:Person)<-[:knows]-(p:Person)-[:hasInterest]->(t:Tag)"
                + " RETURN p.id, count(*)",
            "MATCH (q:Person)<-[:knows]-(p:Person)-[:knows]->(r:Person),"
                + " (p)-[:hasInterest]->(t:Tag) WHERE p.age = 3 RETURN q.id, r.id, t.id")) {
      List<List<Object>> expected = rows(storage, statistics, query, PassSequence.nativeOrder());
      assertNotEquals(List.of(), expected, query);
      assertEquals(expected, rows(storage, statistics, query, EMPTY_LISTS), query);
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
