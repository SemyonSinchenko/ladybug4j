package io.github.semyonsinchenko.ladybug4j.main.planner;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.Multiplicity;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.StoredDirections;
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
 * The rule {@code ToOneExtensions} (optimizer rules spec "To-one extensions rule"): an extension
 * that reaches at most one neighbour per bound node, by declared multiplicity or by a maximum
 * degree of one, writes its neighbour into the bound group, and the query returns the rows of the
 * native plan at one and several workers; a relationship with a second neighbour per bound node
 * keeps the flattening extension, and a store breaking its declared multiplicity fails the query.
 */
@Timeout(300)
class ToOneExtensionsTest {

  private static final int PERSONS = 700;
  private static final int COMMENTS = 9000;
  private static final int POSTS = 3000;

  private static final InMemoryStorage STORAGE = storage(false);
  private static final PassSequence RULE =
      OptimizerRules.only(List.of("ToOneExtensions", "ToOneExtensionCosts")).sequence();

  /**
   * Person {@code p} has age {@code p % 50}. Comment {@code c} (length {@code c % 97}) has creator
   * {@code c * c % (PERSONS - 100)} unless {@code c % 11 == 0}, through {@code commentHasCreator},
   * declared {@code MANY_ONE}, with weight {@code c % 13}, null when {@code c % 5 == 0}. Post
   * {@code q} (length {@code q % 31}) has creator {@code q % PERSONS} unless {@code q % 7 == 0},
   * through {@code postHasCreator}, declared {@code MANY_MANY}. Person {@code p} knows {@code p +
   * 1} and {@code p + 3}. With {@code twoCreators}, comment 4 has a second creator.
   */
  private static InMemoryStorage storage(boolean twoCreators) {
    TestCatalog schema =
        new TestCatalog()
            .node(
                "Person",
                "id",
                property("id", LogicalTypeId.INT64),
                property("age", LogicalTypeId.INT64))
            .node(
                "Comment",
                "id",
                property("id", LogicalTypeId.INT64),
                property("length", LogicalTypeId.INT64))
            .node(
                "Post",
                "id",
                property("id", LogicalTypeId.INT64),
                property("length", LogicalTypeId.INT64))
            .rel("knows", "Person", "Person")
            .rel(
                "commentHasCreator",
                "Comment",
                "Person",
                StoredDirections.BOTH,
                Multiplicity.MANY,
                Multiplicity.ONE,
                property("w", LogicalTypeId.INT64))
            .rel("postHasCreator", "Post", "Person");
    InMemoryTables.Builder tables =
        InMemoryTables.builder(schema)
            .column("Person", "id", values(PERSONS, 0, 0))
            .column("Person", "age", values(PERSONS, 0, 50))
            .column("Comment", "id", values(COMMENTS, 100_000, 0))
            .column("Comment", "length", values(COMMENTS, 0, 97))
            .column("Post", "id", values(POSTS, 200_000, 0))
            .column("Post", "length", values(POSTS, 0, 31));
    for (int p = 0; p < PERSONS; p++) {
      for (int k : new int[] {1, 3}) {
        if (p + k < PERSONS) {
          tables.edge("knows", p, p + k);
        }
      }
    }
    for (int c = 0; c < COMMENTS; c++) {
      if (c % 11 != 0) {
        tables.edge(
            "commentHasCreator",
            c,
            (int) ((long) c * c % (PERSONS - 100)),
            c % 5 == 0 ? null : (long) (c % 13));
      }
    }
    if (twoCreators) {
      tables.edge("commentHasCreator", 4, 9, 1L);
    }
    for (int q = 0; q < POSTS; q++) {
      if (q % 7 != 0) {
        tables.edge("postHasCreator", q, q % PERSONS);
      }
    }
    return InMemoryStorage.of(tables.build());
  }

  /**
   * {@code count} values: {@code base + i} when {@code modulus} is 0, else {@code base + i %
   * modulus}.
   */
  private static Object[] values(int count, long base, int modulus) {
    Object[] values = new Object[count];
    for (int i = 0; i < count; i++) {
      values[i] = base + (modulus == 0 ? i : i % modulus);
    }
    return values;
  }

  private static InMemoryQueries.Outcome run(
      InMemoryStorage storage, String query, PassSequence sequence, int threads) {
    return InMemoryQueries.execute(
        storage,
        InMemoryStatistics.of(storage),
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

  /**
   * Runs {@code query} natively and under the rule at 1 and 4 workers and compares the rows as
   * multisets; {@code marked} is whether an extension of the ruled plan is to-one.
   */
  private static void assertSameRows(String query, boolean marked) {
    InMemoryQueries.Outcome nativePlan = run(STORAGE, query, PassSequence.nativeOrder(), 1);
    String nativeExplain = nativePlan.plan().explain();
    assertFalse(nativeExplain.contains(" toOne"), nativeExplain);
    List<List<Object>> expected = sorted(nativePlan.rows());
    for (int threads : new int[] {1, 4}) {
      InMemoryQueries.Outcome ruled = run(STORAGE, query, RULE, threads);
      String explain = ruled.plan().explain();
      assertEquals(marked, explain.contains(" toOne"), explain);
      assertEquals(
          expected, sorted(ruled.rows()), query + " at " + threads + " workers\n" + explain);
    }
  }

  @Test
  void bothCreatorTablesExtendToOneNeighbour() {
    assertSameRows(
        "MATCH (m:Post:Comment)-[:postHasCreator|commentHasCreator]->(p:Person)"
            + " RETURN count(*) AS messages, min(m.length), max(m.length)",
        true);
  }

  @Test
  void aDeclaredManyOneTableWritesRelationshipPropertiesAndNulls() {
    assertSameRows(
        "MATCH (c:Comment)-[r:commentHasCreator]->(p:Person) RETURN c.id, r.w, p.id", true);
    assertSameRows(
        "MATCH (c:Comment)-[r:commentHasCreator]->(p:Person) WHERE r.w > 6 OR r.w IS NULL"
            + " RETURN c.id, r.w",
        true);
  }

  @Test
  void neighbourPropertiesAndFiltersOnBothEnds() {
    assertSameRows(
        "MATCH (c:Comment)-[:commentHasCreator]->(p:Person)"
            + " RETURN min(c.length), max(c.length), min(p.age), max(p.age), count(*)",
        true);
    assertSameRows(
        "MATCH (c:Comment)-[:commentHasCreator]->(p:Person) WHERE c.length < 40 AND p.age = 7"
            + " RETURN c.id, p.id",
        // The selective person side starts the plan; the backward extension has many neighbours.
        false);
  }

  @Test
  void aToOneHopFeedsAManyHop() {
    assertSameRows(
        "MATCH (q:Post)-[:postHasCreator]->(p:Person)-[:knows]->(f:Person)"
            + " WHERE q.length = 3 RETURN q.id, f.id",
        true);
  }

  @Test
  void emptyInputsReturnNoRows() {
    assertSameRows(
        "MATCH (c:Comment)-[:commentHasCreator]->(p:Person) WHERE c.length > 1000 RETURN c.id",
        true);
  }

  @Test
  void aManyNeighbourExtensionStaysFlattening() {
    InMemoryQueries.Outcome ruled =
        run(STORAGE, "MATCH (p:Person)-[:knows]->(f:Person) RETURN count(*)", RULE, 1);
    assertFalse(ruled.plan().explain().contains(" toOne"), ruled.plan().explain());
    assertEquals(List.of(List.<Object>of((long) (2 * PERSONS - 4))), ruled.rows());
  }

  @Test
  void aSecondNeighbourFailsTheQuery() {
    InMemoryStorage broken = storage(true);
    String query = "MATCH (c:Comment)-[:commentHasCreator]->(p:Person) RETURN c.id, p.id";
    RuntimeException failure =
        assertThrows(RuntimeException.class, () -> run(broken, query, RULE, 1));
    assertTrue(
        String.valueOf(failure.getMessage()).contains("more than one neighbour")
            || (failure.getCause() != null
                && String.valueOf(failure.getCause().getMessage())
                    .contains("more than one neighbour")),
        String.valueOf(failure));
  }

  /** The operator lines of an explain, without their estimates and the to-one marks. */
  private static String shape(String explain) {
    return explain.replaceAll("(?m)\\s*(est|card|cost)[a-zA-Z]*=[^ ]*", "").replace(" toOne", "");
  }

  @Test
  void onlyTheCostRuleChangesTheJoinOrder() {
    String query =
        "MATCH (c:Comment)-[:commentHasCreator]->(p:Person)"
            + " RETURN min(c.length), max(c.length), min(p.age), max(p.age), count(*)";
    String nativeExplain = run(STORAGE, query, PassSequence.nativeOrder(), 1).plan().explain();
    String marked =
        run(STORAGE, query, OptimizerRules.only(List.of("ToOneExtensions")).sequence(), 1)
            .plan()
            .explain();
    InMemoryQueries.Outcome costed = run(STORAGE, query, RULE, 1);
    assertEquals(shape(nativeExplain), shape(marked), nativeExplain + "\n" + marked);
    assertTrue(costed.plan().explain().contains(" toOne"), costed.plan().explain());
    assertFalse(
        shape(nativeExplain).equals(shape(costed.plan().explain())), costed.plan().explain());
    assertEquals(
        sorted(run(STORAGE, query, PassSequence.nativeOrder(), 1).rows()), sorted(costed.rows()));
  }
}
