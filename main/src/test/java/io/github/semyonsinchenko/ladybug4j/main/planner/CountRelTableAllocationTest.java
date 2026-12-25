package io.github.semyonsinchenko.ladybug4j.main.planner;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatches;
import io.github.semyonsinchenko.ladybug4j.processor.TaskScheduler;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import io.github.semyonsinchenko.ladybug4j.storage.transaction.Transaction;
import java.lang.management.ManagementFactory;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The direct relationship-table count reads degrees by morsels of bound offsets and allocates no
 * heap object per morsel: a warmed execution over a table of 100 morsels allocates at most the
 * object tolerance more, per extra morsel, than one over 10 morsels, on the caller and the worker
 * threads together.
 */
@Tag("allocation")
@Timeout(300)
class CountRelTableAllocationTest {

  private static final String QUERY = "MATCH (a:A)-[:R]->(b:B) RETURN count(*)";
  private static final int MORSEL = 2048;
  private static final long BUDGET = AllocationBudget.OBJECT_BYTES;

  private static final com.sun.management.ThreadMXBean THREADS =
      (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();

  /** {@code morsels} morsels of A nodes, each with two edges to the ten B nodes. */
  private static InMemoryStorage graph(int morsels) {
    int nodes = morsels * MORSEL;
    TestCatalog catalog =
        new TestCatalog()
            .node("A", "id", property("id", LogicalTypeId.INT64))
            .node("B", "id", property("id", LogicalTypeId.INT64))
            .rel("R", "A", "B");
    Object[] ids = new Object[nodes];
    Object[] bIds = new Object[10];
    for (int i = 0; i < 10; i++) {
      bIds[i] = (long) i;
    }
    InMemoryTables.Builder builder = InMemoryTables.builder(catalog);
    for (int i = 0; i < nodes; i++) {
      ids[i] = (long) i;
      builder.edge("R", i, i % 10);
      builder.edge("R", i, (i + 3) % 10);
    }
    builder.column("A", "id", ids).column("B", "id", bIds);
    return InMemoryStorage.of(builder.build());
  }

  /** The heap bytes one execution allocates on the caller and the worker threads. */
  private static long run(
      InMemoryStorage storage,
      PhysicalPlan plan,
      TaskScheduler scheduler,
      MemoryGovernor governor) {
    try (Transaction transaction = storage.transaction()) {
      long workers = scheduler.workerAllocatedBytes();
      long caller = THREADS.getCurrentThreadAllocatedBytes();
      MemoryScope scope = MemoryScope.create("count rel table allocation", ScopeRole.QUERY);
      ExecutionContext context =
          ExecutionContext.create(transaction, governor, scope, ExecutionOptions.withThreads(2));
      try {
        ResultBatches.execute(scheduler, plan, context).close();
      } finally {
        scope.close();
      }
      return THREADS.getCurrentThreadAllocatedBytes()
          - caller
          + scheduler.workerAllocatedBytes()
          - workers;
    }
  }

  private static boolean counts(PhysicalPlan plan) {
    for (int id = 0; id < plan.operatorCount(); id++) {
      if (plan.operator(id) != null
          && plan.operator(id).type() == PhysicalOperatorType.COUNT_REL_TABLE) {
        return true;
      }
    }
    return false;
  }

  @Test
  void theCountAllocatesNoObjectPerMorsel() {
    InMemoryStorage few = graph(10);
    InMemoryStorage many = graph(100);
    PhysicalPlan fewPlan = InMemoryQueries.map(few, InMemoryStatistics.of(few), QUERY);
    PhysicalPlan manyPlan = InMemoryQueries.map(many, InMemoryStatistics.of(many), QUERY);
    assertEquals(true, counts(fewPlan), fewPlan.explain());
    assertEquals(fewPlan.explain(), manyPlan.explain(), "one plan shape");
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    try (TaskScheduler scheduler = TaskScheduler.create(2)) {
      AllocationBudget.assertSteadyState(
          "count rel table heap per extra morsel",
          BUDGET,
          5,
          () -> {
            long small = run(few, fewPlan, scheduler, governor);
            long large = run(many, manyPlan, scheduler, governor);
            return Math.max(0, (large - small) / 90);
          });
    } finally {
      governor.close();
    }
  }
}
