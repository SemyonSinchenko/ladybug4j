package io.github.semyonsinchenko.ladybug4j.main.planner;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.catalog.Catalog;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizedPlan;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.DirectionStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.NodeTableStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.PrimaryKeyIndex;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.RelGroupStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.StatisticsSource;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.parser.Parser;
import io.github.semyonsinchenko.ladybug4j.planner.plan.IndexAccessMode;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalMapper;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatches;
import io.github.semyonsinchenko.ladybug4j.processor.TaskScheduler;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.processor.testing.TestConstants;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import io.github.semyonsinchenko.ladybug4j.storage.transaction.Transaction;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The count-chain rewrites end to end over in-memory graphs: {@code COUNT_EXTEND_CHAIN} and {@code
 * COUNT_ANTI_EDGE_CHAIN} replace the aggregate, count what the unrewritten plan counts, and decline
 * on a property filter with the filter named in the trace.
 *
 * <p>The hand graph: {@code A} rows {@code a0..a2}, {@code B} rows {@code b0..b3}, {@code C} rows
 * {@code c0, c1}, one {@code Z} row. {@code AB}: {@code a0->b0, a0->b1, a1->b1, a1->b1} (a
 * multi-edge). {@code R}: {@code b0->b1, b1->b1} (a self-loop), {@code b1->b2, b2->b3, b0->b1} (a
 * multi-edge). {@code BC}: {@code b1->c0, b2->c0, b3->c1}. {@code CZ} has no rows.
 */
@Timeout(300)
class CountChainQueriesTest {

  private static InMemoryTables tables;
  private static InMemoryStorage storage;
  private static PlannerStatistics statistics;

  @BeforeAll
  static void createTables() {
    TestCatalog catalog =
        new TestCatalog()
            .node("A", "id", property("id", LogicalTypeId.INT64))
            .node("B", "id", property("id", LogicalTypeId.INT64))
            .node("C", "id", property("id", LogicalTypeId.INT64))
            .node("Z", "id", property("id", LogicalTypeId.INT64))
            .rel("AB", "A", "B")
            .rel("R", "B", "B")
            .rel("BC", "B", "C")
            .rel("CZ", "C", "Z");
    tables =
        InMemoryTables.builder(catalog)
            .column("A", "id", 0L, 1L, 2L)
            .column("B", "id", 0L, 1L, 2L, 3L)
            .column("C", "id", 0L, 1L)
            .column("Z", "id", 0L)
            .edge("AB", 0, 0)
            .edge("AB", 0, 1)
            .edge("AB", 1, 1)
            .edge("AB", 1, 1)
            .edge("R", 0, 1)
            .edge("R", 1, 1)
            .edge("R", 1, 2)
            .edge("R", 2, 3)
            .edge("R", 0, 1)
            .edge("BC", 1, 0)
            .edge("BC", 2, 0)
            .edge("BC", 3, 1)
            .build();
    storage = InMemoryStorage.of(tables);
    statistics = InMemoryStatistics.of(storage);
  }

  @AfterAll
  static void closeTables() {
    tables.close();
  }

  static OptimizedPlan optimize(
      InMemoryStorage storage, PlannerStatistics statistics, String cypher, boolean rewrite) {
    BoundStatement bound =
        Binder.bind(
            Parser.parseQuery(cypher).getFirst(),
            storage.catalog(),
            FunctionRegistry.builtIn(),
            TestConstants.evaluator());
    PassSequence passes = PassSequence.nativeOrder();
    if (!rewrite) {
      passes = passes.replace("CountRelTableOptimizer", IDENTITY);
    }
    return Optimizer.optimize(bound, Optional.of(statistics), statistics.snapshotId(), passes);
  }

  /** A pass that keeps the plan, standing in for the relationship-count rewrites. */
  private static final OptimizerRule IDENTITY =
      new OptimizerRule() {
        @Override
        public String name() {
          return "CountRelTableOptimizer";
        }

        @Override
        public LogicalOperator apply(LogicalOperator root, RuleContext context) {
          return root;
        }
      };

  static long count(InMemoryStorage storage, LogicalPlan plan, int threads) {
    PhysicalPlan physical = PhysicalMapper.map(plan, storage.view());
    List<List<Object>> rows =
        InMemoryQueries.execute(storage, physical, ExecutionOptions.withThreads(threads));
    assertEquals(1, rows.size(), plan.explain());
    return (Long) rows.getFirst().getFirst();
  }

  static LogicalOperator countInput(LogicalPlan plan) {
    LogicalOperator current = plan.root();
    while (!current.children().isEmpty()) {
      current = current.children().getFirst();
    }
    return current;
  }

  /** The rewritten count at one and three workers, after checking it against the plain plan. */
  private static long rewrittenCount(String cypher, LogicalOperatorType expected) {
    OptimizedPlan rewritten = optimize(storage, statistics, cypher, true);
    assertEquals(expected, countInput(rewritten.plan()).type(), rewritten.plan().explain());
    LogicalPlan plain = optimize(storage, statistics, cypher, false).plan();
    long reference = count(storage, plain, 1);
    for (int threads : new int[] {1, 3}) {
      assertEquals(reference, count(storage, rewritten.plan(), threads), threads + " workers");
    }
    return reference;
  }

  @Test
  void aChainOverMultiEdgesAndASelfLoopCountsEveryWalk() {
    // By b: AB rows into b0 (1) and b1 (3); R rows from b0 (b0->b1 twice) and b1 (b1->b1,
    // b1->b2) each reach one BC row: 1 * 2 + 3 * 2.
    assertEquals(
        8,
        rewrittenCount(
            "MATCH (a:A)-[:AB]->(b:B)-[:R]->(c:B)-[:BC]->(d:C) RETURN count(*)",
            LogicalOperatorType.COUNT_EXTEND_CHAIN));
  }

  @Test
  void aBackwardHopCountsTheReverseRows() {
    // R rows into b1 come from b0, b0, b1, of which only b1 has a BC row; b2's from b1: 3 * 1.
    assertEquals(
        3,
        rewrittenCount(
            "MATCH (a:A)-[:AB]->(b:B)<-[:R]-(c:B)-[:BC]->(d:C) RETURN count(*)",
            LogicalOperatorType.COUNT_EXTEND_CHAIN));
  }

  @Test
  void anEmptyHopCountsZero() {
    assertEquals(
        0,
        rewrittenCount(
            "MATCH (a:A)-[:AB]->(b:B)-[:BC]->(c:C)-[:CZ]->(z:Z) RETURN count(*)",
            LogicalOperatorType.COUNT_EXTEND_CHAIN));
  }

  static final String SEVEN_HOPS =
      "MATCH (a:A)-[:AB]->(x1:B)-[:R]->(x2:B)-[:R]->(x3:B)-[:BC]->(c:C)<-[:BC]-(y3:B)"
          + "<-[:R]-(y2:B)<-[:AB]-(a2:A)";

  @Test
  void aSevenHopChainIsCountedWithoutEnumeratingPaths() {
    // Walks from A reach c0 10 times and c1 3 times over AB, R, R, BC (B counts 1, 3, 0, 0; then
    // 0, 5, 3, 0; then 0, 5, 5, 3); over AB, R, BC they reach c0 8 times and c1 never: 10 * 8.
    OptimizedPlan rewritten = optimize(storage, statistics, SEVEN_HOPS + " RETURN count(*)", true);
    PhysicalPlan physical = PhysicalMapper.map(rewritten.plan(), storage.view());
    for (var pipeline : physical.pipelines()) {
      for (var operator : pipeline.operators()) {
        assertFalse(
            operator.type() == PhysicalOperatorType.SCAN_REL_TABLE
                || operator.type() == PhysicalOperatorType.HASH_JOIN_PROBE,
            physical.explain());
      }
    }
    assertEquals(
        80,
        rewrittenCount(SEVEN_HOPS + " RETURN count(*)", LogicalOperatorType.COUNT_EXTEND_CHAIN));
    assertTrue(
        rewritten.trace().render().contains("COUNT_EXTEND_CHAIN of 7 hops"),
        rewritten.trace().render());
  }

  @Test
  void aFilteredChainIsNotRewrittenAndTheTraceNamesTheFilter() {
    OptimizedPlan optimized =
        optimize(storage, statistics, SEVEN_HOPS + " WHERE x2.id > 0 RETURN count(*)", true);
    for (LogicalOperator operator : optimized.plan().operators()) {
      assertFalse(
          operator.type() == LogicalOperatorType.COUNT_EXTEND_CHAIN, optimized.plan().explain());
    }
    assertTrue(
        optimized
            .trace()
            .render()
            .contains(
                "COUNT_EXTEND_CHAIN declined, the filter GREATER_THAN(x2.id,0) is in the chain"),
        optimized.trace().render());
  }

  @Test
  void aSingleHopStaysADirectCountCandidate() {
    OptimizedPlan optimized =
        optimize(storage, statistics, "MATCH (a:A)-[:AB]->(b:B) RETURN count(*)", true);
    assertInstanceOf(LogicalOperator.CountRelTable.class, countInput(optimized.plan()));
  }

  /** Enough B rows for several morsels per hop, so three workers split every hop. */
  private static InMemoryTables manyMorsels() {
    TestCatalog catalog =
        new TestCatalog()
            .node("A", "id", property("id", LogicalTypeId.INT64))
            .node("B", "id", property("id", LogicalTypeId.INT64))
            .rel("AB", "A", "B")
            .rel("R", "B", "B");
    int as = 50;
    int bs = 7000;
    Object[] aIds = new Object[as];
    Object[] bIds = new Object[bs];
    for (int i = 0; i < as; i++) aIds[i] = (long) i;
    for (int i = 0; i < bs; i++) bIds[i] = (long) i;
    InMemoryTables.Builder builder =
        InMemoryTables.builder(catalog).column("A", "id", aIds).column("B", "id", bIds);
    Random random = new Random(1246);
    for (int e = 0; e < 400; e++) builder.edge("AB", random.nextInt(as), random.nextInt(bs));
    for (int e = 0; e < 12000; e++) builder.edge("R", random.nextInt(bs), random.nextInt(bs));
    return builder.build();
  }

  private static final String MANY_MORSELS_QUERY =
      "MATCH (a:A)-[:AB]->(b1:B)-[:R]->(b2:B)-[:R]->(b3:B)<-[:R]-(b4:B) RETURN count(*)";

  @Test
  void manyMorselsAgreeWithThePlainPlan() {
    try (InMemoryTables big = manyMorsels()) {
      InMemoryStorage bigStorage = InMemoryStorage.of(big);
      PlannerStatistics bigStatistics = InMemoryStatistics.of(bigStorage);
      LogicalPlan rewritten = optimize(bigStorage, bigStatistics, MANY_MORSELS_QUERY, true).plan();
      assertEquals(LogicalOperatorType.COUNT_EXTEND_CHAIN, countInput(rewritten).type());
      long reference =
          count(
              bigStorage, optimize(bigStorage, bigStatistics, MANY_MORSELS_QUERY, false).plan(), 1);
      assertTrue(reference > 0);
      for (int threads : new int[] {1, 3}) {
        assertEquals(reference, count(bigStorage, rewritten, threads), threads + " workers");
      }
    }
  }

  @Test
  void anExpiredDeadlineStopsTheChainAndReleasesEveryLease() {
    try (InMemoryTables big = manyMorsels()) {
      InMemoryStorage bigStorage = InMemoryStorage.of(big);
      LogicalPlan rewritten =
          optimize(bigStorage, InMemoryStatistics.of(bigStorage), MANY_MORSELS_QUERY, true).plan();
      PhysicalPlan physical = PhysicalMapper.map(rewritten, bigStorage.view());
      MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
      try (TaskScheduler scheduler = TaskScheduler.create(3);
          Transaction transaction = bigStorage.transaction()) {
        MemoryScope scope = MemoryScope.create("count chain deadline", ScopeRole.QUERY);
        ExecutionContext context =
            ExecutionContext.create(
                transaction,
                governor,
                scope,
                new ExecutionOptions(3, Duration.ofNanos(1), Duration.ofSeconds(30)));
        try {
          assertThrows(
              RuntimeException.class,
              () -> ResultBatches.execute(scheduler, physical, context).close());
        } finally {
          scope.close();
        }
        assertEquals(0, governor.outstandingBytes());
      } finally {
        governor.close();
      }
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Anti-edge chain. P rows p0..p4, T rows t0, t1. K: p0->p1, p1->p2, p0->p2 and p2->p0 (the
  // negated edge in both directions), p1->p3, p3->p3 (a self-loop), p3->p1, p2->p1. I: p2->t0,
  // p2->t1, p0->t0, p3->t1, p1->t0.

  private static InMemoryTables antiTables(int[][] knows, int[][] interests, int persons) {
    TestCatalog catalog =
        new TestCatalog()
            .node("P", "id", property("id", LogicalTypeId.INT64))
            .node("T", "id", property("id", LogicalTypeId.INT64))
            .rel("K", "P", "P")
            .rel("I", "P", "T");
    Object[] ids = new Object[persons];
    for (int i = 0; i < persons; i++) ids[i] = (long) i;
    InMemoryTables.Builder builder =
        InMemoryTables.builder(catalog).column("P", "id", ids).column("T", "id", 0L, 1L);
    for (int[] edge : knows) builder.edge("K", edge[0], edge[1]);
    for (int[] edge : interests) builder.edge("I", edge[0], edge[1]);
    return builder.build();
  }

  private static final int[][] KNOWS = {
    {0, 1}, {1, 2}, {0, 2}, {2, 0}, {1, 3}, {3, 3}, {3, 1}, {2, 1}
  };
  private static final int[][] INTERESTS = {{2, 0}, {2, 1}, {0, 0}, {3, 1}, {1, 0}};

  static final String Q9 =
      "MATCH (p1:P)-[:K]->(p2:P)-[:K]->(p3:P)-[:I]->(t:T) WHERE NOT (p1)-[:K]->(p3)"
          + " AND id(p1) <> id(p3)";

  /** The count of {@code cypher}, rewritten to the anti-edge chain, equal to the plain plan's. */
  private static long antiEdgeCount(InMemoryTables antiTables, String cypher) {
    InMemoryStorage antiStorage = InMemoryStorage.of(antiTables);
    PlannerStatistics antiStatistics = InMemoryStatistics.of(antiStorage);
    OptimizedPlan rewritten = optimize(antiStorage, antiStatistics, cypher, true);
    assertEquals(
        LogicalOperatorType.COUNT_ANTI_EDGE_CHAIN,
        countInput(rewritten.plan()).type(),
        rewritten.trace().render() + rewritten.plan().explain());
    long reference =
        count(antiStorage, optimize(antiStorage, antiStatistics, cypher, false).plan(), 1);
    for (int threads : new int[] {1, 3}) {
      assertEquals(reference, count(antiStorage, rewritten.plan(), threads), cypher);
    }
    return reference;
  }

  /**
   * Planning statistics for {@link #antiTables} that steer join order: {@code p} persons and {@code
   * t} tags, {@code k} and {@code i} relationships, maximum degrees ten times the average.
   * Execution reads the tables, so the counts stay those of the graph.
   */
  private static PlannerStatistics antiStatistics(
      InMemoryStorage storage, long p, long t, long k, long i) {
    Catalog catalog = storage.catalog().catalog();
    long person = catalog.tableByName("P").oid().value();
    long tag = catalog.tableByName("T").oid().value();
    long knows = catalog.tableByName("K").oid().value();
    long interest = catalog.tableByName("I").oid().value();
    long knowsMax = Math.max(1, k / p * 10);
    long interestMax = Math.max(1, i / p * 10);
    return new PlannerStatistics(
        1,
        Map.of(
            person, nodeStatistics(person, p),
            tag, nodeStatistics(tag, t)),
        Map.of(
            knows,
            new RelGroupStatistics(
                knows,
                Optional.of(new DirectionStatistics(k, p, knowsMax)),
                Optional.of(new DirectionStatistics(k, p, knowsMax)),
                StatisticsSource.NATIVE),
            interest,
            new RelGroupStatistics(
                interest,
                Optional.of(new DirectionStatistics(i, p, interestMax)),
                Optional.of(new DirectionStatistics(i, t, interestMax)),
                StatisticsSource.NATIVE)));
  }

  private static NodeTableStatistics nodeStatistics(long table, long cardinality) {
    return new NodeTableStatistics(
        table,
        cardinality,
        Map.of(),
        Map.of(),
        PrimaryKeyIndex.of(IndexAccessMode.NATIVE),
        StatisticsSource.NATIVE);
  }

  /**
   * Persons, tags, friendships and interests that give ten join orders of {@link #Q9}: with the
   * mark join on top of the inner joins (six orders, which native's shape match declines) and under
   * an inner join on {@code p3} (four).
   */
  private static final long[][] JOIN_ORDER_STATISTICS = {
    {1000, 1, 10000, 1},
    {10, 100, 10000, 1000},
    {1000, 100000, 10, 1},
    {10, 1, 10000, 1000},
    {1000, 1, 10, 10000000},
    {10, 1, 10000, 1},
    {1000, 1, 10, 1000},
    {10, 1, 10, 1000},
    {10, 1, 10, 1},
    {1000, 1, 10000, 10000000}
  };

  @Test
  void anAntiEdgeChainIsRewrittenInEveryJoinOrder() {
    Set<String> orders = new HashSet<>();
    int markOnTop = 0;
    try (InMemoryTables antiTables = antiTables(KNOWS, INTERESTS, 5)) {
      InMemoryStorage antiStorage = InMemoryStorage.of(antiTables);
      long reference =
          count(
              antiStorage,
              optimize(
                      antiStorage,
                      InMemoryStatistics.of(antiStorage),
                      Q9 + " RETURN count(*)",
                      false)
                  .plan(),
              1);
      assertEquals(5, reference);
      for (long[] sizes : JOIN_ORDER_STATISTICS) {
        PlannerStatistics statistics =
            antiStatistics(antiStorage, sizes[0], sizes[1], sizes[2], sizes[3]);
        LogicalPlan plain =
            optimize(antiStorage, statistics, Q9 + " RETURN count(*)", false).plan();
        orders.add(plain.encodeJoin());
        if (plain.encodeJoin().startsWith("Filter()Filter()HJ(p1._ID,p3._ID)")) {
          markOnTop++;
        }
        OptimizedPlan rewritten = optimize(antiStorage, statistics, Q9 + " RETURN count(*)", true);
        assertEquals(
            LogicalOperatorType.COUNT_ANTI_EDGE_CHAIN,
            countInput(rewritten.plan()).type(),
            plain.encodeJoin() + "\n" + rewritten.trace().render());
        for (int threads : new int[] {1, 3}) {
          assertEquals(
              reference, count(antiStorage, rewritten.plan(), threads), plain.encodeJoin());
        }
      }
    }
    assertEquals(JOIN_ORDER_STATISTICS.length, orders.size(), orders.toString());
    assertEquals(6, markOnTop, orders.toString());
  }

  @Test
  void anAntiEdgeChainDeclinesInEveryJoinOrder() {
    List<String> declined =
        List.of(
            // A property filter.
            Q9 + " AND t.id > 0 RETURN count(*)",
            // A second mark.
            Q9 + " AND NOT (p3)-[:K]->(p1) RETURN count(*)",
            // An extension outside the chain.
            "MATCH (p1:P)-[:K]->(p2:P)-[:K]->(p3:P)-[:I]->(t:T), (p2)-[:I]->(u:T)"
                + " WHERE NOT (p1)-[:K]->(p3) AND id(p1) <> id(p3) RETURN count(*)");
    try (InMemoryTables antiTables = antiTables(KNOWS, INTERESTS, 5)) {
      InMemoryStorage antiStorage = InMemoryStorage.of(antiTables);
      for (long[] sizes : JOIN_ORDER_STATISTICS) {
        PlannerStatistics statistics =
            antiStatistics(antiStorage, sizes[0], sizes[1], sizes[2], sizes[3]);
        for (String cypher : declined) {
          OptimizedPlan optimized = optimize(antiStorage, statistics, cypher, true);
          assertNotEquals(
              LogicalOperatorType.COUNT_ANTI_EDGE_CHAIN,
              countInput(optimized.plan()).type(),
              cypher + "\n" + optimized.trace().render());
          assertEquals(
              count(antiStorage, optimize(antiStorage, statistics, cypher, false).plan(), 1),
              count(antiStorage, optimized.plan(), 1),
              cypher);
        }
      }
    }
  }

  @Test
  void anAntiEdgeChainCountsThePathsWithoutTheNegatedEdge() {
    // Middle p1: (p0, p3) 1, (p3, p2) 2, (p2, p3) 1; middle p2: (p1, p0) 1. Every other pair is
    // equal or joined by K: (p2, p1), (p0, p2), (p0, p1), (p1, p3), (p3, p1). Native's arithmetic
    // would also subtract (p3, p3, p3) and (p3, p1, p3) a second time through the self-loop.
    try (InMemoryTables antiTables = antiTables(KNOWS, INTERESTS, 5)) {
      assertEquals(5, antiEdgeCount(antiTables, Q9 + " RETURN count(*)"));
    }
  }

  @Test
  void aFilteredAntiEdgeChainKeepsItsMarkJoin() {
    try (InMemoryTables antiTables = antiTables(KNOWS, INTERESTS, 5)) {
      InMemoryStorage antiStorage = InMemoryStorage.of(antiTables);
      OptimizedPlan optimized =
          optimize(
              antiStorage,
              InMemoryStatistics.of(antiStorage),
              Q9 + " AND t.id > 0 RETURN count(*)",
              true);
      LogicalPlan plan = optimized.plan();
      List<LogicalOperator.HashJoin> marks =
          SubqueryOptimizerTest.joins(
              plan.root(), io.github.semyonsinchenko.ladybug4j.planner.plan.JoinType.MARK);
      assertEquals(1, marks.size(), plan.explain());
      String mark = marks.getFirst().mark().uniqueName();
      assertTrue(
          SubqueryOptimizerTest.collect(plan.root(), LogicalOperator.Filter.class).stream()
              .anyMatch(f -> f.predicate().uniqueName().equals("NOT(" + mark + ")")),
          plan.explain());
      assertTrue(
          optimized
              .trace()
              .render()
              .contains(
                  "COUNT_ANTI_EDGE_CHAIN declined, the filter GREATER_THAN(t.id,0) is not an"
                      + " internal-ID inequality"),
          optimized.trace().render());
      assertEquals(3, count(antiStorage, plan, 1));
    }
  }

  @Test
  void everyDirectionOfTheChainAndTheNegatedEdgeMatchesThePlainPlan() {
    List<String> patterns =
        List.of(
            "MATCH (p1:P)<-[:K]-(p2:P)-[:K]->(p3:P)-[:I]->(t:T) WHERE NOT (p1)-[:K]->(p3)",
            "MATCH (p1:P)-[:K]->(p2:P)<-[:K]-(p3:P)-[:I]->(t:T) WHERE NOT (p3)-[:K]->(p1)",
            "MATCH (p1:P)-[:K]-(p2:P)-[:K]-(p3:P)-[:I]->(t:T) WHERE NOT (p1)-[:K]-(p3)",
            "MATCH (p1:P)-[:K]->(p2:P)-[:K]->(p3:P)<-[:K]-(q:P) WHERE NOT (p1)-[:K]->(p3)");
    Random random = new Random(1246);
    for (int round = 0; round < 3; round++) {
      int persons = 6 + random.nextInt(5);
      int[][] knows = new int[3 * persons][];
      for (int e = 0; e < knows.length; e++) {
        knows[e] = new int[] {random.nextInt(persons), random.nextInt(persons)};
      }
      int[][] interests = new int[persons][];
      for (int e = 0; e < persons; e++) {
        interests[e] = new int[] {random.nextInt(persons), random.nextInt(2)};
      }
      try (InMemoryTables antiTables = antiTables(knows, interests, persons)) {
        for (String pattern : patterns) {
          antiEdgeCount(antiTables, pattern + " AND id(p1) <> id(p3) RETURN count(*)");
        }
      }
    }
  }

  // ---------------------------------------------------------------------------------------------
  // The anti-edge count across workers: morsels of 1024 middle nodes, one to four workers.

  /** The anti-edge count at 1 to 4 workers and morsels of 1024 and 2048 nodes, all equal. */
  private static long antiEdgeCountAcrossWorkers(InMemoryTables antiTables, String cypher) {
    InMemoryStorage antiStorage = InMemoryStorage.of(antiTables);
    PlannerStatistics antiStatistics = InMemoryStatistics.of(antiStorage);
    LogicalPlan rewritten = optimize(antiStorage, antiStatistics, cypher, true).plan();
    assertEquals(LogicalOperatorType.COUNT_ANTI_EDGE_CHAIN, countInput(rewritten).type());
    long reference =
        count(antiStorage, optimize(antiStorage, antiStatistics, cypher, false).plan(), 1);
    PhysicalPlan physical = PhysicalMapper.map(rewritten, antiStorage.view());
    for (int capacity : new int[] {1024, 2048}) {
      for (int threads = 1; threads <= 4; threads++) {
        List<List<Object>> rows =
            InMemoryQueries.execute(
                antiStorage,
                physical,
                ExecutionOptions.withThreads(threads).withVectorCapacity(capacity));
        assertEquals(
            reference,
            rows.getFirst().getFirst(),
            cypher + ", " + threads + " workers, morsels of " + capacity);
      }
    }
    return reference;
  }

  private static final String Q9_COUNT = Q9 + " RETURN count(*)";

  @Test
  void theAntiEdgeCountSplitAcrossWorkersMatchesThePlainPlan() {
    Random random = new Random(86);
    int persons = 3000;
    int[][] knows = new int[4 * persons][];
    for (int e = 0; e < knows.length; e++) {
      knows[e] = new int[] {random.nextInt(persons), random.nextInt(persons)};
    }
    int[][] interests = new int[persons][];
    for (int e = 0; e < persons; e++) {
      interests[e] = new int[] {random.nextInt(persons), random.nextInt(2)};
    }
    try (InMemoryTables antiTables = antiTables(knows, interests, persons)) {
      assertTrue(antiEdgeCountAcrossWorkers(antiTables, Q9_COUNT) > 0);
      antiEdgeCountAcrossWorkers(
          antiTables,
          "MATCH (p1:P)-[:K]-(p2:P)-[:K]-(p3:P)-[:I]->(t:T) WHERE NOT (p1)-[:K]-(p3)"
              + " AND id(p1) <> id(p3) RETURN count(*)");
    }
  }

  @Test
  void edgeShapedGraphsCountAcrossWorkers() {
    int hubPersons = 1500;
    int[][] hub = new int[2 * (hubPersons - 1)][];
    for (int p = 1; p < hubPersons; p++) {
      hub[2 * (p - 1)] = new int[] {0, p};
      hub[2 * (p - 1) + 1] = new int[] {p, 0};
    }
    // A complete directed graph: every two-hop chain's closing edge exists.
    int complete = 20;
    int[][] all = new int[complete * (complete - 1)][];
    int e = 0;
    for (int a = 0; a < complete; a++) {
      for (int b = 0; b < complete; b++) {
        if (a != b) {
          all[e++] = new int[] {a, b};
        }
      }
    }
    // A layered chain i -> i + 1: no chain's closing edge exists.
    int chain = 2500;
    int[][] layered = new int[chain - 1][];
    for (int p = 0; p + 1 < chain; p++) {
      layered[p] = new int[] {p, p + 1};
    }
    int[][] everyoneInterested = new int[chain][];
    for (int p = 0; p < chain; p++) {
      everyoneInterested[p] = new int[] {p, p % 2};
    }
    // Persons without a K row: nothing to count.
    try (InMemoryTables empty = antiTables(new int[0][], new int[0][], 5)) {
      assertEquals(0, antiEdgeCountAcrossWorkers(empty, Q9_COUNT));
    }
    try (InMemoryTables single = antiTables(new int[][] {{0, 0}}, new int[][] {{0, 1}}, 1)) {
      assertEquals(0, antiEdgeCountAcrossWorkers(single, Q9_COUNT));
    }
    try (InMemoryTables hubTables =
        antiTables(hub, java.util.Arrays.copyOf(everyoneInterested, hubPersons), hubPersons)) {
      // p1 -> 0 -> p3 for every p1 != p3 among the spokes, none joined by K.
      assertEquals(
          (long) (hubPersons - 1) * (hubPersons - 2),
          antiEdgeCountAcrossWorkers(hubTables, Q9_COUNT));
    }
    try (InMemoryTables allAnti =
        antiTables(all, java.util.Arrays.copyOf(everyoneInterested, complete), complete)) {
      assertEquals(0, antiEdgeCountAcrossWorkers(allAnti, Q9_COUNT));
    }
    try (InMemoryTables noneAnti = antiTables(layered, everyoneInterested, chain)) {
      assertEquals(chain - 2, antiEdgeCountAcrossWorkers(noneAnti, Q9_COUNT));
    }
  }
}
