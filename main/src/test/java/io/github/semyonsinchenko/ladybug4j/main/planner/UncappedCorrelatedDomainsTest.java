package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizedPlan;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerRules;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerTrace;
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
 * The opt-in rule {@code UncappedCorrelatedDomains} (optimizer rules spec "Uncapped correlated
 * domains rule"): join order keeps the table domain of a node a match clause shares with the plan
 * before it, the trace says so, and rows are unchanged.
 */
@Timeout(300)
class UncappedCorrelatedDomainsTest {

  private static final PassSequence UNCAPPED =
      OptimizerRules.none().withOptIn("UncappedCorrelatedDomains").sequence();

  /**
   * Persons filtered to few, then the tags of their friends, filtered by a name of two distinct
   * values: capped at the plan before, the friends look fewer than half the tags.
   */
  private static final String CORRELATED =
      "MATCH (p:Person)-[:knows]->(a:Person) WHERE p.firstName = \"Bo\" WITH DISTINCT a"
          + " MATCH (a)-[:hasInterest]->(t:Tag) WHERE t.name = \"Jazz\" RETURN a.ID, t.name";

  private static PlannerStatistics statistics() {
    return new StatisticsBuilder()
        .node("Person", 1000, "firstName", 40, "lastName", 100)
        .node("Tag", 300, "name", 2)
        .rel("knows", 5000, 900, 40, 800, 30)
        .rel("hasInterest", 2000, 700, 9, 250, 30)
        .build();
  }

  @Test
  void theRuleChangesTheCorrelatedClausePlanAndSaysSo() {
    BoundStatement statement = PlannerFixtures.bind(CORRELATED);
    OptimizedPlan defaults =
        Optimizer.optimize(statement, Optional.of(statistics()), TestStatistics.SNAPSHOT);
    OptimizedPlan uncapped =
        Optimizer.optimize(statement, Optional.of(statistics()), TestStatistics.SNAPSHOT, UNCAPPED);
    // Capped, the clause scans its friends and joins the filtered tags; uncapped, it starts from
    // the filtered tags and extends to the friends.
    assertEquals(
        "HJ(a._ID){LKP(a._ID)E(a)Filter()S(p)}{HJ(t._ID){E(t)S(a)}{Filter()S(t)}}",
        defaults.plan().encodeJoin());
    assertEquals(
        "HJ(a._ID){LKP(a._ID)E(a)Filter()S(p)}{E(a)Filter()S(t)}", uncapped.plan().encodeJoin());
    List<String> reasons = reasons(uncapped.trace());
    assertTrue(
        reasons.contains("join order keeps the table domains of correlated clauses' nodes"),
        reasons.toString());
    assertTrue(
        reasons.contains("clause 1: correlated node domains not capped"), reasons.toString());
    assertTrue(
        reasons(defaults.trace()).stream()
            .anyMatch(reason -> reason.startsWith("clause 1: correlated node domains capped at")),
        reasons(defaults.trace()).toString());
  }

  @Test
  void aClauseWithoutCorrelatedNodesKeepsItsPlan() {
    BoundStatement statement =
        PlannerFixtures.bind(
            "MATCH (p:Person) WHERE p.firstName = \"Bo\" WITH count(*) AS n"
                + " MATCH (t:Tag) WHERE t.name = \"Jazz\" RETURN n, t.name");
    OptimizedPlan defaults =
        Optimizer.optimize(statement, Optional.of(statistics()), TestStatistics.SNAPSHOT);
    OptimizedPlan uncapped =
        Optimizer.optimize(statement, Optional.of(statistics()), TestStatistics.SNAPSHOT, UNCAPPED);
    assertEquals(defaults.plan().explain(), uncapped.plan().explain());
  }

  @Test
  void uncappedDomainsReturnTheSameRows() {
    InMemoryStorage storage = BatchByteCostModelTest.storage();
    PlannerStatistics statistics = InMemoryStatistics.of(storage);
    for (String query :
        List.of(
            "MATCH (p:Person)-[:knows]->(a:Person) WHERE p.age = 1 WITH DISTINCT a"
                + " MATCH (a)-[:hasInterest]->(t:Tag) WHERE t.id = 5 RETURN a.id, t.id",
            "MATCH (p:Person {id: 4})-[:knows*1..2]->(a:Person) WITH DISTINCT a"
                + " MATCH (a)<-[:knows]-(b:Person) WHERE b.age = 2 RETURN a.id, b.id",
            "MATCH (p:Person) WHERE p.age = 3 WITH p"
                + " OPTIONAL MATCH (p)-[:hasInterest]->(t:Tag) WHERE t.id < 4 RETURN p.id, t.id",
            "MATCH (p:Person)-[:knows]->(a:Person) WHERE p.age = 5"
                + " MATCH (a)-[:knows]->(b:Person)-[:hasInterest]->(t:Tag) WHERE t.id = 7"
                + " RETURN p.id, b.id")) {
      List<List<Object>> expected = rows(storage, statistics, query, PassSequence.nativeOrder());
      assertNotEquals(List.of(), expected, query);
      assertEquals(expected, rows(storage, statistics, query, UNCAPPED), query);
    }
  }

  private static List<String> reasons(OptimizerTrace trace) {
    return trace.entries().stream().flatMap(entry -> entry.reasons().stream()).toList();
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
