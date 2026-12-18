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
import io.github.semyonsinchenko.ladybug4j.optimizer.PlannerStatistics;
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
 * The opt-in rule {@code DistinctRecursiveWalks} (optimizer rules spec "Distinct recursive walks
 * rule"): a plain walk extend whose consumers depend on the set of its rows only emits each level
 * entry once, with the rows of the native plan at one and several workers; a row-counting consumer,
 * a {@code LIMIT} on the way or a trail pattern keeps one row per walk.
 */
@Timeout(300)
class DistinctRecursiveWalksTest {

  private static final int PERSONS = 40;
  private static final int FORUMS = 6;

  /**
   * Person {@code p} knows {@code p + 1}, {@code p + 2} and {@code p + 3}, so two-hop walks over
   * both directions reach most persons several times; forum {@code f} has every person {@code p}
   * with {@code p % FORUMS == f} or {@code p % 5 == f} as a member.
   */
  private static final InMemoryStorage STORAGE = storage();

  private static final PlannerStatistics STATISTICS = InMemoryStatistics.of(STORAGE);
  private static final PassSequence RULE =
      OptimizerRules.of(List.of("DistinctRecursiveWalks"), List.of()).sequence();

  /** The shape of LDBC ic05: members of the forums of friends within two hops, counted distinct. */
  static final String FORUM_MEMBERS =
      "MATCH (p:Person {id: 7})-[:knows*1..2]-(f:Person)<-[:hasMember]-(forum:Forum)"
          + " WHERE f.id <> 7 RETURN forum.id, count(DISTINCT f) AS members";

  private static InMemoryStorage storage() {
    TestCatalog schema =
        new TestCatalog()
            .node("Person", "id", property("id", LogicalTypeId.INT64))
            .node("Forum", "id", property("id", LogicalTypeId.INT64))
            .rel("knows", "Person", "Person")
            .rel("hasMember", "Forum", "Person");
    Object[] persons = new Object[PERSONS];
    for (int p = 0; p < PERSONS; p++) {
      persons[p] = (long) p;
    }
    Object[] forums = new Object[FORUMS];
    for (int f = 0; f < FORUMS; f++) {
      forums[f] = 100L + f;
    }
    InMemoryTables.Builder tables =
        InMemoryTables.builder(schema)
            .column("Person", "id", persons)
            .column("Forum", "id", forums);
    for (int p = 0; p < PERSONS; p++) {
      for (int k = 1; k <= 3; k++) {
        if (p + k < PERSONS) {
          tables.edge("knows", p, p + k);
        }
      }
    }
    for (int f = 0; f < FORUMS; f++) {
      for (int p = 0; p < PERSONS; p++) {
        if (p % FORUMS == f || p % 5 == f) {
          tables.edge("hasMember", f, p);
        }
      }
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

  /** Runs {@code query} natively and with the rule at 1 and 4 workers; returns native's walks. */
  private static long assertSameRows(String query, boolean marked) {
    InMemoryQueries.Outcome nativePlan = run(query, PassSequence.nativeOrder(), 1);
    String nativeExplain = nativePlan.plan().explain();
    assertFalse(nativeExplain.contains("distinct-walks"), nativeExplain);
    long walks = recursiveRows(nativePlan);
    assertTrue(walks > 0, nativeExplain);
    List<List<Object>> expected = sorted(nativePlan.rows());
    for (int threads : new int[] {1, 4}) {
      InMemoryQueries.Outcome ruled = run(query, RULE, threads);
      String explain = ruled.plan().explain();
      assertEquals(marked, explain.contains("distinct-walks"), explain);
      assertEquals(expected, sorted(ruled.rows()), query + " at " + threads + " workers");
      long rows = recursiveRows(ruled);
      if (marked) {
        assertTrue(rows < walks, "rows " + rows + ", walks " + walks + "\n" + explain);
      } else {
        assertEquals(walks, rows, explain);
      }
    }
    return walks;
  }

  @Test
  void aDistinctCountOverJoinsEmitsEachLevelEntryOnce() {
    assertSameRows(FORUM_MEMBERS, true);
  }

  @Test
  void aDistinctProjectionIsSetOnly() {
    assertSameRows("MATCH (p:Person {id: 7})-[:knows*1..2]-(f:Person) RETURN DISTINCT f.id", true);
    assertSameRows(
        "MATCH (p:Person {id: 7})-[:knows*2..2]->(f:Person) WHERE f.id > 8"
            + " RETURN min(f.id), max(f.id), count(DISTINCT f.id)",
        true);
  }

  @Test
  void rowCountingConsumersKeepEveryWalk() {
    assertSameRows(
        "MATCH (p:Person {id: 7})-[:knows*1..2]-(f:Person)<-[:hasMember]-(forum:Forum)"
            + " RETURN forum.id, count(*)",
        false);
    assertSameRows("MATCH (p:Person {id: 7})-[:knows*1..2]-(f:Person) RETURN sum(f.id)", false);
    assertSameRows("MATCH (p:Person {id: 7})-[:knows*1..2]-(f:Person) RETURN f.id", false);
  }

  @Test
  void aLimitOnTheWayKeepsEveryWalk() {
    // The limit exceeds every walk, so the rows are deterministic.
    assertSameRows(
        "MATCH (p:Person {id: 7})-[:knows*1..2]-(f:Person) WITH f LIMIT 1000"
            + " RETURN count(DISTINCT f)",
        false);
  }

  @Test
  void aTrailIsNotAPlainWalk() {
    assertSameRows(
        "MATCH (p:Person {id: 7})-[:knows* TRAIL 1..2]-(f:Person) RETURN count(DISTINCT f)", false);
  }
}
