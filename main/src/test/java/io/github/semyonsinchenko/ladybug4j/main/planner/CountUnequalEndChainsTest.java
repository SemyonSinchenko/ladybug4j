package io.github.semyonsinchenko.ladybug4j.main.planner;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.Multiplicity;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.StoredDirections;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizedPlan;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A count chain under {@code id(a) <> id(b)}, {@code a} an end node and {@code b} two or three hops
 * from it of the same table, is counted as the chain count minus the paths in which {@code a} and
 * {@code b} are the same row, and equals the row plan's count.
 *
 * <p>The hand graph: {@code P} rows {@code p0..p4}, {@code T} rows {@code t0..t2}. {@code K}:
 * {@code p0->p1, p1->p2, p2->p0, p1->p1} (a self-loop), {@code p3->p1, p3->p1} (a multi-edge).
 * {@code I}: {@code p0->t0, p1->t0, p1->t1, p1->t1} (a multi-edge), {@code p2->t0, p2->t2, p3->t1};
 * {@code p4} has no rows.
 */
@Timeout(300)
class CountUnequalEndChainsTest {

  private static final int[][] KNOWS = {{0, 1}, {1, 2}, {2, 0}, {1, 1}, {3, 1}, {3, 1}};
  private static final int[][] TAGS = {{0, 0}, {1, 0}, {1, 1}, {1, 1}, {2, 0}, {2, 2}, {3, 1}};

  private static InMemoryTables tables(int persons, int tags, int[][] knows, int[][] interests) {
    return tables(persons, tags, knows, interests, StoredDirections.BOTH);
  }

  private static InMemoryTables tables(
      int persons, int tags, int[][] knows, int[][] interests, StoredDirections knowsStored) {
    TestCatalog catalog =
        new TestCatalog()
            .node("P", "id", property("id", LogicalTypeId.INT64))
            .node("T", "id", property("id", LogicalTypeId.INT64))
            .rel("K", "P", "P", knowsStored, Multiplicity.MANY, Multiplicity.MANY)
            .rel("I", "P", "T");
    Object[] personIds = new Object[persons];
    for (int i = 0; i < persons; i++) personIds[i] = (long) i;
    Object[] tagIds = new Object[tags];
    for (int i = 0; i < tags; i++) tagIds[i] = (long) i;
    InMemoryTables.Builder builder =
        InMemoryTables.builder(catalog).column("P", "id", personIds).column("T", "id", tagIds);
    for (int[] edge : knows) builder.edge("K", edge[0], edge[1]);
    for (int[] edge : interests) builder.edge("I", edge[0], edge[1]);
    return builder.build();
  }

  /** The rewritten count at one and three workers, equal to the row plan's. */
  private static long unequalEndCount(InMemoryTables tables, String cypher) {
    InMemoryStorage storage = InMemoryStorage.of(tables);
    PlannerStatistics statistics = InMemoryStatistics.of(storage);
    OptimizedPlan rewritten = CountChainQueriesTest.optimize(storage, statistics, cypher, true);
    assertEquals(
        LogicalOperatorType.COUNT_EXTEND_CHAIN,
        CountChainQueriesTest.countInput(rewritten.plan()).type(),
        rewritten.trace().render() + rewritten.plan().explain());
    assertTrue(
        rewritten.trace().render().contains("with unequal ends"), rewritten.trace().render());
    long reference =
        CountChainQueriesTest.count(
            storage, CountChainQueriesTest.optimize(storage, statistics, cypher, false).plan(), 1);
    for (int threads : new int[] {1, 3, 8}) {
      assertEquals(
          reference,
          CountChainQueriesTest.count(storage, rewritten.plan(), threads),
          cypher + " at " + threads + " workers");
    }
    return reference;
  }

  /** The trace of {@code cypher}, whose count is not rewritten into a chain. */
  private static String declined(InMemoryTables tables, String cypher) {
    InMemoryStorage storage = InMemoryStorage.of(tables);
    OptimizedPlan optimized =
        CountChainQueriesTest.optimize(storage, InMemoryStatistics.of(storage), cypher, true);
    assertNotEquals(
        LogicalOperatorType.COUNT_EXTEND_CHAIN,
        CountChainQueriesTest.countInput(optimized.plan()).type(),
        optimized.plan().explain());
    return optimized.trace().render();
  }

  private static final String Q5 = "MATCH (t1:T)<-[:I]-(m:P)<-[:K]-(c:P)-[:I]->(t2:T) WHERE ";

  @Test
  void aThreeHopChainSubtractsTheSharedEndRowsWithMultiplicities() {
    // K rows (c, m) and the tags of m and c: (p0,p1) 1x3 rows, shared t0 1*1; (p1,p2) 3x2, t0 1*1;
    // (p2,p0) 2x1, t0 1*1; (p1,p1) 3x3, t0 1*1 + t1 2*2; (p3,p1) twice, 3x1, t1 2*1 each.
    // Chain 3 + 6 + 2 + 9 + 3 + 3 = 26, equal ends 1 + 1 + 1 + 5 + 2 + 2 = 12.
    try (InMemoryTables tables = tables(5, 3, KNOWS, TAGS)) {
      assertEquals(14, unequalEndCount(tables, Q5 + "id(t1) <> id(t2) RETURN count(*)"));
      assertEquals(14, unequalEndCount(tables, Q5 + "id(t2) <> id(t1) RETURN count(*)"));
      assertEquals(14, unequalEndCount(tables, Q5 + "t1 <> t2 RETURN count(*)"));
    }
  }

  @Test
  void aTwoHopChainSubtractsTheSquaredMultiplicities() {
    // Per middle person: p0 1 row (1 - 1), p1 3 rows (9 - 1 - 4), p2 2 rows (4 - 2), p3 1 (1 - 1).
    try (InMemoryTables tables = tables(5, 3, KNOWS, TAGS)) {
      assertEquals(
          6,
          unequalEndCount(
              tables, "MATCH (t1:T)<-[:I]-(m:P)-[:I]->(t2:T) WHERE t1 <> t2 RETURN count(*)"));
    }
  }

  @Test
  void aChainOverOneTableWithSelfLoopsAndBothDirections() {
    try (InMemoryTables tables = tables(5, 3, KNOWS, TAGS)) {
      unequalEndCount(
          tables,
          "MATCH (a:P)-[:K]->(b:P)-[:K]->(c:P)-[:K]->(d:P) WHERE id(a) <> id(d) RETURN count(*)");
      unequalEndCount(
          tables,
          "MATCH (a:P)<-[:K]-(b:P)-[:K]->(c:P)<-[:K]-(d:P) WHERE id(d) <> id(a) RETURN count(*)");
      unequalEndCount(tables, "MATCH (a:P)-[:K]->(b:P)-[:K]->(c:P) WHERE a <> c RETURN count(*)");
    }
  }

  @Test
  void anInequalityOfAnEndAndAnInnerNodeWeighsTheRestOfTheChain() {
    try (InMemoryTables tables = tables(5, 3, KNOWS, TAGS)) {
      // The LSQB q6 shape, from either end.
      assertTrue(
          unequalEndCount(
                  tables,
                  "MATCH (p1:P)-[:K]->(p2:P)-[:K]->(p3:P)-[:I]->(t:T) WHERE id(p1) <> id(p3)"
                      + " RETURN count(*)")
              > 0);
      unequalEndCount(
          tables,
          "MATCH (t:T)<-[:I]-(p3:P)<-[:K]-(p2:P)<-[:K]-(p1:P) WHERE id(p3) <> id(p1)"
              + " RETURN count(*)");
      unequalEndCount(
          tables,
          "MATCH (a:P)-[:K]->(b:P)-[:K]->(c:P)-[:K]->(d:P)-[:I]->(t:T) WHERE a <> d"
              + " RETURN count(*)");
      unequalEndCount(
          tables,
          "MATCH (a:P)-[:K]->(b:P)<-[:K]-(c:P)-[:K]->(d:P)-[:K]->(e:P)-[:I]->(t:T)"
              + " WHERE id(c) <> id(a) RETURN count(*)");
    }
  }

  @Test
  void anEmptyTableCountsZero() {
    try (InMemoryTables tables = tables(5, 3, KNOWS, new int[0][])) {
      assertEquals(0, unequalEndCount(tables, Q5 + "id(t1) <> id(t2) RETURN count(*)"));
    }
  }

  @Test
  void otherFiltersAndShapesKeepTheRowPlan() {
    try (InMemoryTables tables = tables(5, 3, KNOWS, TAGS)) {
      declined(tables, Q5 + "id(t1) = id(t2) RETURN count(*)");
      assertTrue(
          declined(tables, Q5 + "id(m) <> id(c) RETURN count(*)")
              .contains("names no end of the chain"));
      assertTrue(
          declined(
                  tables,
                  "MATCH (a:P)-[:K]->(b:P)-[:K]->(c:P)-[:K]->(d:P)-[:K]->(e:P)"
                      + " WHERE id(a) <> id(e) RETURN count(*)")
              .contains("is not between nodes two or three hops apart"));
      assertTrue(
          declined(
                  tables,
                  "MATCH (a:P)-[:K]->(b:P)-[:K]->(c:P)-[:I]->(t:T) WHERE id(a) <> id(t)"
                      + " RETURN count(*)")
              .contains("compares different tables"));
      declined(tables, Q5 + "id(t1) <> id(t2) AND m.id > 0 RETURN count(*)");
    }
  }

  /**
   * The equal-ends term copies the first hop's rows grouped by the middle node: from the opposite
   * stored direction where the table has it, otherwise by transposing the hop's own rows; a closing
   * hop that reads the first hop's rows the other way round shares that copy (the LSQB q5 shape). A
   * chain over a table stored forward only or both ways, over several morsels and workers, counts
   * what the row plan counts.
   */
  @Test
  void everyStoredDirectionCountsWhatTheRowPlanCounts() {
    int persons = 7000;
    int tags = 40;
    Random random = new Random(110);
    int[][] knows = new int[9000][];
    for (int e = 0; e < knows.length; e++) {
      knows[e] = new int[] {random.nextInt(persons), random.nextInt(persons)};
    }
    int[][] interests = new int[14000][];
    for (int e = 0; e < interests.length; e++) {
      interests[e] = new int[] {random.nextInt(persons), random.nextInt(tags)};
    }
    String forward =
        "MATCH (a:P)-[:K]->(b:P)-[:K]->(c:P)-[:K]->(d:P) WHERE id(a) <> id(d) RETURN count(*)";
    String backward =
        "MATCH (a:P)<-[:K]-(b:P)<-[:K]-(c:P)<-[:K]-(d:P) WHERE id(a) <> id(d) RETURN count(*)";
    String shared =
        "MATCH (a:P)<-[:K]-(b:P)<-[:K]-(c:P)-[:K]->(d:P) WHERE id(a) <> id(d) RETURN count(*)";
    long forwardCount;
    // Stored forward only (a backward-only table cannot be queried), the first hop's opposite
    // direction is missing, so its rows are transposed.
    try (InMemoryTables tables = tables(persons, tags, knows, interests, StoredDirections.FWD)) {
      forwardCount = unequalEndCount(tables, forward);
      assertTrue(forwardCount > 0);
    }
    try (InMemoryTables tables = tables(persons, tags, knows, interests)) {
      assertEquals(forwardCount, unequalEndCount(tables, forward));
      assertTrue(unequalEndCount(tables, backward) > 0);
      assertTrue(unequalEndCount(tables, shared) > 0);
    }
    try (InMemoryTables tables = tables(persons, tags, knows, interests)) {
      assertTrue(unequalEndCount(tables, Q5 + "id(t1) <> id(t2) RETURN count(*)") > 0);
    }
  }

  @Test
  void manyMorselsAgreeWithTheRowPlan() {
    int persons = 7000;
    int tags = 40;
    Random random = new Random(97);
    int[][] knows = new int[9000][];
    for (int e = 0; e < knows.length; e++) {
      knows[e] = new int[] {random.nextInt(persons), random.nextInt(persons)};
    }
    int[][] interests = new int[14000][];
    for (int e = 0; e < interests.length; e++) {
      interests[e] = new int[] {random.nextInt(persons), random.nextInt(tags)};
    }
    try (InMemoryTables tables = tables(persons, tags, knows, interests)) {
      assertTrue(unequalEndCount(tables, Q5 + "id(t1) <> id(t2) RETURN count(*)") > 0);
      unequalEndCount(
          tables, "MATCH (t1:T)<-[:I]-(m:P)-[:I]->(t2:T) WHERE t1 <> t2 RETURN count(*)");
      unequalEndCount(
          tables,
          "MATCH (p1:P)-[:K]->(p2:P)-[:K]->(p3:P)-[:I]->(t:T) WHERE id(p1) <> id(p3)"
              + " RETURN count(*)");
    }
  }
}
