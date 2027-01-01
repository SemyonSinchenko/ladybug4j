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
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The rule {@code MaskedCorrelatedDomains}, on by default (optimizer rules spec "Masked correlated
 * domains rule"): join order keeps native's cap on a correlated clause's node domains where the
 * plan before masks the clause, drops it where it masks neither the capped nor the uncapped plan,
 * and, where it masks the uncapped plan alone, drops it only for a mask {@code SIP_RATIO} times
 * smaller than the domain. Rows are unchanged.
 */
@Timeout(300)
class MaskedCorrelatedDomainsTest {

  /**
   * The default rules without {@code MergePassThroughMatches}, which would plan the pass-through
   * {@code WITH} of {@link #TWO_HOPS} as one clause and leave no correlated clause to test.
   */
  private static final OptimizerRules DEFAULTS =
      OptimizerRules.none().withOptOut("MergePassThroughMatches");

  /** Native's cap on every correlated clause: the rule switched off. */
  private static final PassSequence CAPPED =
      DEFAULTS.withOptOut("MaskedCorrelatedDomains").sequence();

  private static final PassSequence UNCAPPED =
      DEFAULTS
          .withOptOut("MaskedCorrelatedDomains")
          .withOptIn("UncappedCorrelatedDomains")
          .sequence();
  private static final PassSequence MASKED = DEFAULTS.sequence();

  /** A person by key, then two hops of friends: the plan before is one row. */
  private static final String TWO_HOPS =
      "MATCH (p:Person {ID: 1}) WITH p MATCH (p)-[:knows]->(f:Person)-[:knows]->(g:Person)"
          + " RETURN count(*)";

  /** The forums of friends of friends: the plan before is a sizeable share of the persons. */
  private static final String FRIEND_FORUMS =
      "MATCH (p:Person {ID: 1})-[:knows*1..2]-(friend:Person) WITH DISTINCT friend"
          + " MATCH (friend)<-[:hasMember]-(forum:Forum) RETURN forum.title, count(*)";

  /** The tags of the 50 latest posts and the persons interested in them. */
  private static final String LATEST_POST_TAGS =
      "MATCH (m:Post) WITH m ORDER BY m.creationDate DESC LIMIT 50"
          + " MATCH (m)-[:postHasTag]->(t:Tag)<-[:hasInterest]-(p:Person) RETURN t.name, count(p)";

  /** Sizes of the LDBC SNB SF0.1 tables. */
  private static PlannerStatistics snbScale() {
    return new StatisticsBuilder()
        .node("Person", 1528, "firstName", 400, "lastName", 500)
        .node("Post", 135701)
        .node("Forum", 13750)
        .node("Tag", 16080, "name", 16080)
        .rel("knows", 14073, 1300, 300, 1300, 300)
        .rel("hasMember", 123268, 13000, 1000, 1500, 800)
        .rel("postHasTag", 51118, 40000, 10, 3000, 830)
        .rel("hasInterest", 35475, 1500, 100, 6000, 200)
        .rel("containerOf", 135701, 13000, 1000, 135701, 1)
        .rel("postHasCreator", 135701, 135701, 1, 1500, 2000)
        .build();
  }

  /** {@link #snbScale()} with few friendships and fewer posts. */
  private static PlannerStatistics sparseFriends() {
    return new StatisticsBuilder()
        .node("Person", 1528, "firstName", 400, "lastName", 500)
        .node("Post", 60000)
        .node("Forum", 13750)
        .node("Tag", 16080, "name", 16080)
        .rel("knows", 1500, 1400, 10, 1400, 10)
        .rel("hasMember", 123268, 13000, 1000, 1500, 800)
        .rel("postHasTag", 51118, 40000, 10, 3000, 830)
        .rel("hasInterest", 35475, 1500, 100, 6000, 200)
        .rel("containerOf", 135701, 13000, 1000, 135701, 1)
        .rel("postHasCreator", 135701, 135701, 1, 1500, 2000)
        .build();
  }

  @Test
  void aClauseThePlanBeforeMasksKeepsNativesCap() {
    Plans plans = plans(TWO_HOPS, snbScale());
    assertEquals(plans.capped(), plans.masked());
    assertNotEquals(plans.capped(), plans.uncapped());
    assertTrue(
        plans.reasons().contains("clause 1: the plan before masks its capped plan"),
        plans.reasons().toString());
  }

  @Test
  void aClauseThePlanBeforeMasksNeitherWayDropsTheCap() {
    Plans plans = plans(TWO_HOPS, sparseFriends());
    assertEquals(plans.uncapped(), plans.masked());
    assertNotEquals(plans.capped(), plans.masked());
    assertTrue(
        plans
            .reasons()
            .contains("clause 1: the plan before masks neither its capped nor its uncapped plan"),
        plans.reasons().toString());
    // The 405 rule's own example: the clause filters its tags, so its join masks the plan before.
    Plans filtered =
        plans(
            "MATCH (p:Person)-[:knows]->(a:Person) WHERE p.firstName = \"Bo\" WITH DISTINCT a"
                + " MATCH (a)-[:hasInterest]->(t:Tag) WHERE t.name = \"Jazz\" RETURN a.ID, t.name",
            snbScale());
    assertEquals(filtered.uncapped(), filtered.masked());
    assertNotEquals(filtered.capped(), filtered.masked());
  }

  @Test
  void aMaskOfTheUncappedPlanAloneDropsTheCapOnlyWhenSelective() {
    Plans selective = plans(LATEST_POST_TAGS, snbScale());
    assertEquals(selective.uncapped(), selective.masked());
    assertNotEquals(selective.capped(), selective.masked());
    assertTrue(
        selective
            .reasons()
            .contains(
                "clause 1: the plan before masks its uncapped plan only, keeping 50 of a domain"
                    + " of 135701; domains not capped"),
        selective.reasons().toString());
    Plans broad = plans(FRIEND_FORUMS, sparseFriends());
    assertEquals(broad.capped(), broad.masked());
    assertNotEquals(broad.uncapped(), broad.masked());
    assertTrue(
        broad
            .reasons()
            .contains(
                "clause 1: the plan before masks its uncapped plan only, keeping 392 of a domain"
                    + " of 1528; domains capped"),
        broad.reasons().toString());
  }

  @Test
  void aCorrelatedLegKeepsItsCap() {
    Plans plans =
        plans(
            "MATCH (p:Person) WHERE p.firstName = 'Bo' WITH p OPTIONAL MATCH"
                + " (p)-[:hasInterest]->(t:Tag) WHERE t.name = 'Jazz' RETURN p.ID, t.name",
            snbScale());
    assertEquals(plans.capped(), plans.masked());
    assertTrue(
        plans.reasons().contains("clause 1: a correlated leg, its domains stay capped"),
        plans.reasons().toString());
  }

  @Test
  void theRuleIsOnByDefault() {
    BoundStatement statement = PlannerFixtures.bind(TWO_HOPS);
    OptimizedPlan plan =
        Optimizer.optimize(
            statement, Optional.of(snbScale()), TestStatistics.SNAPSHOT, DEFAULTS.sequence());
    assertTrue(
        plan.trace().entries().stream()
            .flatMap(entry -> entry.reasons().stream())
            .anyMatch(reason -> reason.equals("clause 1: the plan before masks its capped plan")));
  }

  @Test
  void uncappedDomainsSwitchedOnTakePrecedence() {
    BoundStatement statement = PlannerFixtures.bind(TWO_HOPS);
    PassSequence both = DEFAULTS.withOptIn("UncappedCorrelatedDomains").sequence();
    assertEquals(
        plans(TWO_HOPS, snbScale()).uncapped(),
        Optimizer.optimize(statement, Optional.of(snbScale()), TestStatistics.SNAPSHOT, both)
            .plan()
            .explain());
  }

  @Test
  void maskedDomainsReturnTheSameRows() {
    InMemoryStorage storage = BatchByteCostModelTest.storage();
    PlannerStatistics statistics = InMemoryStatistics.of(storage);
    for (String query :
        List.of(
            "MATCH (p:Person)-[:knows]->(a:Person) WHERE p.age = 1 WITH DISTINCT a"
                + " MATCH (a)-[:hasInterest]->(t:Tag) WHERE t.id = 5 RETURN a.id, t.id",
            "MATCH (p:Person {id: 4})-[:knows*1..2]->(a:Person) WITH DISTINCT a"
                + " MATCH (a)<-[:knows]-(b:Person) WHERE b.age = 2 RETURN a.id, b.id",
            "MATCH (p:Person {id: 4}) WITH p MATCH (p)-[:knows]->(f:Person)-[:knows]->(g:Person)"
                + " RETURN f.id, g.id",
            "MATCH (p:Person) WHERE p.age = 3 WITH p"
                + " OPTIONAL MATCH (p)-[:hasInterest]->(t:Tag) WHERE t.id < 4 RETURN p.id, t.id",
            "MATCH (p:Person)-[:knows]->(a:Person) WHERE p.age = 5"
                + " MATCH (a)-[:knows]->(b:Person)-[:hasInterest]->(t:Tag) WHERE t.id = 7"
                + " RETURN p.id, b.id")) {
      for (int threads : new int[] {1, 4}) {
        List<List<Object>> expected = rows(storage, statistics, query, CAPPED, threads);
        assertNotEquals(List.of(), expected, query);
        assertEquals(expected, rows(storage, statistics, query, MASKED, threads), query);
      }
    }
  }

  /** The explained plans of {@code query} under each setting, and the masked plan's reasons. */
  private record Plans(String capped, String uncapped, String masked, List<String> reasons) {}

  private static Plans plans(String query, PlannerStatistics statistics) {
    BoundStatement statement = PlannerFixtures.bind(query);
    OptimizedPlan masked =
        Optimizer.optimize(statement, Optional.of(statistics), TestStatistics.SNAPSHOT, MASKED);
    return new Plans(
        explain(statement, statistics, CAPPED),
        explain(statement, statistics, UNCAPPED),
        masked.plan().explain(),
        masked.trace().entries().stream().flatMap(entry -> entry.reasons().stream()).toList());
  }

  private static String explain(
      BoundStatement statement, PlannerStatistics statistics, PassSequence sequence) {
    return Optimizer.optimize(statement, Optional.of(statistics), TestStatistics.SNAPSHOT, sequence)
        .plan()
        .explain();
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
