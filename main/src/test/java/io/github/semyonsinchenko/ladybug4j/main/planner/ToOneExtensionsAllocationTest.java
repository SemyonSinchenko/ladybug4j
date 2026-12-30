package io.github.semyonsinchenko.ladybug4j.main.planner;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.ParameterValues;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.Multiplicity;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.StoredDirections;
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
 * A warmed to-one extension (rule {@code ToOneExtensions}) allocates no Java object per bound node
 * or neighbour, and every execution of one prepared plan leases the same buffers.
 *
 * <p>Two graphs differ in their node count, four times as many in the second; every node but one in
 * five has one neighbour through a relationship with a property. The heap difference of a warmed
 * execution is what the extra bound nodes cost.
 */
@Timeout(300)
class ToOneExtensionsAllocationTest {

  private static final String QUERY =
      "MATCH (a:P)-[r:R]->(b:P) RETURN a.id % 7, count(*), min(b.id), max(r.w)";

  private static final PassSequence TO_ONE =
      OptimizerRules.only(List.of("ToOneExtensions", "ToOneExtensionCosts")).sequence();

  private static InMemoryTables graph(int nodes) {
    TestCatalog catalog =
        new TestCatalog()
            .node("P", "id", property("id", LogicalTypeId.INT64))
            .rel(
                "R",
                "P",
                "P",
                StoredDirections.BOTH,
                Multiplicity.MANY,
                Multiplicity.ONE,
                property("w", LogicalTypeId.INT64));
    Object[] ids = new Object[nodes];
    for (int i = 0; i < nodes; i++) {
      ids[i] = (long) i;
    }
    InMemoryTables.Builder builder = InMemoryTables.builder(catalog).column("P", "id", ids);
    Random random = new Random(75);
    for (int node = 0; node < nodes; node++) {
      if (node % 5 != 0) {
        builder.edge("R", node, random.nextInt(nodes), (long) random.nextInt(100));
      }
    }
    return builder.build();
  }

  /** Worker heap bytes and native owners of each of {@code runs} executions. */
  private static long[][] measure(InMemoryTables tables, String query, int runs) {
    InMemoryStorage storage = InMemoryStorage.of(tables);
    PhysicalPlan plan =
        InMemoryQueries.map(
            storage, InMemoryStatistics.of(storage), query, ParameterValues.empty(), "UTC", TO_ONE);
    assertTrue(plan.explain().contains(" toOne"), plan.explain());
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    long[][] measured = new long[runs][];
    try (TaskScheduler scheduler = TaskScheduler.create(1);
        Transaction transaction = storage.transaction()) {
      for (int run = 0; run < runs; run++) {
        long owners = governor.metrics().snapshot().ownersAllocated();
        long before = scheduler.workerAllocatedBytes();
        MemoryScope scope = MemoryScope.create("to-one extensions allocation", ScopeRole.QUERY);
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
  void warmedExecutionsAllocateNothingPerBoundNodeAndLeaseTheSameBuffers() {
    String query = QUERY;
    int fewNodes = 3000;
    int manyNodes = 12000;
    long[][] few;
    long[][] many;
    try (InMemoryTables tables = graph(fewNodes)) {
      few = measure(tables, query, 30);
    }
    try (InMemoryTables tables = graph(manyNodes)) {
      many = measure(tables, query, 30);
    }
    long fewBytes = minimumOfLast(few, 10, 0);
    long manyBytes = minimumOfLast(many, 10, 0);
    // An object per bound node would cost at least 16 bytes for each of the 9000 extra nodes. The
    // extra node morsels of the scan below are its per-morsel constant.
    long extraMorsels = (manyNodes - fewNodes) / 2048 + 1;
    assertTrue(
        manyBytes - fewBytes <= 512 * extraMorsels + 4096,
        "more bound nodes cost " + (manyBytes - fewBytes) + " bytes; few " + fewBytes);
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
