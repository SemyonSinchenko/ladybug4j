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
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The opt-in rule {@code WeightedRecursiveWalks} (optimizer rules spec "Weighted recursive walks
 * rule"): a plain walk extend below operators that honour batch multiplicity emits each level entry
 * once with its walk count, and the query returns the rows of the native plan, in the native order
 * where the query orders them, at one and several workers; a {@code LIMIT} or {@code SKIP} on the
 * way or a trail pattern keeps one row per walk.
 */
@Timeout(300)
class WeightedRecursiveWalksTest {

  private static final int PERSONS = 40;
  private static final int COMMENTS = 400;
  private static final int FORUMS = 6;

  /**
   * Person {@code p} knows {@code p + 1}, {@code p + 2} and {@code p + 3}, so two-hop walks over
   * both directions reach most persons several times; comment {@code c} has creator {@code c %
   * PERSONS} and day {@code c * 7 % 13}; forum {@code f} has every person {@code p} with {@code p %
   * FORUMS == f} as a member.
   */
  static final InMemoryStorage STORAGE = storage();

  private static final PlannerStatistics STATISTICS = InMemoryStatistics.of(STORAGE);
  private static final PassSequence RULE =
      OptimizerRules.only(List.of("WeightedRecursiveWalks")).sequence();

  /** The shape of LDBC ic09: the most recent comments of friends within two hops. */
  static final String RECENT_COMMENTS =
      "MATCH (p:Person {id: 7})-[:knows*1..2]-(f:Person)<-[:hasCreator]-(c:Comment)"
          + " WHERE f.id <> 7 AND c.day < 9"
          + " RETURN f.id, c.id, c.day ORDER BY c.day DESC, c.id LIMIT 20";

  /** The shape of LDBC ic03: comments per friend within two hops, the top ones. */
  static final String COMMENTS_PER_FRIEND =
      "MATCH (p:Person {id: 7})-[:knows*1..2]-(f:Person)<-[:hasCreator]-(c:Comment)"
          + " WHERE f.id <> 7 AND c.day < 9"
          + " RETURN f.id, count(*) AS n ORDER BY n DESC, f.id LIMIT 20";

  private static InMemoryStorage storage() {
    TestCatalog schema =
        new TestCatalog()
            .node("Person", "id", property("id", LogicalTypeId.INT64))
            .node(
                "Comment",
                "id",
                property("id", LogicalTypeId.INT64),
                property("day", LogicalTypeId.INT64))
            .node("Forum", "id", property("id", LogicalTypeId.INT64))
            .rel("knows", "Person", "Person")
            .rel("hasCreator", "Comment", "Person")
            .rel("hasMember", "Forum", "Person");
    Object[] persons = new Object[PERSONS];
    for (int p = 0; p < PERSONS; p++) {
      persons[p] = (long) p;
    }
    Object[] comments = new Object[COMMENTS];
    Object[] days = new Object[COMMENTS];
    for (int c = 0; c < COMMENTS; c++) {
      comments[c] = 1000L + c;
      days[c] = (long) (c * 7 % 13);
    }
    Object[] forums = new Object[FORUMS];
    for (int f = 0; f < FORUMS; f++) {
      forums[f] = 100L + f;
    }
    InMemoryTables.Builder tables =
        InMemoryTables.builder(schema)
            .column("Person", "id", persons)
            .column("Comment", "id", comments)
            .column("Comment", "day", days)
            .column("Forum", "id", forums);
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
    for (int p = 0; p < PERSONS; p++) {
      tables.edge("hasMember", p % FORUMS, p);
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

  /** The output rows of the plan's recursive extends. */
  private static long recursiveRows(InMemoryQueries.Outcome outcome) {
    long sum = 0;
    for (var pipeline : outcome.plan().pipelines()) {
      for (PhysicalOperator operator : pipeline.operators()) {
        if (operator.type() == PhysicalOperatorType.RECURSIVE_EXTEND) {
          sum += outcome.profile().get(QueryProfile.Metric.OUTPUT_ROWS, operator.id());
        }
      }
    }
    return sum;
  }

  /**
   * Runs {@code query} natively and under {@code sequence} at 1 and 4 workers and compares the
   * rows, in order when {@code ordered}; {@code marked} is whether the extend is weighted.
   */
  private static void assertSameRows(
      String query, PassSequence sequence, boolean marked, boolean ordered) {
    InMemoryQueries.Outcome nativePlan = run(query, PassSequence.nativeOrder(), 1);
    String nativeExplain = nativePlan.plan().explain();
    assertFalse(nativeExplain.contains("weighted-walks"), nativeExplain);
    long walks = recursiveRows(nativePlan);
    assertTrue(walks > 0, nativeExplain);
    List<List<Object>> expected = ordered ? nativePlan.rows() : sorted(nativePlan.rows());
    for (int threads : new int[] {1, 4}) {
      InMemoryQueries.Outcome ruled = run(query, sequence, threads);
      String explain = ruled.plan().explain();
      assertEquals(marked, explain.contains("weighted-walks"), explain);
      List<List<Object>> rows = ordered ? ruled.rows() : sorted(ruled.rows());
      assertEquals(expected, rows, query + " at " + threads + " workers\n" + explain);
      long emitted = recursiveRows(ruled);
      if (marked) {
        assertTrue(emitted < walks, "rows " + emitted + ", walks " + walks + "\n" + explain);
      } else {
        assertEquals(walks, emitted, explain);
      }
    }
  }

  private static void assertSameRows(String query, boolean marked, boolean ordered) {
    assertSameRows(query, RULE, marked, ordered);
  }

  @Test
  void aTopKOverAJoinWeighsEachFriendByItsWalks() {
    assertSameRows(RECENT_COMMENTS, true, true);
  }

  @Test
  void aCountPerFriendCountsEveryWalk() {
    assertSameRows(COMMENTS_PER_FRIEND, true, true);
  }

  @Test
  void aggregatesAndPlainRowsSeeEveryWalk() {
    assertSameRows("MATCH (p:Person {id: 7})-[:knows*1..2]-(f:Person) RETURN f.id", true, false);
    assertSameRows(
        "MATCH (p:Person {id: 7})-[:knows*1..3]-(f:Person)"
            + " RETURN count(*), sum(f.id), avg(f.id), min(f.id)",
        true,
        false);
    assertSameRows(
        "MATCH (p:Person {id: 7})-[:knows*1..2]-(f:Person)<-[:hasMember]-(forum:Forum)"
            + " RETURN forum.id, count(*)",
        true,
        false);
    assertSameRows(
        "MATCH (p:Person)-[:knows*2..2]->(f:Person) WHERE p.id < 5 RETURN p.id, f.id, count(*)",
        true,
        false);
  }

  @Test
  void anOrderBySkipsAndLimitsByWalks() {
    assertSameRows(
        "MATCH (p:Person {id: 7})-[:knows*1..2]-(f:Person) RETURN f.id ORDER BY f.id SKIP 3 LIMIT"
            + " 7",
        true,
        true);
    assertSameRows(
        "MATCH (p:Person {id: 7})-[:knows*1..2]-(f:Person) RETURN f.id ORDER BY f.id DESC",
        true,
        true);
  }

  @Test
  void aLimitOrSkipOnTheWayKeepsEveryWalk() {
    // The limit exceeds every walk, so the rows are deterministic.
    assertSameRows(
        "MATCH (p:Person {id: 7})-[:knows*1..2]-(f:Person) WITH f LIMIT 1000 RETURN count(*)",
        false,
        false);
    assertSameRows(
        "MATCH (p:Person {id: 7})-[:knows*1..2]-(f:Person) WITH f SKIP 0 RETURN count(*)",
        false,
        false);
  }

  @Test
  void aTrailIsNotAPlainWalk() {
    assertSameRows(
        "MATCH (p:Person {id: 7})-[:knows* TRAIL 1..2]-(f:Person) RETURN count(*)", false, false);
  }

  @Test
  void aDistinctConsumerStaysDistinct() {
    PassSequence both =
        OptimizerRules.only(List.of("DistinctRecursiveWalks", "WeightedRecursiveWalks")).sequence();
    String query = "MATCH (p:Person {id: 7})-[:knows*1..2]-(f:Person) RETURN count(DISTINCT f.id)";
    InMemoryQueries.Outcome ruled = run(query, both, 1);
    String explain = ruled.plan().explain();
    assertTrue(explain.contains("distinct-walks"), explain);
    assertFalse(explain.contains("weighted-walks"), explain);
    assertEquals(run(query, PassSequence.nativeOrder(), 1).rows(), ruled.rows());
  }
}
