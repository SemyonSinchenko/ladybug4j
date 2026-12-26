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
import io.github.semyonsinchenko.ladybug4j.processor.Pipeline;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The opt-in rule {@code SpreadFanOut} (optimizer rules spec "Spread fan-out rule"): the first hop
 * from a primary-key seed that further extensions follow is accumulated with its neighbour flat and
 * scanned back in row ranges, so every worker takes a share of the fanned-out rows; the query
 * returns the rows of the native plan at one to four workers. A seed that is not a primary-key
 * lookup, or a hop nothing extends further, keeps the plan.
 */
@Timeout(300)
class SpreadFanOutTest {

  private static final int PERSONS = 3000;
  private static final int COMMENTS = 20000;
  private static final int HUB = 5;

  /**
   * Person {@code p} has age {@code p % 50}; person {@code p} knows {@code p + 1} and {@code p + 7}
   * when {@code p % 3 != 0}, so person 9 knows nobody; the hub person 5 also knows persons 100 to
   * 1599; comment {@code c} has creator {@code (c * c) % (PERSONS - 500)}.
   */
  private static final InMemoryStorage STORAGE = storage();

  private static final PlannerStatistics STATISTICS = InMemoryStatistics.of(STORAGE);
  private static final PassSequence RULE = OptimizerRules.only(List.of("SpreadFanOut")).sequence();

  /** The shape of LDBC ic12 without its tag filter: comments of the friends of one person. */
  static final String COMMENTS_OF_FRIENDS =
      "MATCH (p:Person {id: 5})-[:knows]->(f:Person)<-[:hasCreator]-(c:Comment)"
          + " RETURN f.id, count(*) AS n ORDER BY n DESC, f.id LIMIT 20";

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
    for (int f = 100; f < 1600; f++) {
      tables.edge("knows", HUB, f, (long) f);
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
   * Runs {@code query} natively and under the rule at 1 to 4 workers and compares the rows, in
   * order when {@code ordered}; {@code marked} is whether a hop is accumulated to spread its rows,
   * and {@code empty} whether the query returns no row.
   */
  private static void assertSameRows(String query, boolean marked, boolean ordered, boolean empty) {
    InMemoryQueries.Outcome nativePlan = run(query, PassSequence.nativeOrder(), 1);
    String nativeExplain = nativePlan.plan().explain();
    assertFalse(nativeExplain.contains("spread rows"), nativeExplain);
    assertEquals(empty, nativePlan.rows().isEmpty(), nativeExplain);
    List<List<Object>> expected = ordered ? nativePlan.rows() : sorted(nativePlan.rows());
    for (int threads = 1; threads <= 4; threads++) {
      InMemoryQueries.Outcome ruled = run(query, RULE, threads);
      String explain = ruled.plan().explain();
      assertEquals(marked, explain.contains("spread rows"), explain);
      List<List<Object>> rows = ordered ? ruled.rows() : sorted(ruled.rows());
      assertEquals(expected, rows, query + " at " + threads + " workers\n" + explain);
    }
  }

  @Test
  void oneSeedFanningOutThroughSeveralExtensions() {
    assertSameRows(COMMENTS_OF_FRIENDS, true, true, false);
    assertSameRows(
        "MATCH (p:Person {id: 5})-[:knows]->(f:Person)<-[:hasCreator]-(c:Comment)"
            + " RETURN f.id, c.id",
        true,
        false,
        false);
    assertSameRows(
        "MATCH (p:Person {id: 5})-[:knows]->(f:Person)-[:knows]->(g:Person)"
            + "<-[:hasCreator]-(c:Comment) RETURN g.age, count(*), count(DISTINCT c.id)",
        true,
        false,
        false);
  }

  @Test
  void aFilteredTinySource() {
    assertSameRows(
        "MATCH (p:Person)-[:knows]->(f:Person)<-[:hasCreator]-(c:Comment)"
            + " WHERE p.id = 5 AND f.age < 25 RETURN f.age, count(*)",
        true,
        false,
        false);
  }

  @Test
  void anEmptyFanOut() {
    assertSameRows(
        "MATCH (p:Person {id: 9})-[:knows]->(f:Person)<-[:hasCreator]-(c:Comment)"
            + " RETURN f.id, c.id",
        true,
        false,
        true);
    assertSameRows(
        "MATCH (p:Person {id: 999999})-[:knows]->(f:Person)<-[:hasCreator]-(c:Comment)"
            + " RETURN f.id, count(*)",
        true,
        false,
        true);
  }

  @Test
  void limitAboveTheSpreadRows() {
    String query =
        "MATCH (p:Person {id: 5})-[:knows]->(f:Person)<-[:hasCreator]-(c:Comment)"
            + " RETURN f.id, c.id LIMIT 37";
    int expected = run(query, PassSequence.nativeOrder(), 1).rows().size();
    assertEquals(37, expected);
    for (int threads = 1; threads <= 4; threads++) {
      InMemoryQueries.Outcome ruled = run(query, RULE, threads);
      assertTrue(ruled.plan().explain().contains("spread rows"), ruled.plan().explain());
      assertEquals(expected, ruled.rows().size(), query + " at " + threads + " workers");
    }
  }

  @Test
  void theCutLandsAboveTheFirstHop() {
    String explain = run(COMMENTS_OF_FRIENDS, RULE, 4).plan().explain();
    assertEquals(1, count(explain, "spread rows"), explain);
    String collector = pipelineWith(explain, "RESULT_COLLECTOR accumulate");
    String spread = pipelineWith(explain, "spread rows");
    // The seed and its first hop fill the collector, the neighbour flat in its own chunk.
    assertTrue(collector.contains("PRIMARY_KEY_SCAN_NODE_TABLE"), explain);
    assertTrue(collector.contains("knows:fwd"), explain);
    assertTrue(collector.contains("chunk 1 flat [_4_f._ID]"), explain);
    // The second hop reads the spread rows in another pipeline and never reaches the collector.
    assertTrue(spread.contains("hasCreator:bwd"), explain);
    assertFalse(collector.contains("hasCreator"), explain);
  }

  @Test
  void theSpreadRowsRunOnEveryWorker() {
    InMemoryQueries.Outcome ruled = run(COMMENTS_OF_FRIENDS, RULE, 4);
    Pipeline spread = null;
    for (Pipeline pipeline : ruled.plan().pipelines()) {
      if (pipeline.source().describe().contains("spread rows")) {
        spread = pipeline;
      }
    }
    assertTrue(spread != null, ruled.plan().explain());
    // 1,502 accumulated rows: an expanding scan reporting its rows would start two workers, in
    // pieces of at least 64 rows; the spreading scan starts all four, about four pieces each.
    assertEquals(4, ruled.profile().pipelineWorkers(spread.id()), ruled.plan().explain());
    long morsels = ruled.profile().get(QueryProfile.Metric.MORSELS, spread.source().id());
    assertTrue(morsels >= 16, morsels + " morsels");
    InMemoryQueries.Outcome nativePlan = run(COMMENTS_OF_FRIENDS, PassSequence.nativeOrder(), 4);
    for (Pipeline pipeline : nativePlan.plan().pipelines()) {
      if (pipeline.source().getClass().getSimpleName().equals("PrimaryKeyScanNodeTable")) {
        assertEquals(1, nativePlan.profile().pipelineWorkers(pipeline.id()), "one seed row");
      }
    }
  }

  private static String pipelineWith(String explain, String part) {
    for (String pipeline : explain.split("\nPIPELINE ")) {
      if (pipeline.contains(part)) {
        return pipeline;
      }
    }
    throw new AssertionError("no pipeline with " + part + "\n" + explain);
  }

  @Test
  void otherShapesKeepThePlan() {
    assertSameRows(
        "MATCH (p:Person)-[:knows]->(f:Person)<-[:hasCreator]-(c:Comment)"
            + " WHERE p.age = 5 RETURN f.age, count(*)",
        false,
        false,
        false);
    assertSameRows(
        "MATCH (p:Person {id: 5})-[:knows]->(f:Person) RETURN f.age, count(*)",
        false,
        false,
        false);
  }

  private static int count(String text, String part) {
    int count = 0;
    for (int at = text.indexOf(part); at >= 0; at = text.indexOf(part, at + 1)) {
      count++;
    }
    return count;
  }
}
