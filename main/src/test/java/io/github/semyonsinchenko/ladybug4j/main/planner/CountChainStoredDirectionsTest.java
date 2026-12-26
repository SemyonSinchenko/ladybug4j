package io.github.semyonsinchenko.ladybug4j.main.planner;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.binder.bound.ParameterValues;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.Multiplicity;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.StoredDirections;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizedPlan;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerRules;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.parser.Parser;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.processor.testing.TestConstants;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Count-chain rewrites over relationship tables stored in one direction (optimizer rules spec
 * "Count-chain rewrites read stored directions only"): a chain, a tree, a chain with unequal ends
 * and an anti-edge chain are rewritten only when every hop reads a direction its table stores,
 * oriented from the other end or another root when that makes every hop stored, and otherwise keep
 * the row plan with a trace line. Every count equals the row plan's.
 *
 * <p>The graph: {@code P} rows {@code p0..p59}, {@code M} rows {@code m0..m199}, {@code T} rows
 * {@code t0..t9}, seeded random edges. {@code K: P->P} is stored as the test says; {@code C: M->P}
 * and {@code H: M->T} are stored both ways; {@code L: P->M}, {@code R: M->M} and {@code W: M->P}
 * forward only.
 */
@Timeout(300)
class CountChainStoredDirectionsTest {

  private static final int PERSONS = 60;
  private static final int MESSAGES = 200;
  private static final int TAGS = 10;

  private static InMemoryTables tables(StoredDirections knows) {
    TestCatalog catalog =
        new TestCatalog()
            .node("P", "id", property("id", LogicalTypeId.INT64))
            .node("M", "id", property("id", LogicalTypeId.INT64))
            .node("T", "id", property("id", LogicalTypeId.INT64))
            .rel("K", "P", "P", knows, Multiplicity.MANY, Multiplicity.MANY)
            .rel("C", "M", "P")
            .rel("H", "M", "T")
            .rel("L", "P", "M", StoredDirections.FWD, Multiplicity.MANY, Multiplicity.MANY)
            .rel("R", "M", "M", StoredDirections.FWD, Multiplicity.MANY, Multiplicity.MANY)
            .rel("W", "M", "P", StoredDirections.FWD, Multiplicity.MANY, Multiplicity.MANY);
    InMemoryTables.Builder builder =
        InMemoryTables.builder(catalog)
            .column("P", "id", ids(PERSONS))
            .column("M", "id", ids(MESSAGES))
            .column("T", "id", ids(TAGS));
    Random random = new Random(126);
    for (int e = 0; e < 240; e++) {
      builder.edge("K", random.nextInt(PERSONS), random.nextInt(PERSONS));
    }
    builder.edge("K", 3, 3);
    builder.edge("K", 4, 5);
    builder.edge("K", 4, 5);
    for (int m = 0; m < MESSAGES; m++) {
      builder.edge("C", m, random.nextInt(PERSONS));
      builder.edge("W", m, random.nextInt(PERSONS));
      for (int t = 0; t < m % 3; t++) {
        builder.edge("H", m, random.nextInt(TAGS));
      }
      if (m % 4 != 0) {
        builder.edge("R", m, random.nextInt(MESSAGES));
      }
    }
    for (int e = 0; e < 300; e++) {
      builder.edge("L", random.nextInt(PERSONS), random.nextInt(MESSAGES));
    }
    return builder.build();
  }

  private static Object[] ids(int rows) {
    Object[] ids = new Object[rows];
    for (int row = 0; row < rows; row++) {
      ids[row] = (long) row;
    }
    return ids;
  }

  /** The count of {@code cypher} with the rewrites, checked against the row plan at 1-3 workers. */
  private static OptimizedPlan countedAsRowPlan(InMemoryStorage storage, String cypher) {
    PlannerStatistics statistics = InMemoryStatistics.of(storage);
    OptimizedPlan rewritten = CountChainQueriesTest.optimize(storage, statistics, cypher, true);
    long reference =
        CountChainQueriesTest.count(
            storage, CountChainQueriesTest.optimize(storage, statistics, cypher, false).plan(), 1);
    assertTrue(reference > 0, cypher);
    for (int threads : new int[] {1, 3}) {
      assertEquals(
          reference,
          CountChainQueriesTest.count(storage, rewritten.plan(), threads),
          cypher + " at " + threads + " workers\n" + rewritten.plan().explain());
    }
    return rewritten;
  }

  private static LogicalOperatorType countInput(OptimizedPlan plan) {
    return CountChainQueriesTest.countInput(plan.plan()).type();
  }

  @Test
  void aChainReadAgainstTheStoredDirectionIsWalkedFromItsOtherEnd() {
    try (InMemoryTables tables = tables(StoredDirections.FWD)) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      for (String cypher :
          List.of(
              "MATCH (a:P)<-[:K]-(b:P)<-[:K]-(c:P) RETURN count(*)",
              "MATCH (a:P)-[:K]->(b:P)-[:K]->(c:P)-[:K]->(d:P) RETURN count(*)",
              "MATCH (a:P)<-[:K]-(b:P)<-[:K]-(c:P)<-[:K]-(d:P) RETURN count(*)")) {
        OptimizedPlan plan = countedAsRowPlan(storage, cypher);
        assertEquals(LogicalOperatorType.COUNT_EXTEND_CHAIN, countInput(plan), cypher);
      }
    }
  }

  @Test
  void theProposalsBackwardChainWithUnequalEndsIsCountedForward() {
    String cypher =
        "MATCH (a:P)<-[:K]-(b:P)<-[:K]-(c:P)<-[:K]-(d:P) WHERE id(a) <> id(d) RETURN count(*)";
    try (InMemoryTables tables = tables(StoredDirections.FWD)) {
      OptimizedPlan plan = countedAsRowPlan(InMemoryStorage.of(tables), cypher);
      assertEquals(LogicalOperatorType.COUNT_EXTEND_CHAIN, countInput(plan), plan.plan().explain());
      assertTrue(plan.trace().render().contains("with unequal ends"), plan.trace().render());
    }
    // Two-hop span from the end the inequality names, walked forward from a.
    String twoHop =
        "MATCH (a:P)-[:K]->(b:P)-[:K]->(c:P)-[:K]->(d:P) WHERE id(a) <> id(c) RETURN count(*)";
    try (InMemoryTables tables = tables(StoredDirections.FWD)) {
      OptimizedPlan plan = countedAsRowPlan(InMemoryStorage.of(tables), twoHop);
      assertEquals(LogicalOperatorType.COUNT_EXTEND_CHAIN, countInput(plan), plan.plan().explain());
    }
  }

  @Test
  void aChainThatNeedsAnUnstoredDirectionFromEitherEndKeepsTheRowPlan() {
    try (InMemoryTables tables = tables(StoredDirections.FWD)) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      for (String cypher :
          List.of(
              "MATCH (a:P)<-[:K]-(b:P)-[:K]->(c:P) RETURN count(*)",
              "MATCH (a:P)-[:K]->(b:P)<-[:K]-(c:P) RETURN count(*)",
              // The inequality fixes the walk at a, whose first hop reads K backward.
              "MATCH (a:P)<-[:K]-(b:P)<-[:K]-(c:P)<-[:K]-(d:P)<-[:K]-(e:P) WHERE id(a) <> id(c)"
                  + " RETURN count(*)")) {
        OptimizedPlan plan = countedAsRowPlan(storage, cypher);
        assertNotEquals(LogicalOperatorType.COUNT_EXTEND_CHAIN, countInput(plan), cypher);
        assertTrue(
            plan.trace().render().contains("COUNT_EXTEND_CHAIN declined, the hop over")
                && plan.trace().render().contains("which K does not store"),
            plan.trace().render());
      }
    }
  }

  @Test
  void chainsOverTablesStoredBothWaysAreWalkedAsBefore() {
    try (InMemoryTables tables = tables(StoredDirections.BOTH)) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      for (String cypher :
          List.of(
              "MATCH (a:P)<-[:K]-(b:P)-[:K]->(c:P) RETURN count(*)",
              "MATCH (a:P)<-[:K]-(b:P)<-[:K]-(c:P)<-[:K]-(d:P) WHERE id(a) <> id(d)"
                  + " RETURN count(*)")) {
        OptimizedPlan plan = countedAsRowPlan(storage, cypher);
        assertEquals(LogicalOperatorType.COUNT_EXTEND_CHAIN, countInput(plan), cypher);
      }
    }
  }

  private static final PassSequence TREES =
      OptimizerRules.only(List.of("CountExtendTrees")).sequence();

  private static List<List<Object>> rows(
      InMemoryStorage storage, String query, PassSequence sequence, int threads) {
    return InMemoryQueries.execute(
            storage,
            InMemoryStatistics.of(storage),
            query,
            ExecutionOptions.withThreads(threads),
            CodegenOptions.defaults(),
            sequence)
        .rows();
  }

  private static String treeTrace(InMemoryStorage storage, String query) {
    List<List<Object>> expected = rows(storage, query, PassSequence.nativeOrder(), 1);
    assertTrue((Long) expected.getFirst().getFirst() > 0, query);
    for (int threads : new int[] {1, 3}) {
      assertEquals(expected, rows(storage, query, TREES, threads), query + " at " + threads);
    }
    PlannerStatistics statistics = InMemoryStatistics.of(storage);
    BoundStatement bound =
        Binder.bind(
            Parser.parseQuery(query).getFirst(),
            storage.catalog(),
            FunctionRegistry.builtIn(),
            TestConstants.evaluator(),
            ParameterValues.empty(),
            "UTC");
    return Optimizer.optimize(
            bound, Planner.plan(bound), Optional.of(statistics), statistics.snapshotId(), TREES)
        .trace()
        .render();
  }

  @Test
  void aTreeWhoseCentreReadsAnUnstoredDirectionIsRootedAtAnotherNode() {
    // From the centre m, the hop to l reads L backward, which L does not store; rooted at l every
    // hop reads forward.
    String query = "MATCH (t:T)<-[:H]-(m:M)-[:C]->(c:P), (m)<-[:L]-(l:P) RETURN count(*)";
    try (InMemoryTables tables = tables(StoredDirections.BOTH)) {
      String trace = treeTrace(InMemoryStorage.of(tables), query);
      assertTrue(trace.contains("COUNT_EXTEND_CHAIN of a tree of 3 hops from l"), trace);
    }
  }

  @Test
  void aTreeWithNoRootingOverStoredDirectionsKeepsTheRowPlan() {
    // Rooted at r the hop m->l reads L backward; rooted at l the hop m->r reads R backward; every
    // other root reaches both.
    String query =
        "MATCH (t:T)<-[:H]-(m:M)-[:C]->(c:P), (m)<-[:L]-(l:P), (m)<-[:R]-(r:M) RETURN count(*)";
    try (InMemoryTables tables = tables(StoredDirections.BOTH)) {
      String trace = treeTrace(InMemoryStorage.of(tables), query);
      assertTrue(trace.contains("declined, the hop over"), trace);
      assertTrue(trace.contains("does not store"), trace);
    }
  }

  private static final String Q9 =
      "MATCH (p1:P)-[:K]->(p2:P)-[:K]->(p3:P)-[:L]->(m:M) WHERE NOT (p1)-[:K]->(p3)"
          + " AND id(p1) <> id(p3) RETURN count(*)";

  @Test
  void anAntiEdgeChainOverATableStoredForwardKeepsTheRowPlan() {
    // Stored forward only, the planner cannot extend the prefix both ways from the middle node, so
    // the anti-edge shape does not occur; the rewrite's own both-directions check is the guard
    // behind it.
    try (InMemoryTables tables = tables(StoredDirections.FWD)) {
      OptimizedPlan plan = countedAsRowPlan(InMemoryStorage.of(tables), Q9);
      assertNotEquals(LogicalOperatorType.COUNT_ANTI_EDGE_CHAIN, countInput(plan));
      assertTrue(
          plan.trace().render().contains("COUNT_ANTI_EDGE_CHAIN declined"), plan.trace().render());
    }
    try (InMemoryTables tables = tables(StoredDirections.BOTH)) {
      OptimizedPlan plan = countedAsRowPlan(InMemoryStorage.of(tables), Q9);
      assertEquals(
          LogicalOperatorType.COUNT_ANTI_EDGE_CHAIN, countInput(plan), plan.trace().render());
    }
  }

  @Test
  void anAntiEdgeChainWhoseSuffixReadsAnUnstoredDirectionKeepsTheRowPlan() {
    // The suffix is walked from p3: over L it reads forward, over W (stored M->P) backward.
    String stored =
        "MATCH (p1:P)-[:K]->(p2:P)-[:K]->(p3:P)-[:L]->(m:M) WHERE NOT (p1)-[:K]->(p3)"
            + " AND id(p1) <> id(p3) RETURN count(*)";
    String unstored =
        "MATCH (p1:P)-[:K]->(p2:P)-[:K]->(p3:P)<-[:W]-(m:M) WHERE NOT (p1)-[:K]->(p3)"
            + " AND id(p1) <> id(p3) RETURN count(*)";
    try (InMemoryTables tables = tables(StoredDirections.BOTH)) {
      InMemoryStorage storage = InMemoryStorage.of(tables);
      OptimizedPlan forward = countedAsRowPlan(storage, stored);
      assertEquals(
          LogicalOperatorType.COUNT_ANTI_EDGE_CHAIN, countInput(forward), forward.trace().render());
      OptimizedPlan plan = countedAsRowPlan(storage, unstored);
      assertNotEquals(LogicalOperatorType.COUNT_ANTI_EDGE_CHAIN, countInput(plan));
      assertTrue(
          plan.trace().render().contains("COUNT_ANTI_EDGE_CHAIN declined, the hop over"),
          plan.trace().render());
    }
  }
}
