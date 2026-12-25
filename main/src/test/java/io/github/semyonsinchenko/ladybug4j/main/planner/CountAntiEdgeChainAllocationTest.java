package io.github.semyonsinchenko.ladybug4j.main.planner;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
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
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatches;
import io.github.semyonsinchenko.ladybug4j.processor.TaskScheduler;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import io.github.semyonsinchenko.ladybug4j.storage.transaction.Transaction;
import java.util.Random;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The anti-edge count split across workers allocates its per-job state once per job, not per morsel
 * of middle nodes: between two graphs of the same shape that differ only in person count, a warmed
 * execution at three workers allocates at most a few objects of worker heap per extra morsel.
 */
@Tag("allocation")
@Timeout(300)
class CountAntiEdgeChainAllocationTest {

  // A few objects per extra morsel: the tolerance of the shared helper, not a per-morsel shell.
  private static final long BUDGET = 64;
  private static final int CAPACITY = 1024;
  private static final int THREADS = 3;

  private static InMemoryTables graph(int persons) {
    TestCatalog catalog =
        new TestCatalog()
            .node("P", "id", property("id", LogicalTypeId.INT64))
            .node("T", "id", property("id", LogicalTypeId.INT64))
            .rel("K", "P", "P")
            .rel("I", "P", "T");
    Object[] ids = new Object[persons];
    for (int i = 0; i < persons; i++) {
      ids[i] = (long) i;
    }
    InMemoryTables.Builder builder =
        InMemoryTables.builder(catalog).column("P", "id", ids).column("T", "id", 0L, 1L);
    Random random = new Random(86);
    for (int e = 0; e < 3 * persons; e++) {
      builder.edge("K", random.nextInt(persons), random.nextInt(persons));
    }
    for (int p = 0; p < persons; p++) {
      builder.edge("I", p, p % 2);
    }
    return builder.build();
  }

  private static PhysicalPlan plan(InMemoryStorage storage) {
    PhysicalPlan plan =
        InMemoryQueries.map(
            storage, InMemoryStatistics.of(storage), CountChainQueriesTest.Q9 + " RETURN count(*)");
    assertTrue(plan.explain().contains("COUNT_ANTI_EDGE_CHAIN"), plan.explain());
    return plan;
  }

  /** The worker heap bytes of one execution. */
  private static long run(
      InMemoryStorage storage,
      PhysicalPlan plan,
      TaskScheduler scheduler,
      MemoryGovernor governor) {
    try (Transaction transaction = storage.transaction()) {
      long before = scheduler.workerAllocatedBytes();
      MemoryScope scope = MemoryScope.create("anti-edge allocation", ScopeRole.QUERY);
      ExecutionContext context =
          ExecutionContext.create(
              transaction,
              governor,
              scope,
              ExecutionOptions.withThreads(THREADS).withVectorCapacity(CAPACITY));
      try {
        ResultBatches.execute(scheduler, plan, context).close();
      } finally {
        scope.close();
      }
      assertEquals(0, governor.outstandingBytes());
      return scheduler.workerAllocatedBytes() - before;
    }
  }

  @Test
  void theSplitCountAllocatesNothingPerMorsel() {
    int fewPersons = 4_096;
    int manyPersons = 36_864;
    long extraMorsels = (manyPersons - fewPersons) / CAPACITY;
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    try (InMemoryTables fewTables = graph(fewPersons);
        InMemoryTables manyTables = graph(manyPersons);
        TaskScheduler scheduler = TaskScheduler.create(THREADS)) {
      InMemoryStorage few = InMemoryStorage.of(fewTables);
      InMemoryStorage many = InMemoryStorage.of(manyTables);
      PhysicalPlan fewPlan = plan(few);
      PhysicalPlan manyPlan = plan(many);
      AllocationBudget.assertSteadyState(
          "anti-edge count worker heap per extra morsel",
          BUDGET,
          5,
          () -> {
            long small = run(few, fewPlan, scheduler, governor);
            long large = run(many, manyPlan, scheduler, governor);
            return Math.max(0, (large - small) / extraMorsels);
          });
    } finally {
      governor.close();
    }
  }
}
