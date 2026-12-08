package io.github.semyonsinchenko.ladybug4j.main;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Change 137, pipeline-runtime "Shared state ends with its last reader" and "Memory decisions use
 * measured sizes": a join table is released when its last reading pipeline ends, every pipeline's
 * failure still closes every state once, and a plan whose estimates are far above the actual state
 * runs within a limit the estimates would not fit.
 */
@Timeout(600)
class MeasuredMemoryQueriesTest {

  private static final int N = 200_000;
  private static final long MIB = 1L << 20;

  private static final InMemoryStorage STORAGE = storage();
  private static final PlannerStatistics STATISTICS = InMemoryStatistics.of(STORAGE);

  private static InMemoryStorage storage() {
    CatalogSnapshot catalog =
        new TestCatalog()
            .node(
                "P",
                "id",
                property("id", LogicalTypeId.INT64),
                property("grp", LogicalTypeId.INT64))
            .rel("K", "P", "P")
            .build();
    InMemoryTables.Builder builder = InMemoryTables.builder(catalog);
    Object[] ids = new Object[N];
    Object[] groups = new Object[N];
    for (int i = 0; i < N; i++) {
      ids[i] = (long) i;
      groups[i] = (long) (i % 37);
    }
    builder.column("P", "id", ids).column("P", "grp", groups);
    for (int i = 0; i < N; i++) {
      builder.edge("K", i, (i * 7 + 1) % N);
    }
    return InMemoryStorage.of(builder.build());
  }

  private static List<String> sorted(List<List<Object>> rows) {
    List<String> rendered = new ArrayList<>();
    for (List<Object> row : rows) {
      rendered.add(row.toString());
    }
    rendered.sort(null);
    return rendered;
  }

  @Test
  void aJoinTableIsReleasedWhenItsProbePipelineEnds() {
    String query = "MATCH (a:P)-[:K]->(b:P) RETURN a.grp, count(*), sum(b.id)";
    InMemoryQueries.Outcome outcome =
        InMemoryQueries.execute(
            STORAGE,
            STATISTICS,
            query,
            ExecutionOptions.withThreads(1),
            CodegenOptions.defaults().withMode(CodegenOptions.Mode.INTERPRETED));
    QueryProfile profile = outcome.profile();
    long table = profile.total(QueryProfile.Metric.JOIN_TABLE_BYTES);
    assertTrue(
        table > 4 * MIB,
        "the join table holds " + table + " bytes\n" + profile.render(outcome.plan()));
    int root = outcome.plan().pipelines().getLast().id();
    long rootHighWater = profile.pipelineMemoryHighWater(root);
    assertTrue(
        rootHighWater < table,
        "the root pipeline peaked at "
            + rootHighWater
            + " bytes, the join table alone held "
            + table
            + "\n"
            + profile.render(outcome.plan()));
    assertEquals(37, outcome.rows().size());
    long count = 0;
    for (List<Object> row : outcome.rows()) {
      count += (Long) row.get(1);
    }
    assertEquals(N, count);
  }

  @Test
  void aFailureInAnyPipelineClosesEveryStateOnce() {
    // One query per pipeline that fails: the build side's scan filter, the probe pipeline's
    // aggregate argument, and the root pipeline's projection.
    String[] failing = {
      "MATCH (a:P)-[:K]->(b:P) WHERE 10 / (b.id - 1000) > 0 RETURN a.grp, count(*)",
      "MATCH (a:P)-[:K]->(b:P) RETURN a.grp, sum(10 / (b.id - 1000))",
      "MATCH (a:P)-[:K]->(b:P) WITH a.grp AS g, count(*) AS c RETURN g, 10 / (c - c)",
    };
    for (String query : failing) {
      QueryExecutionException failure =
          assertThrows(
              QueryExecutionException.class,
              () ->
                  InMemoryQueries.execute(
                      STORAGE,
                      STATISTICS,
                      query,
                      ExecutionOptions.withThreads(2),
                      CodegenOptions.defaults().withMode(CodegenOptions.Mode.INTERPRETED)),
              query);
      assertTrue(
          String.valueOf(failure.getMessage()).contains("Divide by zero"), failure.toString());
    }
  }

  /**
   * The planner's statistics with every node-table cardinality and distinct-value estimate
   * multiplied by {@code factor}: the plan expects far more rows and groups than exist.
   */
  private static PlannerStatistics inflated(PlannerStatistics statistics, long factor) {
    Map<Long, PlannerStatistics.NodeTableStatistics> nodes = new LinkedHashMap<>();
    for (PlannerStatistics.NodeTableStatistics table : statistics.nodeTables().values()) {
      Map<Integer, PlannerStatistics.DistinctValues> distinct = new LinkedHashMap<>();
      for (Map.Entry<Integer, PlannerStatistics.DistinctValues> entry :
          table.distinctValues().entrySet()) {
        OptionalLong estimate = entry.getValue().estimate();
        distinct.put(
            entry.getKey(),
            new PlannerStatistics.DistinctValues(
                estimate.isPresent() ? OptionalLong.of(estimate.getAsLong() * factor) : estimate,
                entry.getValue().source()));
      }
      nodes.put(
          table.tableId(),
          new PlannerStatistics.NodeTableStatistics(
              table.tableId(),
              table.cardinality() * factor,
              distinct,
              table.ranges(),
              table.primaryKey(),
              table.secondaryIndexes(),
              table.source()));
    }
    return new PlannerStatistics(
        statistics.snapshotId(),
        nodes,
        statistics.relGroups(),
        statistics.relationshipPropertyRanges());
  }

  @Test
  void anOverestimatedPlanRunsWithinALimitItsEstimatesWouldNotFit() {
    PlannerStatistics inflated = inflated(STATISTICS, 10_000);
    long limit = 256 * MIB;
    for (String query :
        new String[] {
          "MATCH (a:P) WITH a.grp AS g, count(*) AS c RETURN g, c ORDER BY g",
          "MATCH (a:P)-[:K]->(b:P) WITH b.grp AS g, count(*) AS c RETURN g, c ORDER BY c, g",
        }) {
      PhysicalPlan truthful = InMemoryQueries.map(STORAGE, STATISTICS, query);
      PhysicalPlan overestimated = InMemoryQueries.map(STORAGE, inflated, query);
      List<List<Object>> expected =
          InMemoryQueries.execute(STORAGE, truthful, ExecutionOptions.withThreads(2));
      List<List<Object>> actual =
          InMemoryQueries.executeWithLimit(
              STORAGE, overestimated, ExecutionOptions.withThreads(2), limit, profile -> {});
      assertEquals(sorted(expected), sorted(actual), query);
      assertEquals(37, actual.size(), query);
    }
  }
}
