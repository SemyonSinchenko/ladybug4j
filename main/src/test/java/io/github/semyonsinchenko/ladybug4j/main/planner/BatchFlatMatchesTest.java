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
 * The opt-in rule {@code BatchFlatMatches} (optimizer rules spec "Batch flat matches rule"): an
 * inner hash join whose build key repeats and whose probe key is flat emits a probe tuple's matches
 * together as one unflat group, with the rows and match count of the native plan at one and several
 * workers; a left join keeps one match per batch.
 */
@Timeout(300)
class BatchFlatMatchesTest {

  private static final int PERSONS = 60;

  /** Persons know their next three persons; person {@code p} created {@code p % 7} comments. */
  private static final InMemoryStorage STORAGE = storage();

  private static final PlannerStatistics STATISTICS = InMemoryStatistics.of(STORAGE);
  private static final PassSequence RULE =
      OptimizerRules.of(List.of("BatchFlatMatches"), List.of()).sequence();

  /**
   * The comment side is the build side keyed by the comment, which repeats once per person that
   * knows its creator, so the probe key is flat and a comment matches up to three build tuples.
   */
  static final String BRANCHES =
      "MATCH (a:Person)-[:knows]->(p:Person)<-[:hasCreator]-(c:Comment)"
          + " WHERE a.id < 10 AND c.length > 2 RETURN a.id, c.id, c.length";

  private static InMemoryStorage storage() {
    TestCatalog schema =
        new TestCatalog()
            .node("Person", "id", property("id", LogicalTypeId.INT64))
            .node(
                "Comment",
                "id",
                property("id", LogicalTypeId.INT64),
                property("length", LogicalTypeId.INT64))
            .rel("knows", "Person", "Person")
            .rel("hasCreator", "Comment", "Person");
    Object[] persons = new Object[PERSONS];
    for (int p = 0; p < PERSONS; p++) {
      persons[p] = (long) p;
    }
    List<Integer> creators = new ArrayList<>();
    for (int p = 0; p < PERSONS; p++) {
      for (int c = 0; c < p % 7; c++) {
        creators.add(p);
      }
    }
    Object[] commentIds = new Object[creators.size()];
    Object[] lengths = new Object[creators.size()];
    for (int c = 0; c < creators.size(); c++) {
      commentIds[c] = 1_000_000L + c;
      lengths[c] = c % 11 == 0 ? null : (long) (c % 9);
    }
    InMemoryTables.Builder tables =
        InMemoryTables.builder(schema)
            .column("Person", "id", persons)
            .column("Comment", "id", commentIds)
            .column("Comment", "length", lengths);
    for (int p = 0; p < PERSONS; p++) {
      for (int k = 1; k <= 3; k++) {
        tables.edge("knows", p, (p + k) % PERSONS);
      }
    }
    for (int c = 0; c < creators.size(); c++) {
      tables.edge("hasCreator", c, creators.get(c));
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

  /** The metric summed over the plan's hash join probes. */
  private static long probeMetric(InMemoryQueries.Outcome outcome, QueryProfile.Metric metric) {
    long sum = 0;
    for (var pipeline : outcome.plan().pipelines()) {
      for (PhysicalOperator operator : pipeline.operators()) {
        if (operator.type() == PhysicalOperatorType.HASH_JOIN_PROBE) {
          sum += outcome.profile().get(metric, operator.id());
        }
      }
    }
    return sum;
  }

  @Test
  void aRepeatedBuildKeyEmitsItsMatchesUnflatWithTheNativeRows() {
    InMemoryQueries.Outcome nativePlan = run(BRANCHES, PassSequence.nativeOrder(), 1);
    String nativeExplain = nativePlan.plan().explain();
    assertFalse(nativeExplain.contains(" batched"), nativeExplain);
    long matches = probeMetric(nativePlan, QueryProfile.Metric.MATCHES);
    long probes = probeMetric(nativePlan, QueryProfile.Metric.PROBE_ROWS);
    assertTrue(matches > probes, "matches " + matches + ", probes " + probes);
    // Native emits one flattened row, and so one batch, per match.
    assertEquals(matches, probeMetric(nativePlan, QueryProfile.Metric.FLATTENED_ROWS));
    assertEquals(matches, probeMetric(nativePlan, QueryProfile.Metric.BATCHES));
    List<List<Object>> expected = sorted(nativePlan.rows());
    for (int threads : new int[] {1, 4}) {
      InMemoryQueries.Outcome batched = run(BRANCHES, RULE, threads);
      String explain = batched.plan().explain();
      assertTrue(explain.contains(" batched"), explain);
      assertEquals(expected, sorted(batched.rows()));
      assertEquals(matches, probeMetric(batched, QueryProfile.Metric.MATCHES));
      assertEquals(0, probeMetric(batched, QueryProfile.Metric.FLATTENED_ROWS), explain);
      // A probe tuple's matches leave together: one batch per matching probe tuple.
      assertTrue(probeMetric(batched, QueryProfile.Metric.BATCHES) <= probes, explain);
    }
  }

  @Test
  void anOptionalMatchKeepsOneMatchPerBatch() {
    String query =
        "MATCH (p:Person) WHERE p.id < 5 OPTIONAL MATCH (p)<-[:hasCreator]-(c:Comment)"
            + " RETURN p.id, c.id";
    String explain = run(query, RULE, 1).plan().explain();
    boolean left = false;
    for (String line : explain.split("\n")) {
      if (line.contains("HASH_JOIN_PROBE") && line.contains("join=LEFT")) {
        left = true;
        assertFalse(line.contains(" batched"), explain);
      }
    }
    assertTrue(left, explain);
    assertEquals(
        sorted(run(query, PassSequence.nativeOrder(), 1).rows()),
        sorted(run(query, RULE, 4).rows()));
  }
}
