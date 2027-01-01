package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.optimizer.BatchByteCostModel;
import io.github.semyonsinchenko.ladybug4j.optimizer.NativeCostModel;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizedPlan;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerRules;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.CardinalityEstimator;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.CardinalityEstimator.Mode;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.DegreeMoments;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.DegreeSlot;
import io.github.semyonsinchenko.ladybug4j.planner.CanonicalRetention;
import io.github.semyonsinchenko.ladybug4j.planner.JoinOrderEnumerator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.ExtendDirection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Flatten;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.RecursiveExtend;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The join-order estimate corrections of the opt-in rule {@code DegreeMomentEstimates} (optimizer
 * rules spec "Degree-moment join-order estimates"): each formula against a hand evaluation, equal
 * estimates for equivalent plans, native estimates without moments, a plan the rule changes, and
 * equal rows.
 */
@Timeout(300)
class DegreeMomentEstimatesTest {

  private static final PassSequence MOMENTS =
      OptimizerRules.none().withOptIn("DegreeMomentEstimates").sequence();

  private static StatisticsBuilder builder() {
    return new StatisticsBuilder()
        .node("Person", 1000, "firstName", 40, "gender", 2, "lastName", 100)
        .node("Tag", 300, "name", 300)
        .node("Comment", 5000)
        .rel("knows", 5000, 900, 40, 800, 30)
        .rel("hasInterest", 2000, 700, 9, 250, 30)
        .rel("commentHasCreator", 5000, 5000, 1, 900, 40);
  }

  /**
   * Person moments over knows forward, knows backward and commentHasCreator backward, each summing
   * to 5000. Correlations {@code 1000 * product / (5000 * 5000)}: knows backward with knows forward
   * 2, knows backward with creator 3.
   */
  private static PlannerStatistics statistics() {
    StatisticsBuilder builder = builder();
    long person = builder.tableId("Person");
    long knows = builder.tableId("knows");
    long creator = builder.tableId("commentHasCreator");
    DegreeMoments moments =
        new DegreeMoments(
            person,
            1000,
            List.of(
                new DegreeSlot(knows, ExtendDirection.FWD),
                new DegreeSlot(knows, ExtendDirection.BWD),
                new DegreeSlot(creator, ExtendDirection.BWD)),
            new double[] {5000, 5000, 5000},
            // (F,F) (F,B) (F,C) (B,B) (B,C) (C,C)
            new double[] {60000, 50000, 25000, 40000, 75000, 50000});
    return builder.build().withDegreeMoments(Map.of(person, moments));
  }

  private static CardinalityEstimator nativeEstimator(BoundStatement statement) {
    return CardinalityEstimator.of(statement, statistics(), Mode.PLANNING);
  }

  private static CardinalityEstimator corrected(BoundStatement statement) {
    return nativeEstimator(statement).withCorrections(false, false, true);
  }

  @Test
  void anExtensionFromAReachedNodeIsWeightedByTheCorrelationOfItsDegrees() {
    BoundStatement statement =
        PlannerFixtures.bind(
            "MATCH (p:Person)-[:knows]->(q:Person)-[:knows]->(r:Person) RETURN r.firstName");
    LogicalOperator twoHops = probe(statement, "r", "E(r)E(q)S(p)");
    LogicalOperator oneHop = twoHops.children().getFirst();
    while (!(oneHop instanceof LogicalOperator.Extend)) {
      oneHop = oneHop.children().getFirst();
    }
    // The first hop leaves a scanned node: the average 5000 / 1000 = 5 per person.
    assertEquals(5000, nativeEstimator(statement).rows(oneHop));
    assertEquals(5000, corrected(statement).rows(oneHop));
    // q arrived through knows backward and leaves through knows forward: 5 * 2 per row.
    assertEquals(25000, nativeEstimator(statement).rows(twoHops));
    assertEquals(50000, corrected(statement).rows(twoHops));
  }

  @Test
  void planningChargesAnExtensionTheRowsOfItsFlattenedBoundGroup() {
    BoundStatement statement =
        PlannerFixtures.bind(
            "MATCH (p:Person)-[:knows]->(q:Person)<-[:commentHasCreator]-(c:Comment)"
                + " RETURN c.ID");
    LogicalOperator chain = probe(statement, "c", "E(c)E(q)S(p)");
    // Native: each extension keeps its input of 1000 scanned persons. E(q) costs 1000 + 5 * 1000,
    // and E(c) adds 1000 + 5 * 1000 again, though it starts from 5000 friends.
    assertEquals(12_000, nativeEstimator(statement).cost(chain));
    assertEquals(1000, nativeEstimator(statement).cardinality(chain));
    // Moments: E(c) starts from the 5000 flattened friends, each reached by knows backward and
    // leaving by commentHasCreator backward (correlation 3): 6000 + 5000 + 5000 * 5 * 3.
    assertEquals(86_000, corrected(statement).cost(chain));
    assertEquals(5000, corrected(statement).cardinality(chain));
    // The lookup-join gate compares native tuples, the 1000 scanned persons, not the rows.
    assertEquals(1000, new NativeCostModel(corrected(statement), false).cardinality(chain));
    assertEquals(1000, new BatchByteCostModel(corrected(statement)).cardinality(chain));
  }

  @Test
  void rowCostsChargeAFilteredScanItsTableUnlessABuildMasksIt() {
    BoundStatement statement =
        PlannerFixtures.bind(
            "MATCH (p:Person)-[:hasInterest]->(t:Tag) WHERE p.firstName = 'Ann' AND t.name = 'x'"
                + " RETURN p.ID");
    // Building on the filtered person scan: nothing masks either scan, so moments add both tables,
    // 1000 persons and 300 tags, to the native cost.
    LogicalOperator buildsPersons =
        BatchByteCostModelTest.enumerated(statement, "HJ(p._ID){E(p)Filter()S(t)}{Filter()S(p)}");
    assertEquals(
        nativeEstimator(statement).cost(buildsPersons) + 1300,
        corrected(statement).cost(buildsPersons));
    // Probing the filtered person scan: the filtered build masks it to the build's 6 key tuples
    // (2000 / 300 interests of the one tag), and the tag scan still reads its 300 rows.
    LogicalOperator probesPersons =
        BatchByteCostModelTest.enumerated(statement, "HJ(p._ID){Filter()S(p)}{E(p)Filter()S(t)}");
    assertEquals(
        nativeEstimator(statement).cost(probesPersons) + 306,
        corrected(statement).cost(probesPersons));
    // A primary-key equality makes the person scan an index seek: only the tag table is charged.
    BoundStatement seek =
        PlannerFixtures.bind(
            "MATCH (p:Person)-[:hasInterest]->(t:Tag) WHERE p.ID = 7 AND t.name = 'x'"
                + " RETURN p.ID");
    LogicalOperator buildsSeek =
        BatchByteCostModelTest.enumerated(seek, "HJ(p._ID){E(p)Filter()S(t)}{Filter()S(p)}");
    assertEquals(nativeEstimator(seek).cost(buildsSeek) + 300, corrected(seek).cost(buildsSeek));
  }

  @Test
  void everyPlanOfAPatternEstimatesItsRowsAlike() {
    BoundStatement statement =
        PlannerFixtures.bind(
            "MATCH (p:Person)-[:knows]->(q:Person)<-[:commentHasCreator]-(c:Comment)"
                + " RETURN p.ID, c.ID");
    TreeSet<Long> nativeRows = new TreeSet<>();
    TreeSet<Long> correctedRows = new TreeSet<>();
    HashJoin onQ = null;
    for (LogicalOperator plan : plans(statement)) {
      nativeRows.add(nativeEstimator(statement).rows(plan));
      correctedRows.add(corrected(statement).rows(plan));
      for (LogicalOperator operator : operators(plan)) {
        if (operator instanceof HashJoin join
            && join.joinNodeIds().size() == 1
            && join.joinNodeIds().getFirst().uniqueName().endsWith("_q._ID")
            && unflattened(join.build()) instanceof LogicalOperator.Extend
            && unflattened(join.probe()) instanceof LogicalOperator.Extend) {
          onQ = join;
        }
      }
    }
    // 1000 persons * 5 friends * 5 comments each, and with the knows-backward and creator
    // correlation 3 whether q is reached by an extension or joined on.
    assertEquals(new TreeSet<>(List.of(25000L)), nativeRows);
    assertEquals(new TreeSet<>(List.of(75000L)), correctedRows);
    assertNotEquals(null, onQ, "the enumerator offers a hash join on q between two extensions");
    assertEquals(3 * nativeEstimator(statement).rows(onQ), corrected(statement).rows(onQ));
  }

  @Test
  void recursiveExtensionsCountWalksFromTheMoments() {
    // Bound plan: the 1000 scanned persons. Native: min(5 * 2, 5000) * 100 = 1000 per person.
    // Walks forward: 5 + 5 * (50000 / 5000) = 55 per person.
    assertEquals(1_000_000, recursiveRows("-[:knows*1..2]->", false));
    assertEquals(55_000, recursiveRows("-[:knows*1..2]->", true));
    // Both ways: first hop 5 + 5; a reached node carries (50000 + 40000 + 60000 + 50000) / 10000
    // = 20 edges, less the one it came by.
    assertEquals(200_000, recursiveRows("-[:knows*1..2]-", true));
    // A lower bound of 0 counts the empty walk.
    assertEquals(201_000, recursiveRows("-[:knows*0..2]-", true));
    // Native's cap, the relationship count times the pattern factor, bounds the walks.
    assertEquals(500_000_000, recursiveRows("-[:knows*1..10]->", true));
  }

  private static long recursiveRows(String pattern, boolean moments) {
    BoundStatement statement =
        PlannerFixtures.bind("MATCH (p:Person)" + pattern + "(q:Person) RETURN q.firstName");
    for (LogicalOperator plan : plans(statement)) {
      for (LogicalOperator operator : operators(plan)) {
        if (operator instanceof HashJoin join
            && unflattened(join.probe()) instanceof RecursiveExtend
            && unflattened(join.build()) instanceof LogicalOperator.ScanNodeTable) {
          CardinalityEstimator estimator =
              moments ? corrected(statement) : nativeEstimator(statement);
          return estimator.probeCardinality(join);
        }
      }
    }
    throw new AssertionError("no recursive join over scanned persons for " + pattern);
  }

  @Test
  void withoutMomentsOrWithTheCorrectionOffTheEstimatesStayNative() {
    BoundStatement statement =
        PlannerFixtures.bind(
            "MATCH (p:Person)-[:knows]->(q:Person)<-[:commentHasCreator]-(c:Comment)"
                + " RETURN p.ID, c.ID");
    CardinalityEstimator withoutMoments =
        CardinalityEstimator.of(statement, builder().build(), Mode.PLANNING)
            .withCorrections(false, false, true);
    CardinalityEstimator off = nativeEstimator(statement).withCorrections(true, true, false);
    CardinalityEstimator untouched = nativeEstimator(statement);
    for (LogicalOperator plan : plans(statement)) {
      assertEquals(untouched.rows(plan), withoutMoments.rows(plan));
      assertEquals(untouched.rows(plan), off.rows(plan));
    }
  }

  @Test
  void degreeMomentsChangeAPlanAndTheDefaultKeepsNatives() {
    // Friends of friends between two filtered ends. Native extends twice from the rarer end; with a
    // knows correlation of 20 the middle hop is costly, so both ends extend to b and join there.
    StatisticsBuilder builder = builder();
    long person = builder.tableId("Person");
    long knows = builder.tableId("knows");
    PlannerStatistics statistics =
        builder
            .build()
            .withDegreeMoments(
                Map.of(
                    person,
                    new DegreeMoments(
                        person,
                        1000,
                        List.of(
                            new DegreeSlot(knows, ExtendDirection.FWD),
                            new DegreeSlot(knows, ExtendDirection.BWD)),
                        new double[] {5000, 5000},
                        new double[] {60000, 500000, 400000})));
    BoundStatement statement =
        PlannerFixtures.bind(
            "MATCH (a:Person)-[:knows]->(b:Person)-[:knows]->(c:Person)"
                + " WHERE a.firstName = \"Bo\" AND c.lastName = \"Ann\" RETURN a.ID, c.ID");
    OptimizedPlan defaults =
        Optimizer.optimize(statement, Optional.of(statistics), TestStatistics.SNAPSHOT);
    OptimizedPlan ruled =
        Optimizer.optimize(statement, Optional.of(statistics), TestStatistics.SNAPSHOT, MOMENTS);
    assertEquals("HJ(a._ID){E(a)E(b)Filter()S(c)}{Filter()S(a)}", defaults.plan().encodeJoin());
    assertEquals("HJ(b._ID){E(b)Filter()S(a)}{E(b)Filter()S(c)}", ruled.plan().encodeJoin());
    assertTrue(
        ruled.trace().toString().contains("weight nodes reached through relationships by degree"),
        ruled.trace().toString());
  }

  @Test
  void degreeMomentsReturnTheSameRows() {
    InMemoryStorage storage = BatchByteCostModelTest.storage();
    PlannerStatistics statistics = InMemoryStatistics.of(storage);
    PlannerStatistics withMoments =
        statistics.withDegreeMoments(Map.of(personId(storage), exactPersonMoments(storage)));
    for (String query :
        List.of(
            "MATCH (a:Person)-[:knows]->(b:Person)-[:knows]->(c:Person)"
                + " WHERE a.age = 1 AND c.age = 2 RETURN a.id, c.id",
            "MATCH (a:Person)-[:knows]->(b:Person)<-[:knows]-(c:Person)"
                + " WHERE a.age = 3 RETURN a.id, c.id",
            "MATCH (a:Person)-[:knows]->(b:Person)-[:hasInterest]->(t:Tag)"
                + " WHERE t.id = 5 RETURN a.id, b.id",
            "MATCH (a:Person {id: 4})-[:knows*1..2]->(b:Person) RETURN b.id",
            "MATCH (a:Person)-[:knows*1..2]-(b:Person) WHERE a.age = 6 RETURN a.id, b.id")) {
      List<List<Object>> expected = rows(storage, statistics, query, PassSequence.nativeOrder());
      assertNotEquals(List.of(), expected, query);
      assertEquals(expected, rows(storage, withMoments, query, MOMENTS), query);
    }
  }

  private static long personId(InMemoryStorage storage) {
    return storage.catalog().catalog().tableByName("Person").oid().value();
  }

  /**
   * The exact moments of {@link BatchByteCostModelTest#storage()}'s persons over knows forward,
   * knows backward and hasInterest forward, from the same edge rule.
   */
  private static DegreeMoments exactPersonMoments(InMemoryStorage storage) {
    int persons = 400;
    long[][] degrees = new long[3][persons];
    for (int p = 0; p < persons; p++) {
      for (int target : new int[] {(p + 1) % persons, (p + 3) % persons, 2 * p % persons}) {
        degrees[0][p]++;
        degrees[1][target]++;
      }
      degrees[2][p] += 2;
    }
    double[] sums = new double[3];
    double[] products = new double[6];
    for (int p = 0; p < persons; p++) {
      int pair = 0;
      for (int a = 0; a < 3; a++) {
        sums[a] += degrees[a][p];
        for (int b = a; b < 3; b++) {
          products[pair++] += (double) degrees[a][p] * degrees[b][p];
        }
      }
    }
    long knows = storage.catalog().catalog().tableByName("knows").oid().value();
    long interest = storage.catalog().catalog().tableByName("hasInterest").oid().value();
    return new DegreeMoments(
        personId(storage),
        persons,
        List.of(
            new DegreeSlot(knows, ExtendDirection.FWD),
            new DegreeSlot(knows, ExtendDirection.BWD),
            new DegreeSlot(interest, ExtendDirection.FWD)),
        sums,
        products);
  }

  private static List<LogicalOperator> plans(BoundStatement statement) {
    return JoinOrderEnumerator.enumerate(statement, new CanonicalRetention()).getFirst().plans();
  }

  private static List<LogicalOperator> operators(LogicalOperator plan) {
    List<LogicalOperator> all = new ArrayList<>();
    all.add(plan);
    for (LogicalOperator child : plan.children()) {
      all.addAll(operators(child));
    }
    return all;
  }

  private static LogicalOperator unflattened(LogicalOperator operator) {
    while (operator instanceof Flatten flatten) {
      operator = flatten.child();
    }
    return operator;
  }

  /**
   * The probe side, flattens removed, of the enumerated plan joining {@code chain} to node's scan.
   */
  private static LogicalOperator probe(BoundStatement statement, String node, String chain) {
    HashJoin join =
        (HashJoin)
            BatchByteCostModelTest.enumerated(
                statement, "HJ(" + node + "._ID){" + chain + "}{S(" + node + ")}");
    return unflattened(join.probe());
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
