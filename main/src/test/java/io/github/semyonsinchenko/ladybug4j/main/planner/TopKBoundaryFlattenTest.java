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
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The opt-in rule {@code TopKBoundaryFlatten} (optimizer rules spec "Top-k boundary flatten rule"):
 * a top-k whose first key is a property of a flattened group below the joins of its pipeline lets
 * that flatten drop rows outside the worker's boundary, and the query returns the rows of the
 * default sequence in its order, ties, nulls and skips included, at one and several workers; a
 * first key that is not a property, or an aggregate on the way, leaves the flatten unmarked.
 */
@Timeout(300)
class TopKBoundaryFlattenTest {

  private static final int PERSONS = 60;
  private static final int COMMENTS = 60_000;

  /**
   * Person {@code p} knows {@code p + 1}, {@code p + 2} and {@code p + 3}; comment {@code c} has
   * creator {@code c % PERSONS}, a day of {@code c * 7 % 101} (many ties), null for every 97th
   * comment, and id {@code 100000 + c}.
   */
  private static final InMemoryStorage STORAGE = storage();

  private static final PlannerStatistics STATISTICS = InMemoryStatistics.of(STORAGE);
  private static final PassSequence RULE =
      OptimizerRules.only(List.of("TopKBoundaryFlatten")).sequence();

  /** The shape of LDBC ic09: the most recent comments of friends within two hops. */
  static final String RECENT_COMMENTS =
      "MATCH (p:Person {id: 7})-[:knows*1..2]-(f:Person)<-[:hasCreator]-(c:Comment)"
          + " WHERE f.id <> 7 RETURN f.id, c.id, c.day ORDER BY c.day DESC, c.id LIMIT 20";

  private static InMemoryStorage storage() {
    TestCatalog schema =
        new TestCatalog()
            .node("Person", "id", property("id", LogicalTypeId.INT64))
            .node(
                "Comment",
                "id",
                property("id", LogicalTypeId.INT64),
                property("day", LogicalTypeId.INT64))
            .rel("knows", "Person", "Person")
            .rel("hasCreator", "Comment", "Person");
    Object[] persons = new Object[PERSONS];
    for (int p = 0; p < PERSONS; p++) {
      persons[p] = (long) p;
    }
    Object[] comments = new Object[COMMENTS];
    Object[] days = new Object[COMMENTS];
    for (int c = 0; c < COMMENTS; c++) {
      comments[c] = 100_000L + c;
      days[c] = c % 97 == 0 ? null : (long) (c * 7 % 101);
    }
    InMemoryTables.Builder tables =
        InMemoryTables.builder(schema)
            .column("Person", "id", persons)
            .column("Comment", "id", comments)
            .column("Comment", "day", days);
    for (int p = 0; p < PERSONS; p++) {
      for (int k = 1; k <= 3; k++) {
        if (p + k < PERSONS) {
          tables.edge("knows", p, p + k);
        }
      }
    }
    for (int c = 0; c < COMMENTS; c++) {
      tables.edge("hasCreator", c, c % PERSONS);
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

  /** The rows the plan's flattens rejected at the top-k boundary. */
  private static long rejected(InMemoryQueries.Outcome outcome) {
    long sum = 0;
    for (var pipeline : outcome.plan().pipelines()) {
      for (PhysicalOperator operator : pipeline.operators()) {
        if (operator.type() == PhysicalOperatorType.FLATTEN) {
          sum += outcome.profile().get(QueryProfile.Metric.TOP_K_BOUNDARY_REJECTED, operator.id());
        }
      }
    }
    return sum;
  }

  /**
   * Runs {@code query} under the default sequence and the rule at 1 and 4 workers and compares the
   * rows in order; {@code marked} is whether a flatten checks the boundary.
   */
  private static void assertSameRows(String query, boolean marked) {
    InMemoryQueries.Outcome nativePlan = run(query, PassSequence.nativeOrder(), 1);
    assertFalse(nativePlan.plan().explain().contains("topKBoundary"), nativePlan.plan().explain());
    assertFalse(nativePlan.rows().isEmpty(), query);
    for (int threads : new int[] {1, 4}) {
      InMemoryQueries.Outcome ruled = run(query, RULE, threads);
      String explain = ruled.plan().explain();
      assertEquals(marked, explain.contains("topKBoundary"), explain);
      assertEquals(
          nativePlan.rows(), ruled.rows(), query + " at " + threads + " workers\n" + explain);
      if (marked && threads == 1) {
        assertTrue(rejected(ruled) > 0, "no row rejected at the flatten\n" + explain);
      }
    }
  }

  @Test
  void theMostRecentCommentsOfFriendsAreRejectedBeforeTheJoin() {
    assertSameRows(RECENT_COMMENTS, true);
  }

  @Test
  void ascendingKeysTiesNullsAndSkips() {
    assertSameRows(
        "MATCH (p:Person {id: 7})-[:knows*1..2]-(f:Person)<-[:hasCreator]-(c:Comment)"
            + " RETURN f.id, c.id, c.day ORDER BY c.day, c.id SKIP 5 LIMIT 15",
        true);
    assertSameRows(
        "MATCH (p:Person {id: 7})-[:knows*1..2]-(f:Person)<-[:hasCreator]-(c:Comment)"
            + " RETURN c.id, c.day ORDER BY c.day DESC, c.id DESC LIMIT 3",
        true);
  }

  @Test
  void aKeyThatIsNotAPropertyOrAnAggregateOnTheWayLeavesTheFlattenUnmarked() {
    assertSameRows(
        "MATCH (p:Person {id: 7})-[:knows*1..2]-(f:Person)<-[:hasCreator]-(c:Comment)"
            + " RETURN f.id, c.id ORDER BY c.day + 1 DESC, c.id LIMIT 20",
        false);
    assertSameRows(
        "MATCH (p:Person {id: 7})-[:knows*1..2]-(f:Person)<-[:hasCreator]-(c:Comment)"
            + " RETURN c.day, count(*) AS n ORDER BY c.day DESC LIMIT 5",
        false);
  }
}
