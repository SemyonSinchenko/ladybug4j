package io.github.semyonsinchenko.ladybug4j.main;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.PlannerStatistics;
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
 * Change 136 task 6.1: a top-k sink runs its generated pre-filter and encode in eager mode and
 * returns the full sort's window (order-by spec "Top-k window generated"), while a full sort keeps
 * its interpreted path (query-specific-simd "Full sort keeps its interpreted path"). The stage is
 * built only under the opt-in optimizer rule {@code GeneratedTopK} ("Top-k stage is opt-in").
 */
@Timeout(900)
class TopKStageQueriesTest {

  /** More than the 10 240-row reduction threshold, so a worker reduces and then pre-filters. */
  private static final int ROWS = 30_000;

  private static final InMemoryStorage STORAGE = storage();
  private static final PlannerStatistics STATISTICS = InMemoryStatistics.of(STORAGE);

  private static InMemoryStorage storage() {
    TestCatalog schema =
        new TestCatalog()
            .node(
                "T",
                "id",
                property("id", LogicalTypeId.INT64),
                property("d", LogicalTypeId.DOUBLE),
                property("dt", LogicalTypeId.DATE),
                property("i", LogicalTypeId.INT64),
                property("s", LogicalTypeId.STRING));
    Object[] ids = new Object[ROWS];
    Object[] doubles = new Object[ROWS];
    Object[] dates = new Object[ROWS];
    Object[] longs = new Object[ROWS];
    Object[] strings = new Object[ROWS];
    double[] late = {-0.0, 0.0, Double.NaN, Double.NEGATIVE_INFINITY, -1e-300};
    for (int row = 0; row < ROWS; row++) {
      ids[row] = (long) row;
      // Values repeat (ties); the special values and nulls arrive after the first reduction.
      boolean tail = row > 20_000;
      if (tail && row % 17 == 0) {
        doubles[row] = null;
        dates[row] = null;
        longs[row] = null;
      } else {
        doubles[row] = tail && row % 5 == 0 ? late[row % late.length] : (row * 7919 % 1000) / 4.0;
        dates[row] = java.time.LocalDate.ofEpochDay(row * 31L % 900 - 450);
        longs[row] = (long) (row * 104729 % 2001 - 1000);
      }
      strings[row] = "key " + (row % 23) + " and a long tail";
    }
    return InMemoryStorage.of(
        InMemoryTables.builder(schema)
            .column("T", "id", ids)
            .column("T", "d", doubles)
            .column("T", "dt", dates)
            .column("T", "i", longs)
            .column("T", "s", strings)
            .build());
  }

  private static InMemoryQueries.Outcome run(String query, CodegenOptions.Mode mode, int threads) {
    // The top-k sinks get their stage only under the opt-in rule GeneratedTopK.
    return InMemoryQueries.execute(
        STORAGE,
        STATISTICS,
        query,
        ExecutionOptions.withThreads(threads),
        CodegenOptions.defaults().withMode(mode),
        InMemoryQueries.generatedTopK());
  }

  private static int sink(InMemoryQueries.Outcome outcome, PhysicalOperatorType type) {
    for (int id = 0; id < outcome.plan().operatorCount(); id++) {
      PhysicalOperator operator = outcome.plan().operator(id);
      if (operator != null && operator.type() == type && operator.isSink()) {
        return id;
      }
    }
    throw new AssertionError("no " + type + " sink in\n" + outcome.plan().explain());
  }

  @Test
  void generatedTopKReturnsTheFullSortWindow() {
    List<String> orders =
        List.of(
            "t.d, t.id",
            "t.d DESC, t.id",
            "t.dt, t.id DESC",
            "t.dt DESC, t.i, t.id",
            "t.i, t.d DESC, t.id",
            "t.i DESC, t.s, t.id");
    for (String order : orders) {
      String full = "MATCH (t:T) RETURN t.id, t.d, t.dt, t.i ORDER BY " + order;
      List<List<Object>> sorted = run(full, CodegenOptions.Mode.INTERPRETED, 1).rows();
      for (int k : new int[] {1, 50, 700}) {
        String query = full + " SKIP 3 LIMIT " + k;
        List<List<Object>> window = sorted.subList(3, 3 + k);
        for (int threads : new int[] {1, 4}) {
          String where = query + " with " + threads + " workers";
          InMemoryQueries.Outcome eager = run(query, CodegenOptions.Mode.EAGER, threads);
          assertEquals(window, eager.rows(), where);
          int topK = sink(eager, PhysicalOperatorType.TOP_K);
          String report = eager.codegenReport();
          assertTrue(report.contains("TOPK #" + topK + " status GENERATED"), () -> report);
          QueryProfile profile = eager.profile();
          assertEquals(
              profile.get(QueryProfile.Metric.ORDER_BY_INPUT_ROWS, topK),
              profile.get(QueryProfile.Metric.GENERATED_ROWS, topK),
              where);
          if (threads == 1) {
            assertTrue(profile.get(QueryProfile.Metric.TOP_K_BOUNDARY_REJECTED, topK) > 0, where);
            InMemoryQueries.Outcome interpreted =
                run(query, CodegenOptions.Mode.INTERPRETED, threads);
            assertEquals(
                interpreted.profile().get(QueryProfile.Metric.TOP_K_BOUNDARY_REJECTED, topK),
                profile.get(QueryProfile.Metric.TOP_K_BOUNDARY_REJECTED, topK),
                where);
          }
        }
      }
    }
  }

  /**
   * Scenario "Top-k stage is opt-in": without the rule {@code GeneratedTopK} an eager top-k builds
   * no stage and returns the interpreted rows; with it the sink's explain line shows {@code
   * generatedStage} in every mode, so the plan explain stays equal across modes.
   */
  @Test
  void theTopKStageNeedsTheOptInRule() {
    String query = "MATCH (t:T) RETURN t.id, t.d ORDER BY t.d DESC, t.id LIMIT 25";
    InMemoryQueries.Outcome plain =
        InMemoryQueries.execute(
            STORAGE,
            STATISTICS,
            query,
            ExecutionOptions.withThreads(2),
            CodegenOptions.defaults().withMode(CodegenOptions.Mode.EAGER));
    int topK = sink(plain, PhysicalOperatorType.TOP_K);
    assertFalse(plain.codegenReport().contains("TOPK"), plain::codegenReport);
    assertEquals(0, plain.profile().get(QueryProfile.Metric.GENERATED_ROWS, topK));
    assertFalse(plain.plan().explain().contains("generatedStage"), plain.plan()::explain);
    InMemoryQueries.Outcome interpreted = run(query, CodegenOptions.Mode.INTERPRETED, 2);
    InMemoryQueries.Outcome eager = run(query, CodegenOptions.Mode.EAGER, 2);
    assertEquals(plain.rows(), eager.rows());
    assertEquals(interpreted.rows(), eager.rows());
    assertTrue(eager.plan().explain().contains("generatedStage"), eager.plan()::explain);
    assertEquals(interpreted.plan().explain(), eager.plan().explain());
    assertTrue(eager.codegenReport().contains("TOPK #" + topK + " status GENERATED"));
  }

  @Test
  void aFullSortGetsNoStage() {
    String query = "MATCH (t:T) RETURN t.id, t.d ORDER BY t.d, t.id";
    InMemoryQueries.Outcome eager = run(query, CodegenOptions.Mode.EAGER, 2);
    assertEquals(run(query, CodegenOptions.Mode.INTERPRETED, 2).rows(), eager.rows());
    int sort = sink(eager, PhysicalOperatorType.ORDER_BY);
    assertFalse(eager.codegenReport().contains("TOPK"), eager::codegenReport);
    assertFalse(eager.codegenReport().contains("#" + sort + " status"), eager::codegenReport);
    assertEquals(0, eager.profile().get(QueryProfile.Metric.GENERATED_ROWS, sort));
  }
}
