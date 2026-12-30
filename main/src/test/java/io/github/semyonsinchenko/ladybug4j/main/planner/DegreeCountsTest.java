package io.github.semyonsinchenko.ladybug4j.main.planner;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerRules;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The opt-in rule {@code DegreeCounts} (optimizer rules spec "Degree counts rule"): an extension
 * below an aggregate whose neighbour and relationship nothing reads emits one batch per bound node
 * with its degree as the multiplicity, and the query returns the rows of the native plan at one and
 * several workers; a neighbour or relationship read on the way, or no aggregate above, keeps the
 * decoding extension; when every aggregate is distinct the extension keeps the bound nodes that
 * have a neighbour.
 */
@Timeout(300)
class DegreeCountsTest {

  private static final int PERSONS = 3000;
  private static final int COMMENTS = 20000;

  /**
   * Person {@code p} has age {@code p % 50}; comment {@code c} has creator {@code (c * c) %
   * (PERSONS - 500)}, so the last 500 persons and some others have no comments and the degrees
   * vary; person {@code p} knows {@code p + 1} and {@code p + 7} when {@code p % 3 != 0}.
   */
  private static final InMemoryStorage STORAGE = storage();

  private static final PlannerStatistics STATISTICS = InMemoryStatistics.of(STORAGE);
  private static final PassSequence RULE = OptimizerRules.only(List.of("DegreeCounts")).sequence();

  /** The shape of LDBC bi03 without its date filter: comments per creator, the top ones. */
  static final String COMMENTS_PER_CREATOR =
      "MATCH (p:Person)<-[:hasCreator]-(c:Comment)"
          + " RETURN p.id, count(*) AS n ORDER BY n DESC, p.id LIMIT 20";

  private static InMemoryStorage storage() {
    TestCatalog schema =
        new TestCatalog()
            .node(
                "Person",
                "id",
                property("id", LogicalTypeId.INT64),
                property("age", LogicalTypeId.INT64))
            .node("Comment", "id", property("id", LogicalTypeId.INT64))
            .rel("knows", "Person", "Person", property("since", LogicalTypeId.INT64))
            .rel("hasCreator", "Comment", "Person");
    Object[] persons = new Object[PERSONS];
    Object[] ages = new Object[PERSONS];
    for (int p = 0; p < PERSONS; p++) {
      persons[p] = (long) p;
      ages[p] = (long) (p % 50);
    }
    Object[] comments = new Object[COMMENTS];
    for (int c = 0; c < COMMENTS; c++) {
      comments[c] = 100000L + c;
    }
    InMemoryTables.Builder tables =
        InMemoryTables.builder(schema)
            .column("Person", "id", persons)
            .column("Person", "age", ages)
            .column("Comment", "id", comments);
    for (int p = 0; p < PERSONS; p++) {
      if (p % 3 != 0) {
        for (int k : new int[] {1, 7}) {
          if (p + k < PERSONS) {
            tables.edge("knows", p, p + k, (long) (p + k));
          }
        }
      }
    }
    for (int c = 0; c < COMMENTS; c++) {
      tables.edge("hasCreator", c, (int) ((long) c * c % (PERSONS - 500)));
    }
    return InMemoryStorage.of(tables.build());
  }

  private static InMemoryQueries.Outcome run(String query, PassSequence sequence, int threads) {
    return InMemoryQueries.execute(
        STORAGE,
        STATISTICS,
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
   * Runs {@code query} natively and under the rule at 1 and 4 workers and compares the rows, in
   * order when {@code ordered}; {@code marked} is whether an extension counts degrees.
   */
  private static void assertSameRows(String query, boolean marked, boolean ordered) {
    InMemoryQueries.Outcome nativePlan = run(query, PassSequence.nativeOrder(), 1);
    String nativeExplain = nativePlan.plan().explain();
    assertFalse(nativeExplain.contains(" degrees"), nativeExplain);
    assertFalse(nativePlan.rows().isEmpty(), nativeExplain);
    List<List<Object>> expected = ordered ? nativePlan.rows() : sorted(nativePlan.rows());
    for (int threads : new int[] {1, 4}) {
      InMemoryQueries.Outcome ruled = run(query, RULE, threads);
      String explain = ruled.plan().explain();
      assertEquals(marked, explain.contains(" degrees"), explain);
      List<List<Object>> rows = ordered ? ruled.rows() : sorted(ruled.rows());
      assertEquals(expected, rows, query + " at " + threads + " workers\n" + explain);
    }
  }

  @Test
  void aCountPerCreatorReadsDegrees() {
    assertSameRows(COMMENTS_PER_CREATOR, true, true);
    assertSameRows(
        "MATCH (p:Person)<-[:hasCreator]-(c:Comment) RETURN p.id, count(*)", true, false);
  }

  @Test
  void everyAggregateWeighsByDegree() {
    assertSameRows(
        "MATCH (p:Person)<-[:hasCreator]-(c:Comment)"
            + " RETURN count(*), sum(p.age), avg(p.age), min(p.id), max(p.id)",
        true,
        false);
    assertSameRows(
        "MATCH (p:Person)<-[:hasCreator]-(c:Comment) RETURN p.age, count(*), count(DISTINCT p.id)",
        true,
        false);
  }

  @Test
  void boundSideFiltersAndBothDirections() {
    assertSameRows(
        "MATCH (p:Person)<-[:hasCreator]-(c:Comment) WHERE p.age < 10 RETURN p.age, count(*)",
        true,
        false);
    assertSameRows(
        "MATCH (p:Person)-[:knows]-(f:Person) WHERE p.id % 5 = 1 RETURN p.id, count(*)",
        true, false);
    assertSameRows(
        "MATCH (p:Person)-[:knows]->(f:Person) WHERE p.age > 3 RETURN count(*)", true, false);
  }

  @Test
  void aReadNeighbourOrRelationshipKeepsTheDecodingExtension() {
    assertSameRows(
        "MATCH (p:Person)<-[:hasCreator]-(c:Comment) RETURN p.id, count(c.id)", false, false);
    assertSameRows(
        "MATCH (p:Person)<-[:hasCreator]-(c:Comment) WHERE c.id % 2 = 0 RETURN p.id, count(*)",
        false, false);
    assertSameRows(
        "MATCH (p:Person)-[k:knows]->(f:Person) RETURN p.age, sum(k.since)", false, false);
    assertSameRows(
        "MATCH (p:Person)-[k:knows]->(f:Person) WHERE k.since > 100 RETURN count(*)", false, false);
  }

  @Test
  void rowsWithoutAnAggregateKeepTheDecodingExtension() {
    assertSameRows(
        "MATCH (p:Person)<-[:hasCreator]-(c:Comment) WHERE p.id = 1 RETURN p.id", false, false);
  }

  private static String ruledExplain(String query) {
    return run(query, RULE, 1).plan().explain();
  }

  /**
   * When the aggregate has keys and every aggregate is {@code count(*)}, the extension writes a
   * degree column into its unflat bound group ({@code degrees=<chunk>:<slot>} in explain) and the
   * aggregate sums it; any other aggregate keeps the multiplicity form. Rows equal the native
   * plan's either way.
   */
  @Test
  void countOnlyAggregatesWriteADegreeColumn() {
    for (String query :
        List.of(
            COMMENTS_PER_CREATOR,
            "MATCH (p:Person)<-[:hasCreator]-(c:Comment) RETURN p.id, count(*)",
            "MATCH (p:Person)<-[:hasCreator]-(c:Comment) RETURN p.age, count(*), count(*) AS again",
            "MATCH (p:Person)<-[:hasCreator]-(c:Comment) WHERE p.age < 10 RETURN p.age, count(*)",
            "MATCH (p:Person)-[:knows]-(f:Person) WHERE p.id % 5 = 1 RETURN p.id, count(*)",
            "MATCH (p:Person)<-[:hasCreator]-(c:Comment) WITH p.age % 7 AS bucket"
                + " RETURN bucket, count(*)")) {
      String explain = ruledExplain(query);
      assertTrue(explain.contains(" degrees="), query + "\n" + explain);
      assertSameRows(query, true, query.contains("ORDER BY"));
    }
    for (String query :
        List.of(
            "MATCH (p:Person)<-[:hasCreator]-(c:Comment) RETURN count(*), sum(p.age)",
            "MATCH (p:Person)-[:knows]->(f:Person) WHERE p.age > 3 RETURN count(*)",
            "MATCH (p:Person)<-[:hasCreator]-(c:Comment) RETURN p.age, count(p.id)",
            "MATCH (p:Person)<-[:hasCreator]-(c:Comment)"
                + " RETURN p.age, count(DISTINCT p.id), count(*)")) {
      String explain = ruledExplain(query);
      assertTrue(explain.contains(" degrees"), query + "\n" + explain);
      assertFalse(explain.contains(" degrees="), query + "\n" + explain);
      assertSameRows(query, true, false);
    }
  }

  /**
   * Distinct aggregates read each bound node that has a neighbour once, from a degree column the
   * aggregate never reads, whichever way the pattern is written, with keys or without; over bound
   * nodes without neighbours the keyless count is zero, as natively.
   */
  @Test
  void distinctAggregatesKeepTheBoundNodesWithANeighbour() {
    for (String query :
        List.of(
            "MATCH (c:Comment)-[:hasCreator]->(p:Person) RETURN count(DISTINCT p.age)",
            "MATCH (p:Person)<-[:hasCreator]-(c:Comment) RETURN count(DISTINCT p.age)",
            "MATCH (p:Person)<-[:hasCreator]-(c:Comment)"
                + " RETURN count(DISTINCT p.id), sum(DISTINCT p.age)",
            "MATCH (p:Person)<-[:hasCreator]-(c:Comment) RETURN p.age % 5, count(DISTINCT p.id)",
            "MATCH (p:Person)<-[:hasCreator]-(c:Comment) WHERE p.id >= 2500"
                + " RETURN count(DISTINCT p.id)")) {
      String explain = ruledExplain(query);
      assertTrue(explain.contains(" degrees="), query + "\n" + explain);
      assertSameRows(query, true, false);
    }
    assertEquals(
        List.of(List.of(0L)),
        run(
                "MATCH (p:Person)<-[:hasCreator]-(c:Comment) WHERE p.id >= 2500"
                    + " RETURN count(DISTINCT p.id)",
                RULE,
                4)
            .rows());
  }

  /**
   * A degree column over bound nodes none of which has a neighbour returns no group, as the native
   * plan does; a count without keys, whose empty input still makes a zero row, keeps the
   * multiplicity form.
   */
  @Test
  void aDegreeColumnWithoutNeighboursReturnsTheNativeRows() {
    // Persons 2,500 and above write no comment.
    String grouped =
        "MATCH (p:Person)<-[:hasCreator]-(c:Comment) WHERE p.id >= 2500 RETURN p.id, count(*)";
    assertTrue(ruledExplain(grouped).contains(" degrees="));
    assertEquals(List.of(), run(grouped, RULE, 1).rows());
    assertEquals(List.of(), run(grouped, RULE, 4).rows());
    String total = "MATCH (p:Person)<-[:hasCreator]-(c:Comment) WHERE p.id >= 2500 RETURN count(*)";
    assertFalse(ruledExplain(total).contains(" degrees="));
    for (int threads : new int[] {1, 4}) {
      assertEquals(
          run(total, PassSequence.nativeOrder(), 1).rows(), run(total, RULE, threads).rows());
    }
  }
}
