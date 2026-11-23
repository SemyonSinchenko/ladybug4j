package io.github.semyonsinchenko.ladybug4j.main.graph;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorLocalState;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.Pipeline;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatches;
import io.github.semyonsinchenko.ladybug4j.processor.TaskScheduler;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import io.github.semyonsinchenko.ladybug4j.transaction.Transaction;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Change 114 scenarios "Warm probe batches" and "Warm path batches": over an in-memory graph with
 * tens of thousands of paths, the worker heap a warmed path query adds per path-property probe
 * batch stays within the per-batch shell budget of its operators, whatever the number of paths and
 * their lengths, so the tracking extend, the probe, the path evaluator and the path functions
 * allocate no Java object per path or element. The query aggregates, so the per-batch buffer sets
 * of streamed result batches stay out of the measurement.
 */
@Timeout(300)
class PathAllocationTest {

  private static final int NODES = 400;
  private static final int FAN_OUT = 6;
  private static InMemoryTables tables;
  private static InMemoryStorage storage;

  /**
   * Node {@code i} points to {@code i+1 … i+6}; every node has a STRING and a LIST property, every
   * relationship an INT64 and a STRING property, with nulls.
   */
  @BeforeAll
  static void createTables() {
    CatalogSnapshot catalog =
        new TestCatalog()
            .node(
                "N",
                "id",
                property("id", LogicalTypeId.INT64),
                property("name", LogicalTypeId.STRING),
                property("tags", LogicalTypeId.STRING))
            .rel(
                "E",
                "N",
                "N",
                property("w", LogicalTypeId.INT64),
                property("note", LogicalTypeId.STRING))
            .build();
    catalog =
        InMemoryTables.withPropertyType(catalog, "N", "tags", LogicalType.list(LogicalType.STRING));
    InMemoryTables.Builder builder = InMemoryTables.builder(catalog);
    Object[] ids = new Object[NODES];
    Object[] names = new Object[NODES];
    Object[] tags = new Object[NODES];
    for (int i = 0; i < NODES; i++) {
      ids[i] = (long) i;
      names[i] = i % 7 == 3 ? null : "n" + i;
      tags[i] = i % 5 == 0 ? null : Arrays.asList("t" + i, i % 2 == 0 ? null : "u");
    }
    builder.column("N", "id", ids).column("N", "name", names).column("N", "tags", tags);
    for (int i = 0; i < NODES; i++) {
      for (int d = 1; d <= FAN_OUT; d++) {
        builder.edge("E", i, (i + d) % NODES, (long) (i * 10 + d), d == 2 ? null : "e" + i);
      }
    }
    tables = builder.build();
    storage = InMemoryStorage.of(tables);
  }

  @AfterAll
  static void closeTables() {
    tables.close();
  }

  /**
   * Worker heap bytes, probe batches and operators of the last of {@code runs} single-worker runs
   * of {@code query}.
   */
  private static long[] measure(String query, int runs) {
    PhysicalPlan plan = InMemoryQueries.map(storage, InMemoryStatistics.of(storage), query);
    MemoryGovernor governor = new MemoryGovernor(1L << 32, new MemoryMetrics());
    try (TaskScheduler scheduler = TaskScheduler.create(1);
        Transaction transaction = storage.transaction()) {
      long bytes = 0;
      long batches = 0;
      for (int run = 0; run < runs; run++) {
        MemoryScope scope = MemoryScope.create("path allocation", ScopeRole.QUERY);
        ExecutionContext context =
            // Pins the default capacity: the counted probe batches are vectors of the default.
            ExecutionContext.create(
                transaction,
                governor,
                scope,
                ExecutionOptions.withThreads(1).withVectorCapacity(Limits.DEFAULT_VECTOR_CAPACITY));
        long before = scheduler.workerAllocatedBytes();
        try {
          ResultBatches.execute(scheduler, plan, context).close();
        } finally {
          scope.close();
        }
        bytes = scheduler.workerAllocatedBytes() - before;
        batches = probeBatches(plan, context.profile());
      }
      return new long[] {bytes, batches, operatorCount(plan)};
    } finally {
      governor.close();
    }
  }

  private static long probeBatches(PhysicalPlan plan, QueryProfile profile) {
    long batches = 0;
    for (int operator = 0; operator < plan.operatorCount(); operator++) {
      if (plan.operator(operator).type() == PhysicalOperatorType.PATH_PROPERTY_PROBE) {
        batches += profile.get(QueryProfile.Metric.BATCHES, operator);
      }
    }
    return batches;
  }

  private static int operatorCount(PhysicalPlan plan) {
    Map<PhysicalOperator, Boolean> seen = new IdentityHashMap<>();
    for (Pipeline pipeline : plan.pipelines()) {
      for (PhysicalOperator operator : pipeline.operators()) {
        seen.put(operator, Boolean.TRUE);
      }
    }
    return seen.size();
  }

  /**
   * Heap a path-valued expression evaluator allocates per batch (change 114 design note I14): the
   * view shells it binds over its operands and result, one per node of the path or graph-list
   * layout tree (about thirty here), not per row or element.
   */
  private static final long PATH_EVALUATOR_BATCH_BYTES = 4096;

  /**
   * Path-valued evaluators of {@link #query}: the four path assemblies of {@code p}, three {@code
   * rels(p)}, {@code nodes(p)} and {@code properties}.
   */
  private static final int PATH_EVALUATORS = 9;

  /**
   * The same query over 75 and 300 sources with paths up to length 2 and up to length 3: the
   * difference of the source differences cancels per-query and per-source costs (scratch grown
   * once, one search per source), leaving the heap of the extra probe batches longer paths add. Per
   * batch it stays within the documented constant: the batch shell budget of each operator plus the
   * view shells of each path-valued evaluator, for paths starting at length 0 and at length 1.
   */
  @Test
  void warmedPathBatchesAllocateAConstantPerBatch() {
    for (int lower : new int[] {0, 1}) {
      // Warms the JIT, which every later run of the shape shares.
      measure(query(lower, 3, 75), 12);
      long[] shortFew = measure(query(lower, 2, 75), 3);
      long[] shortMany = measure(query(lower, 2, 300), 3);
      long[] longFew = measure(query(lower, 3, 75), 3);
      long[] longMany = measure(query(lower, 3, 300), 3);
      long batches = (longMany[1] - longFew[1]) - (shortMany[1] - shortFew[1]);
      long bytes = (longMany[0] - longFew[0]) - (shortMany[0] - shortFew[0]);
      assertTrue(batches >= 16, lower + ": extra probe batches " + batches);
      long perBatch = Math.max(0, bytes) / batches;
      long budget =
          longMany[2] * OperatorLocalState.BATCH_SHELL_BUDGET_BYTES
              + PATH_EVALUATORS * PATH_EVALUATOR_BATCH_BYTES;
      assertTrue(
          perBatch <= budget,
          "*"
              + lower
              + "..: "
              + perBatch
              + " heap bytes per extra probe batch ("
              + bytes
              + " B over "
              + batches
              + " batches), budget "
              + budget);
    }
  }

  private static String query(int lower, int upper, int sources) {
    return "MATCH p = (a:N)-[:E*"
        + lower
        + ".."
        + upper
        + "]->(b:N) WHERE a.id < "
        + sources
        + " AND all(r IN rels(p) WHERE r.w > 0) RETURN sum(size(nodes(p))),"
        + " sum(size(rels(p))), sum(size(properties(rels(p), 'note')))";
  }
}
