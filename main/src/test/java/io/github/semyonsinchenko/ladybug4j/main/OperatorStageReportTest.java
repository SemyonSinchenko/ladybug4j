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
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Change 136 task 7.2: the code generation report lists a stage for each aggregate, distinct and
 * top-k sink without changing the physical plan (query-specific-simd "Each operator gets a stage";
 * joins in {@code OperatorStageJoinQueriesTest}), the profile counts a sink's generated rows
 * whatever the worker count ("Generated rows counted"), and an aggregate the stages cannot generate
 * runs interpreted with its reason on its report line ("Unsupported schema falls back"), and an
 * ungrouped aggregate over plain columns builds no stage.
 */
@Timeout(600)
class OperatorStageReportTest {

  private static final int ROWS = 12_000;

  private static final InMemoryStorage STORAGE = storage();
  private static final PlannerStatistics STATISTICS = InMemoryStatistics.of(STORAGE);

  private static InMemoryStorage storage() {
    TestCatalog schema =
        new TestCatalog()
            .node(
                "T",
                "id",
                property("id", LogicalTypeId.INT64),
                property("g", LogicalTypeId.INT64),
                property("s", LogicalTypeId.STRING));
    Object[] ids = new Object[ROWS];
    Object[] groups = new Object[ROWS];
    Object[] strings = new Object[ROWS];
    for (int row = 0; row < ROWS; row++) {
      ids[row] = (long) row;
      groups[row] = (long) (row % 41);
      strings[row] = "s" + (row % 13);
    }
    return InMemoryStorage.of(
        InMemoryTables.builder(schema)
            .column("T", "id", ids)
            .column("T", "g", groups)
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

  private static List<String> sorted(List<List<Object>> rows) {
    List<String> rendered = new ArrayList<>();
    for (List<Object> row : rows) {
      rendered.add(row.toString());
    }
    rendered.sort(null);
    return rendered;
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
  void eachSinkGetsAGeneratedStageAndThePlanIsUnchanged() {
    record Case(String query, PhysicalOperatorType type, String label) {}
    List<Case> cases =
        List.of(
            new Case(
                "MATCH (t:T) RETURN t.g, count(*), sum(t.id)",
                PhysicalOperatorType.AGGREGATE,
                "AGGREGATE"),
            new Case(
                "MATCH (t:T) RETURN DISTINCT t.g, t.s", PhysicalOperatorType.AGGREGATE, "DISTINCT"),
            new Case(
                // An ungrouped aggregate gets a stage only through a fused argument.
                "MATCH (t:T) RETURN count(*), max(t.id + 1)",
                PhysicalOperatorType.AGGREGATE,
                "AGGREGATE"),
            new Case(
                "MATCH (t:T) RETURN t.id ORDER BY t.g DESC, t.id LIMIT 9",
                PhysicalOperatorType.TOP_K,
                "TOPK"));
    for (Case c : cases) {
      InMemoryQueries.Outcome interpreted = run(c.query(), CodegenOptions.Mode.INTERPRETED, 2);
      InMemoryQueries.Outcome eager = run(c.query(), CodegenOptions.Mode.EAGER, 2);
      assertEquals(sorted(interpreted.rows()), sorted(eager.rows()), c.query());
      assertEquals(interpreted.plan().explain(), eager.plan().explain(), c.query());
      int sink = sink(eager, c.type());
      String report = eager.codegenReport();
      assertTrue(
          report.contains(c.label() + " #" + sink + " status GENERATED"),
          () -> c.query() + "\n" + report);
    }
  }

  /**
   * Scenario "Ungrouped aggregate over columns keeps its interpreted update": with no computed
   * argument to fuse, an ungrouped aggregate builds no stage and returns the interpreted rows.
   */
  @Test
  void anUngroupedAggregateOverColumnsKeepsItsInterpretedUpdate() {
    String query = "MATCH (t:T) RETURN min(t.id), max(t.id), sum(t.id), count(t.g)";
    InMemoryQueries.Outcome interpreted = run(query, CodegenOptions.Mode.INTERPRETED, 2);
    InMemoryQueries.Outcome eager = run(query, CodegenOptions.Mode.EAGER, 2);
    assertEquals(interpreted.rows(), eager.rows());
    int sink = sink(eager, PhysicalOperatorType.AGGREGATE);
    assertFalse(eager.codegenReport().contains("#" + sink + " status"), eager::codegenReport);
    assertEquals(0, eager.profile().get(QueryProfile.Metric.GENERATED_ROWS, sink));
  }

  @Test
  void generatedRowsAreCountedOncePerRowWhateverTheWorkers() {
    for (String query :
        List.of(
            "MATCH (t:T) WHERE t.id < 10000 RETURN t.g, count(*)",
            "MATCH (t:T) WHERE t.id < 10000 RETURN t.id ORDER BY t.g, t.id LIMIT 5")) {
      for (int threads : new int[] {1, 4}) {
        InMemoryQueries.Outcome eager = run(query, CodegenOptions.Mode.EAGER, threads);
        int sink =
            sink(
                eager,
                query.contains("LIMIT")
                    ? PhysicalOperatorType.TOP_K
                    : PhysicalOperatorType.AGGREGATE);
        assertEquals(
            10_000L,
            eager.profile().get(QueryProfile.Metric.GENERATED_ROWS, sink),
            query + " with " + threads + " workers");
      }
    }
  }

  @Test
  void aSchemaWithoutAGeneratedFormRunsInterpretedWithItsReason() {
    List<String[]> cases =
        List.of(
            new String[] {
              "MATCH (t:T) RETURN [t.g], count(*)", "a nested key has no generated hash"
            },
            new String[] {
              "MATCH (t:T) RETURN t.g, min(t.s)", "MIN over STRING keeps the interpreted update"
            });
    for (String[] c : cases) {
      String query = c[0];
      InMemoryQueries.Outcome interpreted = run(query, CodegenOptions.Mode.INTERPRETED, 2);
      InMemoryQueries.Outcome eager = run(query, CodegenOptions.Mode.EAGER, 2);
      assertEquals(sorted(interpreted.rows()), sorted(eager.rows()), query);
      int sink = sink(eager, PhysicalOperatorType.AGGREGATE);
      String report = eager.codegenReport();
      assertTrue(
          Pattern.compile(
                  "AGGREGATE #" + sink + " status UNSUPPORTED_SCHEMA \\(" + Pattern.quote(c[1]))
              .matcher(report)
              .find(),
          () -> query + "\n" + report);
      assertEquals(0, eager.profile().get(QueryProfile.Metric.GENERATED_BATCHES, sink), query);
    }
  }
}
