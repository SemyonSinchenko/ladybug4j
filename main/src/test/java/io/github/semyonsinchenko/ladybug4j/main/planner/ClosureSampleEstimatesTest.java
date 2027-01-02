package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.binder.bound.ParameterValues;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.optimizer.CycleShape;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizedPlan;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerRules;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.CardinalityEstimator;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.CardinalityEstimator.Mode;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.DegreeMoments;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.DegreeSlot;
import io.github.semyonsinchenko.ladybug4j.parser.Parser;
import io.github.semyonsinchenko.ladybug4j.planner.CanonicalRetention;
import io.github.semyonsinchenko.ladybug4j.planner.JoinOrderEnumerator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.ExtendDirection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Intersect;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.processor.testing.TestConstants;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The join-order estimates of the opt-in rule {@code ClosureSampleEstimates} (optimizer rules spec
 * "Closure-sample join-order estimates"): every plan of a cycle estimated at its sampled count,
 * native estimates without a count, a plan the rule changes, and equal rows.
 */
@Timeout(300)
class ClosureSampleEstimatesTest {

  private static final PassSequence CLOSURES =
      OptimizerRules.only(List.of("ClosureSampleEstimates")).sequence();

  private static final String REPLY_TO_OWN_POST =
      "MATCH (c:Comment)-[:commentHasCreator]->(p:Person),"
          + " (c)-[:replyOfPost]->(m:Post)-[:postHasCreator]->(p) RETURN c.ID";

  private static final String TRIANGLE =
      "MATCH (a:Person)-[:knows]->(b:Person)-[:knows]->(c:Person)-[:knows]->(a) RETURN a.ID";

  /**
   * Every bound node of every direction has a relationship, so native's extension rates equal the
   * independence model's: 5,000 comments with one creator and one post each, 2,000 posts with one
   * creator, and 5,000 {@code knows} over 1,000 persons.
   */
  private static PlannerStatistics statistics() {
    return new StatisticsBuilder()
        .node("Person", 1000, "firstName", 40)
        .node("Comment", 5000)
        .node("Post", 2000)
        .node("Tag", 300, "name", 300)
        .rel("knows", 5000, 1000, 40, 1000, 30)
        .rel("commentHasCreator", 5000, 5000, 1, 1000, 40)
        .rel("replyOfPost", 5000, 5000, 1, 2000, 30)
        .rel("postHasCreator", 2000, 2000, 1, 1000, 20)
        .rel("hasInterest", 2000, 1000, 9, 300, 30)
        .build();
  }

  private static String key(BoundStatement statement) {
    return CycleShapeTest.shapes(statement).getFirst().key();
  }

  /** The rows estimates of every enumerated plan of {@code query}, natively or corrected. */
  private static TreeSet<Long> rows(String query, Optional<Double> count, boolean corrected) {
    BoundStatement statement = PlannerFixtures.bind(query);
    PlannerStatistics statistics =
        count
            .map(c -> statistics().withCycleCounts(Map.of(key(statement), c)))
            .orElse(statistics());
    TreeSet<Long> rows = new TreeSet<>();
    for (LogicalOperator plan :
        JoinOrderEnumerator.enumerate(statement, new CanonicalRetention()).getFirst().plans()) {
      CardinalityEstimator estimator =
          CardinalityEstimator.of(statement, statistics, Mode.PLANNING);
      rows.add(
          (corrected ? estimator.withCorrections(false, false, false, true) : estimator)
              .rows(plan));
    }
    return rows;
  }

  @Test
  void everyPlanOfACycleEstimatesItsSampledCount() {
    // Independence: 5,000 * 5,000 * 2,000 own-post replies over 5,000 * 2,000 * 1,000 nodes is 5;
    // natively the two-key hash join keeps 5 and the intersect a tenth of its 5,000-row probe.
    assertEquals(
        new TreeSet<>(List.of(5L, 500L)), rows(REPLY_TO_OWN_POST, Optional.of(2000.0), false));
    assertEquals(new TreeSet<>(List.of(2000L)), rows(REPLY_TO_OWN_POST, Optional.of(2000.0), true));
    // Triangles: 5,000^3 / 1,000^3 = 125 independent; the intersect keeps a tenth of 5,000 paths.
    assertEquals(new TreeSet<>(List.of(125L, 500L)), rows(TRIANGLE, Optional.of(2000.0), false));
    assertEquals(new TreeSet<>(List.of(2000L)), rows(TRIANGLE, Optional.of(2000.0), true));
    // An intersect never keeps more than its probe times its smallest build rate: 5,000 * 1.
    assertEquals(
        new TreeSet<>(List.of(5000L, 1_000_000L)),
        rows(REPLY_TO_OWN_POST, Optional.of(1_000_000.0), true));
  }

  /**
   * The statistics above with uniform {@code knows} moments for persons: every person has five
   * forward and five backward {@code knows}, so every slot correlation is one and degree moments
   * change no rate.
   */
  private static PlannerStatistics withUniformKnowsMoments(PlannerStatistics statistics) {
    StatisticsBuilder builder =
        new StatisticsBuilder().node("Person", 1000).rel("knows", 5000, 1000, 40, 1000, 30);
    long person = builder.tableId("Person");
    long knows = builder.tableId("knows");
    return statistics.withDegreeMoments(
        Map.of(
            person,
            new DegreeMoments(
                person,
                1000,
                List.of(
                    new DegreeSlot(knows, ExtendDirection.FWD),
                    new DegreeSlot(knows, ExtendDirection.BWD)),
                new double[] {5000, 5000},
                // (F,F) (F,B) (B,B): 1,000 persons times 5 * 5
                new double[] {25000, 25000, 25000})));
  }

  @Test
  void aClosedIntersectCountsItsBuildsRatesInPlanning() {
    // Join order costs with planning estimates, where an extension keeps its input cardinality
    // and carries its rate in the neighbour group's multiplier. The closed intersect must count
    // that multiplier, or each build's rate reads one and the triangle falls from 2,000 to
    // 5,000 * 1 * 1 / 1,000 * 16 = 80.
    BoundStatement statement = PlannerFixtures.bind(TRIANGLE);
    PlannerStatistics counted = statistics().withCycleCounts(Map.of(key(statement), 2000.0));
    for (PlannerStatistics statistics : List.of(counted, withUniformKnowsMoments(counted))) {
      TreeSet<Long> intersects = new TreeSet<>();
      for (LogicalOperator plan :
          JoinOrderEnumerator.enumerate(statement, new CanonicalRetention()).getFirst().plans()) {
        if (plan instanceof Intersect) {
          intersects.add(
              CardinalityEstimator.of(statement, statistics, Mode.PLANNING)
                  .withCorrections(false, false, true, true)
                  .cardinality(plan));
        }
      }
      assertEquals(new TreeSet<>(List.of(2000L)), intersects);
    }
  }

  @Test
  void withoutACountOrWithTheCorrectionOffTheEstimatesStayNative() {
    assertEquals(
        rows(REPLY_TO_OWN_POST, Optional.empty(), false),
        rows(REPLY_TO_OWN_POST, Optional.empty(), true));
    assertEquals(
        rows(TRIANGLE, Optional.of(2000.0), false), rows(TRIANGLE, Optional.empty(), true));
  }

  @Test
  void closureSamplesChangeAPlanAndTheDefaultKeepsNatives() {
    // Own-post replies by fans of one tag: at the sampled count the closing join on m and p moves
    // above the join with the comments' scan.
    BoundStatement statement =
        PlannerFixtures.bind(
            "MATCH (c:Comment)-[:commentHasCreator]->(p:Person),"
                + " (c)-[:replyOfPost]->(m:Post)-[:postHasCreator]->(p),"
                + " (p)-[:hasInterest]->(t:Tag) WHERE t.name = \"x\" RETURN c.ID");
    PlannerStatistics counted = statistics().withCycleCounts(Map.of(key(statement), 2000.0));
    OptimizedPlan defaults =
        Optimizer.optimize(statement, Optional.of(counted), TestStatistics.SNAPSHOT);
    OptimizedPlan ruled =
        Optimizer.optimize(statement, Optional.of(counted), TestStatistics.SNAPSHOT, CLOSURES);
    assertEquals(
        "HJ(c._ID){S(c)}{HJ(m._ID,p._ID){E(m)S(p)}{E(m)E(c)E(p)Filter()S(t)}}",
        defaults.plan().encodeJoin());
    assertEquals(
        "HJ(m._ID,p._ID){E(m)S(p)}{HJ(c._ID){S(c)}{E(m)E(c)E(p)Filter()S(t)}}",
        ruled.plan().encodeJoin());
    assertTrue(
        ruled.trace().toString().contains("scale joins closing cycles by sampled cycle counts"),
        ruled.trace().toString());
    assertTrue(OptimizerRules.none().withOptIn("ClosureSampleEstimates").readsCycleCounts());
    assertTrue(OptimizerRules.none().readsCycleCounts(), "on by default");
    assertTrue(!OptimizerRules.defaultSequenceOnly().readsCycleCounts());
  }

  @Test
  void closureSamplesReturnTheSameRows() {
    InMemoryStorage storage = BatchByteCostModelTest.storage();
    PlannerStatistics statistics = InMemoryStatistics.of(storage);
    for (String query :
        List.of(
            "MATCH (a:Person)-[:knows]->(b:Person)-[:knows]->(c:Person)-[:knows]->(a)"
                + " RETURN a.id, b.id, c.id",
            "MATCH (a:Person)-[:knows]->(b:Person)-[:knows]->(c:Person)-[:knows]->(a),"
                + " (c)-[:hasInterest]->(t:Tag) WHERE t.id = 5 RETURN a.id, c.id",
            "MATCH (a:Person)-[:knows]->(b:Person)-[:knows]->(c:Person)<-[:knows]-(a)"
                + " WHERE a.age = 2 RETURN a.id, b.id",
            "MATCH (a:Person)-[:knows]->(b:Person)-[:knows]->(c:Person)-[:knows]->(d:Person),"
                + " (d)-[:knows]->(a) WHERE b.age = 1 RETURN a.id, d.id",
            "MATCH (a:Person)-[:hasInterest]->(t:Tag)<-[:hasInterest]-(b:Person),"
                + " (a)-[:knows]->(b) RETURN a.id, b.id")) {
      List<List<Object>> expected = rows(storage, statistics, query, PassSequence.nativeOrder());
      assertNotEquals(List.of(), expected, query);
      for (double count : new double[] {1, 1e9}) {
        Map<String, Double> counts = new HashMap<>();
        for (CycleShape shape : CycleShapeTest.shapes(bind(storage, query))) {
          counts.put(shape.key(), count);
        }
        assertTrue(!counts.isEmpty(), query);
        assertEquals(
            expected,
            rows(storage, statistics.withCycleCounts(counts), query, CLOSURES),
            query + " at " + count);
      }
    }
  }

  private static BoundStatement bind(InMemoryStorage storage, String query) {
    return Binder.bind(
        Parser.parseQuery(query).getFirst(),
        storage.catalog(),
        FunctionRegistry.builtIn(),
        TestConstants.evaluator(),
        ParameterValues.empty(),
        "UTC");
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
