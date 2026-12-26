package io.github.semyonsinchenko.ladybug4j.main.planner;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.ParameterValues;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerRules;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatches;
import io.github.semyonsinchenko.ladybug4j.processor.TaskScheduler;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import io.github.semyonsinchenko.ladybug4j.storage.transaction.Transaction;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A warmed weighted walk extend (opt-in rule {@code WeightedRecursiveWalks}) and the scan of its
 * rows allocate no Java object per level entry or per batch of one walk count, and every execution
 * of one prepared plan leases the same buffers.
 *
 * <p>Two graphs have the same nodes and differ only in their edges, eight times as many in the
 * second, so the walks reach several times as many level entries in more runs of one walk count.
 * The heap difference of a warmed execution is what the extra entries cost.
 */
@Timeout(300)
class WeightedWalksAllocationTest {

  private static final int NODES = 3000;
  private static final String QUERY =
      "MATCH (a:P)-[:R*1..2]->(b:P) WHERE a.id < 300 RETURN b.id % 7, count(*)";
  private static final PassSequence WEIGHTED =
      OptimizerRules.only(List.of("WeightedRecursiveWalks")).sequence();

  private static InMemoryTables graph(int edgesPerNode) {
    TestCatalog catalog =
        new TestCatalog().node("P", "id", property("id", LogicalTypeId.INT64)).rel("R", "P", "P");
    Object[] ids = new Object[NODES];
    for (int i = 0; i < NODES; i++) {
      ids[i] = (long) i;
    }
    InMemoryTables.Builder builder = InMemoryTables.builder(catalog).column("P", "id", ids);
    Random random = new Random(71);
    for (int e = 0; e < NODES * edgesPerNode; e++) {
      // A small target range makes many walks meet, so walk counts above one are common.
      builder.edge("R", random.nextInt(NODES), random.nextInt(NODES / 4));
    }
    return builder.build();
  }

  /** Worker heap bytes, native owners and recursive rows of each of {@code runs} executions. */
  private static long[][] measure(InMemoryTables tables, int runs) {
    InMemoryStorage storage = InMemoryStorage.of(tables);
    PhysicalPlan plan =
        InMemoryQueries.map(
            storage,
            InMemoryStatistics.of(storage),
            QUERY,
            ParameterValues.empty(),
            "UTC",
            WEIGHTED);
    assertTrue(plan.explain().contains("weighted-walks"), plan.explain());
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    long[][] measured = new long[runs][];
    try (TaskScheduler scheduler = TaskScheduler.create(1);
        Transaction transaction = storage.transaction()) {
      for (int run = 0; run < runs; run++) {
        long owners = governor.metrics().snapshot().ownersAllocated();
        long before = scheduler.workerAllocatedBytes();
        MemoryScope scope = MemoryScope.create("weighted walks allocation", ScopeRole.QUERY);
        ExecutionContext context =
            ExecutionContext.create(transaction, governor, scope, ExecutionOptions.withThreads(1));
        try {
          ResultBatches.execute(scheduler, plan, context).close();
        } finally {
          scope.close();
        }
        measured[run] =
            new long[] {
              scheduler.workerAllocatedBytes() - before,
              governor.metrics().snapshot().ownersAllocated() - owners
            };
        assertEquals(0, governor.outstandingBytes(), "run " + run);
      }
    } finally {
      governor.close();
    }
    return measured;
  }

  @Test
  @Tag("allocation")
  void warmedExecutionsAllocateNothingPerLevelEntryAndLeaseTheSameBuffers() {
    long[][] few;
    long[][] many;
    try (InMemoryTables tables = graph(1)) {
      few = measure(tables, 30);
    }
    try (InMemoryTables tables = graph(8)) {
      many = measure(tables, 30);
    }
    long fewBytes = minimumOfLast(few, 10, 0);
    long manyBytes = minimumOfLast(many, 10, 0);
    // The second graph's walks reach far more level entries; an object per entry or per run of
    // one walk count would cost at least 16 bytes each. The extra edges add neighbour batches,
    // whose borrowed shells are the scan's per-batch constant.
    long extraEdgeBatches = 2L * 7 * NODES / 2048;
    assertTrue(
        manyBytes - fewBytes <= 128 * extraEdgeBatches + 4096,
        "more walks cost " + (manyBytes - fewBytes) + " bytes; few " + fewBytes);
    for (int run = 10; run < few.length; run++) {
      assertEquals(few[10][1], few[run][1], "owners of run " + run);
    }
  }

  private static long minimumOfLast(long[][] runs, int count, int column) {
    long minimum = Long.MAX_VALUE;
    for (int run = runs.length - count; run < runs.length; run++) {
      minimum = Math.min(minimum, runs[run][column]);
    }
    return minimum;
  }
}
