package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatches;
import io.github.semyonsinchenko.ladybug4j.processor.TaskScheduler;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import io.github.semyonsinchenko.ladybug4j.storage.transaction.Transaction;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Bound runs (pipeline-runtime "Bound runs of chained extends"): a warmed star count whose chained
 * extends serve bound runs allocates no heap per extra bound node served, between two graphs of the
 * same shape that differ only in node count. Captures, rank tables and decoded batches reuse
 * per-worker scratch.
 */
@Tag("allocation")
@Timeout(300)
class BoundRunAllocationTest {

  private static final String QUERY =
      "MATCH (x:P)-[:A]->(a:P), (x)-[:B]->(b:P), (x)-[:C]->(c:P) RETURN count(*)";
  // Heap bytes per extra bound node the chained extends serve: none beyond the tolerance.
  private static final long BUDGET = 0;

  /** Each node has one or two neighbours per relationship. */
  private static InMemoryStorage graph(int nodes) {
    TestCatalog catalog =
        new TestCatalog()
            .node("P", "id", TestCatalog.property("id", LogicalTypeId.INT64))
            .rel("A", "P", "P")
            .rel("B", "P", "P")
            .rel("C", "P", "P");
    Object[] ids = new Object[nodes];
    InMemoryTables.Builder builder = InMemoryTables.builder(catalog);
    for (int i = 0; i < nodes; i++) {
      ids[i] = (long) i;
      builder.edge("A", i, (i + 1) % nodes);
      if (i % 2 == 0) {
        builder.edge("A", i, (i + 2) % nodes);
      }
      builder.edge("B", i, (i + 3) % nodes);
      builder.edge("C", i, (i + 5) % nodes);
      if (i % 3 == 0) {
        builder.edge("C", i, (i + 7) % nodes);
      }
    }
    builder.column("P", "id", ids);
    return InMemoryStorage.of(builder.build());
  }

  // A one-worker pipeline may run on the calling thread, so both it and the workers are counted.
  private static final com.sun.management.ThreadMXBean THREADS =
      (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();

  /** One execution: the calling and worker threads' heap bytes and the bound runs served. */
  private static long[] run(
      InMemoryStorage storage,
      PhysicalPlan plan,
      TaskScheduler scheduler,
      MemoryGovernor governor) {
    try (Transaction transaction = storage.transaction()) {
      long before = scheduler.workerAllocatedBytes() + THREADS.getCurrentThreadAllocatedBytes();
      MemoryScope scope = MemoryScope.create("bound run allocation", ScopeRole.QUERY);
      ExecutionContext context =
          ExecutionContext.create(transaction, governor, scope, ExecutionOptions.withThreads(1));
      try {
        ResultBatches.execute(scheduler, plan, context).close();
      } finally {
        scope.close();
      }
      return new long[] {
        scheduler.workerAllocatedBytes() + THREADS.getCurrentThreadAllocatedBytes() - before,
        context.profile().total(QueryProfile.Metric.BOUND_RUNS)
      };
    }
  }

  @Test
  void servedBoundNodesAllocateNoHeap() {
    InMemoryStorage few = graph(4_000);
    InMemoryStorage many = graph(40_000);
    PhysicalPlan fewPlan = InMemoryQueries.map(few, InMemoryStatistics.of(few), QUERY);
    PhysicalPlan manyPlan = InMemoryQueries.map(many, InMemoryStatistics.of(many), QUERY);
    assertEquals(fewPlan.explain(), manyPlan.explain(), "one plan shape");
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    try (TaskScheduler scheduler = TaskScheduler.create(1)) {
      AllocationBudget.assertSteadyState(
          "bound-run heap per extra bound node",
          BUDGET,
          5,
          () -> {
            long[] small = run(few, fewPlan, scheduler, governor);
            long[] large = run(many, manyPlan, scheduler, governor);
            assertTrue(large[1] > small[1], "the extends serve bound runs");
            System.err.println("ALLOC " + small[0] + " " + large[0]);
            return Math.max(0, (large[0] - small[0]) / 36_000);
          });
    } finally {
      governor.close();
    }
  }
}
