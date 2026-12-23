package io.github.semyonsinchenko.ladybug4j.main.planner;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerRules;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence;
import io.github.semyonsinchenko.ladybug4j.optimizer.PlannerStatistics;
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
 * decoding extension.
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
}
