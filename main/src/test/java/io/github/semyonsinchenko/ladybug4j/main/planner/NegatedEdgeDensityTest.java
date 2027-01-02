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
import io.github.semyonsinchenko.ladybug4j.planner.CanonicalRetention;
import io.github.semyonsinchenko.ladybug4j.planner.JoinOrderEnumerator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The join-order estimates of the opt-in rule {@code NegatedEdgeDensity} (optimizer rules spec
 * "Negated edge density"): a filter negating a single edge between two bound nodes keeps one minus
 * the edge's pair density instead of native's tenth, other negated patterns keep native's tenth,
 * the rule changes a plan, and rows are unchanged.
 */
@Timeout(300)
class NegatedEdgeDensityTest {

  private static final PassSequence DENSITY =
      OptimizerRules.none()
          .withOptOut("DegreeMomentEstimates")
          .withOptOut("ClosureSampleEstimates")
          .sequence();

  /** Friends of friends who are not friends: a negated edge between two bound persons. */
  private static final String NOT_FRIENDS =
      "MATCH (a:Person)-[:knows]->(b:Person)-[:knows]->(c:Person) WHERE NOT (a)-[:knows]->(c)"
          + " RETURN a.ID";

  /** The same with a negated two-hop pattern, which is not a single edge. */
  private static final String NOT_TWO_HOPS =
      "MATCH (a:Person)-[:knows]->(b:Person)-[:knows]->(c:Person)"
          + " WHERE NOT (a)-[:knows]->(:Person)-[:knows]->(c) RETURN a.ID";

  /** The LSQB q8 shape: replies tagged with a tag their parent post has and they do not. */
  private static final String REPLY_TAGS =
      "MATCH"
          + " (t1:Tag)<-[:postHasTag]-(m:Post)<-[:replyOfPost]-(c:Comment)-[:commentHasTag]->(t2:Tag)"
          + " WHERE NOT (c)-[:commentHasTag]->(t1) AND t1.ID <> t2.ID RETURN COUNT(*)";

  /** 1,000 persons with five {@code knows} each: a pair density of 5 / 1,000. */
  private static PlannerStatistics friends() {
    return new StatisticsBuilder()
        .node("Person", 1000, "firstName", 40)
        .rel("knows", 5000, 1000, 40, 1000, 30)
        .build();
  }

  /** 100 tags, 10,000 posts with three tags each, 10,000 comments with one tag and one post. */
  private static PlannerStatistics replies() {
    return new StatisticsBuilder()
        .node("Tag", 100, "ID", 100)
        .node("Post", 10000)
        .node("Comment", 10000)
        .rel("postHasTag", 30000, 10000, 15, 100, 1501)
        .rel("commentHasTag", 10000, 10000, 5, 100, 501)
        .rel("replyOfPost", 10000, 10000, 1, 10000, 6)
        .build();
  }

  /**
   * The planning cardinalities, which join order compares, of every enumerated plan of {@code
   * query}, natively or corrected.
   */
  private static TreeSet<Long> rows(String query, PlannerStatistics statistics, boolean corrected) {
    BoundStatement statement = PlannerFixtures.bind(query);
    TreeSet<Long> rows = new TreeSet<>();
    for (LogicalOperator plan :
        JoinOrderEnumerator.enumerate(statement, new CanonicalRetention()).getFirst().plans()) {
      CardinalityEstimator estimator =
          CardinalityEstimator.of(statement, statistics, Mode.PLANNING);
      rows.add(
          (corrected ? estimator.withCorrections(false, false, false, false, true) : estimator)
              .cardinality(plan));
    }
    return rows;
  }

  @Test
  void aNegatedEdgeKeepsOneMinusItsPairDensity() {
    // Two-hop paths: 1,000 * 5 * 5 = 25,000 rows, or 5,000 with the last hop unflat. Natively the
    // filter keeps a tenth; its pair density is 5 / 1,000, so it keeps 0.995.
    assertEquals(new TreeSet<>(List.of(500L, 2500L)), rows(NOT_FRIENDS, friends(), false));
    assertEquals(new TreeSet<>(List.of(4975L, 24875L)), rows(NOT_FRIENDS, friends(), true));
  }

  @Test
  void aNegatedPatternOfSeveralEdgesKeepsNativesEstimate() {
    assertEquals(rows(NOT_TWO_HOPS, friends(), false), rows(NOT_TWO_HOPS, friends(), true));
  }

  @Test
  void theRuleChangesThePlanOfTheLsqbQ8Shape() {
    BoundStatement statement = PlannerFixtures.bind(REPLY_TAGS);
    OptimizedPlan reference =
        Optimizer.optimize(
            statement,
            Optional.of(replies()),
            TestStatistics.SNAPSHOT,
            PlannerFixtures.nativeEstimateRules().sequence());
    OptimizedPlan density =
        Optimizer.optimize(statement, Optional.of(replies()), TestStatistics.SNAPSHOT, DENSITY);
    // Natively the filtered side looks a tenth of its size and joins the replies' other tags as a
    // build; with its density the mark join moves to the top.
    assertEquals(
        "Filter()HJ(c._ID){E(c)S(t2)}{Filter()HJ(c._ID,t1._ID){HJ(t1._ID){E(c)E(t1)S(m)}{S(t1)}}"
            + "{E(t1)S(c)}}",
        reference.plan().encodeJoin());
    assertEquals(
        "Filter()Filter()HJ(c._ID,t1._ID){HJ(t1._ID){HJ(c._ID){E(c)E(t1)S(m)}{E(c)S(t2)}}{S(t1)}}"
            + "{E(t1)S(c)}",
        density.plan().encodeJoin());
    assertTrue(
        density
            .trace()
            .render()
            .contains("join order estimates negated edges by their pair density"),
        density.trace().render());
    assertTrue(
        density
            .trace()
            .render()
            .contains("join-order estimates keep one minus a negated edge's pair density"),
        density.trace().render());
  }

  @Test
  void negatedEdgeDensityReturnsTheSameRows() {
    InMemoryStorage storage = BatchByteCostModelTest.storage();
    PlannerStatistics statistics = InMemoryStatistics.of(storage);
    PassSequence withMoments =
        OptimizerRules.none()
            .withOptIn("DegreeMomentEstimates")
            .withOptIn("NegatedEdgeDensity")
            .sequence();
    for (String query :
        List.of(
            "MATCH (a:Person)-[:knows]->(b:Person)-[:knows]->(c:Person)"
                + " WHERE NOT (a)-[:knows]->(c) AND id(a) <> id(c) RETURN a.id, c.id",
            "MATCH (a:Person)-[:knows]->(b:Person)-[:hasInterest]->(t:Tag)"
                + " WHERE NOT (a)-[:hasInterest]->(t) RETURN a.id, t.id",
            "MATCH (a:Person)-[:knows]->(b:Person) WHERE a.age = 2 AND NOT (b)-[:knows]->(a)"
                + " RETURN count(*)")) {
      for (int threads : new int[] {1, 4}) {
        List<List<Object>> expected =
            rows(storage, statistics, query, OptimizerRules.none().sequence(), threads);
        assertNotEquals(List.of(), expected, query);
        assertEquals(expected, rows(storage, statistics, query, DENSITY, threads), query);
        assertEquals(expected, rows(storage, statistics, query, withMoments, threads), query);
      }
    }
  }

  private static List<List<Object>> rows(
      InMemoryStorage storage,
      PlannerStatistics statistics,
      String query,
      PassSequence sequence,
      int threads) {
    List<List<Object>> rows =
        new ArrayList<>(
            InMemoryQueries.execute(
                    storage,
                    statistics,
                    query,
                    ExecutionOptions.withThreads(threads),
                    CodegenOptions.defaults(),
                    sequence)
                .rows());
    rows.sort(Comparator.comparing(Object::toString));
    return rows;
  }
}
