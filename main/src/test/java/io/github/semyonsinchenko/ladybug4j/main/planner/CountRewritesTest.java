package io.github.semyonsinchenko.ladybug4j.main.planner;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerRules;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.Pipeline;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Counts over patterns that become {@code COUNT_REL_TABLE} (optimizer rules spec "Direct
 * relationship count" and "Multi-table relationship counts rule"): a constant {@code SUM} is the
 * row count times the constant, null over no rows, and a count over a relationship of several
 * tables sums their edge counts; both equal the enumerated plan's rows at one and several workers.
 */
@Timeout(300)
class CountRewritesTest {

  private static final int AS = 3000;
  private static final int BS = 40;

  private static InMemoryTables tables;
  private static InMemoryStorage storage;
  private static PlannerStatistics statistics;

  /** Live edges per table, counted while the graph is built. */
  private static long abEdges;

  private static long acEdges;
  private static long bbEdges;

  /**
   * {@code A} node {@code a} has an {@code AB} edge to {@code (a * 7) % BS}, twice when {@code a %
   * 3 == 0}, every seventeenth {@code AB} edge deleted; an {@code AC} edge to {@code a % 3} when
   * {@code a % 5 == 0}; {@code B} node {@code b} a {@code BB} edge to {@code (b * 3) % BS}, a
   * self-loop for 0 and 20. {@code PQ} has no edge.
   */
  @BeforeAll
  static void openTables() {
    TestCatalog catalog =
        new TestCatalog()
            .node("A", "id", property("id", LogicalTypeId.INT64))
            .node("B", "id", property("id", LogicalTypeId.INT64))
            .node("C", "id", property("id", LogicalTypeId.INT64))
            .node("P", "id", property("id", LogicalTypeId.INT64))
            .rel("AB", "A", "B")
            .rel("AC", "A", "C")
            .rel("BB", "B", "B")
            .rel("PQ", "P", "P");
    InMemoryTables.Builder builder =
        InMemoryTables.builder(catalog)
            .column("A", "id", ids(AS))
            .column("B", "id", ids(BS))
            .column("C", "id", ids(3))
            .column("P", "id", ids(2));
    List<Integer> deleted = new ArrayList<>();
    int abIndex = 0;
    for (int a = 0; a < AS; a++) {
      for (int copy = 0; copy < (a % 3 == 0 ? 2 : 1); copy++) {
        builder.edge("AB", a, (a * 7) % BS);
        if (abIndex % 17 == 0) {
          deleted.add(abIndex);
        } else {
          abEdges++;
        }
        abIndex++;
      }
      if (a % 5 == 0) {
        builder.edge("AC", a, a % 3);
        acEdges++;
      }
    }
    builder.deletedEdges("AB", deleted.stream().mapToInt(Integer::intValue).toArray());
    for (int b = 0; b < BS; b++) {
      builder.edge("BB", b, (b * 3) % BS);
      bbEdges++;
    }
    tables = builder.build();
    storage = InMemoryStorage.of(tables);
    statistics = InMemoryStatistics.of(storage);
  }

  @AfterAll
  static void closeTables() {
    tables.close();
  }

  private static Object[] ids(int count) {
    Object[] values = new Object[count];
    for (int i = 0; i < count; i++) {
      values[i] = (long) i;
    }
    return values;
  }

  /** A pass that keeps the plan, standing in for the relationship-count rewrite. */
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

  /** The default sequence without any count rewrite: the plan enumerates every edge. */
  private static final PassSequence ENUMERATED =
      OptimizerRules.defaultSequenceOnly().sequence().replace("CountRelTableOptimizer", IDENTITY);

  private static InMemoryQueries.Outcome run(String query, PassSequence sequence, int threads) {
    return InMemoryQueries.execute(
        storage,
        statistics,
        query,
        ExecutionOptions.withThreads(threads),
        CodegenOptions.defaults(),
        sequence);
  }

  private static boolean counted(InMemoryQueries.Outcome outcome) {
    for (Pipeline pipeline : outcome.plan().pipelines()) {
      for (PhysicalOperator operator : pipeline.operators()) {
        if (operator.type() == PhysicalOperatorType.COUNT_REL_TABLE) {
          return true;
        }
      }
    }
    return false;
  }

  /**
   * Runs {@code query} under {@code sequence} at 1 and 4 workers, asserts whether it counts
   * relationship tables, and returns its rows after checking them against the enumerated plan's.
   */
  private static List<List<Object>> assertCounted(
      String query, PassSequence sequence, boolean expectCounted) {
    List<List<Object>> expected = run(query, ENUMERATED, 1).rows();
    List<List<Object>> rows = null;
    for (int threads : new int[] {1, 4}) {
      InMemoryQueries.Outcome outcome = run(query, sequence, threads);
      String explain = outcome.plan().explain();
      assertEquals(expectCounted, counted(outcome), query + "\n" + explain);
      assertEquals(expected, outcome.rows(), query + " at " + threads + " workers\n" + explain);
      rows = outcome.rows();
    }
    return rows;
  }

  private static List<List<Object>> row(Object... values) {
    return List.of(Arrays.asList(values));
  }

  @Test
  void aConstantSumIsTheEdgeCountTimesTheConstant() {
    PassSequence nativeOrder = PassSequence.nativeOrder();
    assertEquals(
        row(BigInteger.valueOf(3 * abEdges)),
        assertCounted("MATCH (a:A)-[:AB]->(b:B) RETURN sum(3)", nativeOrder, true));
    assertEquals(
        row(BigInteger.valueOf(abEdges)),
        assertCounted("MATCH (b:B)<-[e:AB]-(a:A) RETURN sum(1) AS s", nativeOrder, true));
    assertEquals(
        row(BigInteger.valueOf(-4 * bbEdges)),
        assertCounted("MATCH (x:B)-[:BB]->(y:B) RETURN sum(-4)", nativeOrder, true));
    assertEquals(
        row(2.5 * acEdges),
        assertCounted("MATCH (a:A)-[:AC]->(c:C) RETURN sum(2.5)", nativeOrder, true));
    assertEquals(
        row(BigInteger.valueOf(7 * acEdges)),
        assertCounted("MATCH (a:A)-[:AC]->(c:C) RETURN sum(CAST(7 AS INT8))", nativeOrder, true));
  }

  @Test
  void aConstantSumOverNoEdgeIsNull() {
    assertEquals(
        row((Object) null),
        assertCounted("MATCH (p:P)-[:PQ]->(q:P) RETURN sum(3)", PassSequence.nativeOrder(), true));
    assertEquals(
        row((Object) null),
        assertCounted(
            "MATCH (p:P)-[:PQ]->(q:P) RETURN sum(0.5)", PassSequence.nativeOrder(), true));
  }

  @Test
  void otherSumsStayAggregates() {
    for (String query :
        List.of(
            "MATCH (a:A)-[:AB]->(b:B) RETURN sum(DISTINCT 3)",
            "MATCH (a:A)-[:AB]->(b:B) RETURN sum(b.id)",
            "MATCH (a:A)-[:AB]->(b:B) RETURN sum(3), count(*)",
            "MATCH (a:A)-[:AB]->(b:B) WHERE a.id > 10 RETURN sum(3)",
            "MATCH (a:A)-[:AB]->(b:B) RETURN a.id % 3, sum(3)")) {
      assertCounted(query, PassSequence.nativeOrder(), false);
    }
  }

  @Test
  void aCountOverSeveralTablesSumsTheirEdges() {
    PassSequence defaults = OptimizerRules.none().sequence();
    long all = abEdges + acEdges + bbEdges;
    assertEquals(row(all), assertCounted("MATCH (s)-[p]->(o) RETURN count(*)", defaults, true));
    assertEquals(row(all), assertCounted("MATCH (o)<-[p]-(s) RETURN count(p)", defaults, true));
    assertEquals(
        row(abEdges + acEdges),
        assertCounted("MATCH (a:A)-[p]->(x) RETURN count(*)", defaults, true));
    assertEquals(
        row(abEdges + bbEdges),
        assertCounted("MATCH (x)-[:AB|BB]->(b:B) RETURN count(*)", defaults, true));
    assertEquals(
        row(BigInteger.valueOf(2 * all)),
        assertCounted("MATCH (s)-[p]->(o) RETURN sum(2)", defaults, true));
  }

  @Test
  void otherCountsOverSeveralTablesEnumerate() {
    PassSequence defaults = OptimizerRules.none().sequence();
    for (String query :
        List.of(
            "MATCH (s)-[p]-(o) RETURN count(*)",
            "MATCH (s)-[p]->(o) WHERE s.id > 3 RETURN count(*)",
            "MATCH (s)-[p]->(o) RETURN count(DISTINCT o)",
            "MATCH (s)-[p]->(o) RETURN s.id % 2, count(*)")) {
      assertCounted(query, defaults, false);
    }
    PassSequence switchedOff =
        OptimizerRules.of(List.of(), List.of("MultiTableRelCounts"), List.of()).sequence();
    assertCounted("MATCH (s)-[p]->(o) RETURN count(*)", switchedOff, false);
    assertTrue(OptimizerRules.builtInOnByDefaultNames().contains("MultiTableRelCounts"));
  }
}
