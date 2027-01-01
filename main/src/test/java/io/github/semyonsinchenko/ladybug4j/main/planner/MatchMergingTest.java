package io.github.semyonsinchenko.ladybug4j.main.planner;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerRules;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The rule {@code MergePassThroughMatches} (optimizer rules spec "Pass-through match merging
 * rule"): plain {@code MATCH} clauses split by a pass-through {@code WITH}, or adjacent in a part
 * with an optional clause, plan as their one-clause form and return the rows of the unmerged plan;
 * a {@code WITH} that changes rows or values, and a later predicate that can raise, keep the split.
 */
@Timeout(300)
class MatchMergingTest {

  private static final int PERSONS = 200;
  private static final int CITIES = 7;

  private static final InMemoryStorage STORAGE = storage();
  private static final PassSequence RULE =
      OptimizerRules.only(List.of("MergePassThroughMatches")).sequence();
  private static final PassSequence NONE = OptimizerRules.only(List.of()).sequence();

  /**
   * Person {@code p} has age {@code p % 50}, null when {@code p % 11 == 0}, knows {@code (p * 7 +
   * 1) % PERSONS} and {@code (p + 3) % PERSONS}, with a parallel second edge to {@code (p + 3) %
   * PERSONS} when {@code p % 13 == 0}, and lives in city {@code p % CITIES}; every tenth person has
   * no city and every twentieth knows nobody.
   */
  private static InMemoryStorage storage() {
    TestCatalog schema =
        new TestCatalog()
            .node(
                "Person",
                "id",
                property("id", LogicalTypeId.INT64),
                property("age", LogicalTypeId.INT64))
            .node("City", "id", property("id", LogicalTypeId.INT64))
            .rel("knows", "Person", "Person")
            .rel("livesIn", "Person", "City");
    Object[] ids = new Object[PERSONS];
    Object[] ages = new Object[PERSONS];
    for (int p = 0; p < PERSONS; p++) {
      ids[p] = (long) p;
      ages[p] = p % 11 == 0 ? null : (long) (p % 50);
    }
    Object[] cityIds = new Object[CITIES];
    for (int c = 0; c < CITIES; c++) {
      cityIds[c] = (long) c;
    }
    InMemoryTables.Builder tables =
        InMemoryTables.builder(schema)
            .column("Person", "id", ids)
            .column("Person", "age", ages)
            .column("City", "id", cityIds);
    for (int p = 0; p < PERSONS; p++) {
      if (p % 20 != 0) {
        tables.edge("knows", p, (p * 7 + 1) % PERSONS);
        tables.edge("knows", p, (p + 3) % PERSONS);
        if (p % 13 == 0) {
          tables.edge("knows", p, (p + 3) % PERSONS);
        }
      }
      if (p % 10 != 0) {
        tables.edge("livesIn", p, p % CITIES);
      }
    }
    return InMemoryStorage.of(tables.build());
  }

  private static InMemoryQueries.Outcome run(String query, PassSequence sequence, int threads) {
    return InMemoryQueries.execute(
        STORAGE,
        InMemoryStatistics.of(STORAGE),
        query,
        ExecutionOptions.withThreads(threads),
        CodegenOptions.defaults(),
        sequence);
  }

  private static List<List<Object>> sorted(List<List<Object>> rows) {
    List<List<Object>> copy = new ArrayList<>(rows);
    copy.sort(Comparator.comparing(Object::toString));
    return copy;
  }

  /** The plan's explain text with the binder's unique-name counters removed. */
  private static String explain(InMemoryQueries.Outcome outcome) {
    return outcome.plan().explain().replaceAll("\\b_\\d+_", "_");
  }

  /**
   * Under the rule, {@code split} plans as {@code merged} does and returns the rows {@code split}
   * returns without the rule, at 1 and 4 workers; without the rule the two plans differ.
   */
  private static void assertMerged(String split, String merged) {
    InMemoryQueries.Outcome unruled = run(split, NONE, 1);
    String oneClause = explain(run(merged, RULE, 1));
    assertNotEquals(oneClause, explain(unruled), split);
    List<List<Object>> expected = sorted(unruled.rows());
    assertTrue(!expected.isEmpty(), split);
    for (int threads : new int[] {1, 4}) {
      InMemoryQueries.Outcome ruled = run(split, RULE, threads);
      assertEquals(oneClause, explain(ruled), split);
      assertEquals(expected, sorted(ruled.rows()), split + " at " + threads + " workers");
    }
  }

  /** Under the rule, {@code query} keeps its unruled plan. */
  private static void assertKept(String query) {
    InMemoryQueries.Outcome unruled = run(query, NONE, 1);
    InMemoryQueries.Outcome ruled = run(query, RULE, 1);
    assertEquals(unruled.plan().explain(), ruled.plan().explain(), query);
    assertEquals(sorted(unruled.rows()), sorted(ruled.rows()), query);
  }

  @Test
  void aMatchSplitByWithStarPlansAsOneMatch() {
    assertMerged(
        "MATCH (a:Person)-[:knows]->(b:Person) WITH * MATCH (b)-[:knows]->(c:Person)"
            + " WHERE a.age > 30 AND c.age < 10 RETURN a.id, b.id, c.id",
        "MATCH (a:Person)-[:knows]->(b:Person), (b)-[:knows]->(c:Person)"
            + " WHERE a.age > 30 AND c.age < 10 RETURN a.id, b.id, c.id");
  }

  @Test
  void aWithPredicateThatMovesToTheMatchStillMerges() {
    assertMerged(
        "MATCH (a:Person)-[:knows]->(b:Person) WITH * WHERE a.age > 30"
            + " MATCH (b)-[:livesIn]->(x:City) RETURN x.id, count(*)",
        "MATCH (a:Person)-[:knows]->(b:Person), (b)-[:livesIn]->(x:City) WHERE a.age > 30"
            + " RETURN x.id, count(*)");
  }

  @Test
  void aDroppedVariableStaysApartFromALaterOneOfTheSameName() {
    String split =
        "MATCH (a:Person)-[:knows]->(b:Person)-[:livesIn]->(c:City) WITH a, b"
            + " MATCH (b)-[:knows]->(c:Person) RETURN a.id, c.id";
    InMemoryQueries.Outcome unruled = run(split, NONE, 1);
    for (int threads : new int[] {1, 4}) {
      InMemoryQueries.Outcome ruled = run(split, RULE, threads);
      assertEquals(sorted(unruled.rows()), sorted(ruled.rows()), ruled.plan().explain());
    }
  }

  @Test
  void adjacentMatchesBeforeAnOptionalClauseMerge() {
    assertMerged(
        "MATCH (a:Person) WHERE a.age = 7 MATCH (a)-[:knows]->(b:Person)"
            + " OPTIONAL MATCH (b)-[:livesIn]->(x:City) RETURN a.id, b.id, x.id",
        "MATCH (a:Person), (a)-[:knows]->(b:Person) WHERE a.age = 7"
            + " OPTIONAL MATCH (b)-[:livesIn]->(x:City) RETURN a.id, b.id, x.id");
  }

  @Test
  void repeatedSplitsMergeIntoOneClause() {
    assertMerged(
        "MATCH (a:Person)-[:knows]->(b:Person) WITH a, b MATCH (b)-[:knows]->(c:Person)"
            + " WITH a, c MATCH (c)-[:livesIn]->(x:City) WHERE a.age = 3 RETURN count(*)",
        "MATCH (a:Person)-[:knows]->(b:Person), (b)-[:knows]->(c:Person),"
            + " (c)-[:livesIn]->(x:City) WHERE a.age = 3 RETURN count(*)");
  }

  @Test
  void aWithThatChangesRowsOrValuesKeepsTheSplit() {
    assertKept(
        "MATCH (a:Person)-[:knows]->(b:Person) WITH DISTINCT b"
            + " MATCH (b)-[:knows]->(c:Person) RETURN count(*)");
    assertKept(
        "MATCH (a:Person)-[:knows]->(b:Person) WITH b LIMIT 5"
            + " MATCH (b)-[:knows]->(c:Person) RETURN count(*)");
    assertKept(
        "MATCH (a:Person)-[:knows]->(b:Person) WITH b, a.age + 1 AS age"
            + " MATCH (b)-[:knows]->(c:Person) RETURN sum(age)");
    assertKept(
        "MATCH (a:Person)-[:knows]->(b:Person) WITH b, count(*) AS n"
            + " MATCH (b)-[:knows]->(c:Person) RETURN sum(n)");
  }

  @Test
  void aLaterPredicateThatCanRaiseKeepsTheSplit() {
    assertKept(
        "MATCH (a:Person)-[:knows]->(b:Person) WHERE b.age > 0 WITH *"
            + " MATCH (b)-[:knows]->(c:Person) WHERE 100 / b.age > 3 RETURN count(*)");
  }

  @Test
  void optionalClausesAreNeverMerged() {
    assertKept(
        "MATCH (a:Person) WHERE a.age = 7 OPTIONAL MATCH (a)-[:knows]->(b:Person)"
            + " OPTIONAL MATCH (b)-[:livesIn]->(x:City) RETURN a.id, b.id, x.id");
    assertKept(
        "OPTIONAL MATCH (a:Person)-[:knows]->(b:Person) WITH *"
            + " MATCH (b)-[:livesIn]->(x:City) RETURN count(*)");
  }
}
