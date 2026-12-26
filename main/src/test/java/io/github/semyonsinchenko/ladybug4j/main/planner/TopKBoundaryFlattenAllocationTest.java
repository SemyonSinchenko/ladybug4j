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
 * A warmed degree-counting extension (opt-in rule {@code DegreeCounts}) allocates no Java object
 * per bound node, although it emits one batch per bound node, and every execution of one prepared
 * plan leases the same buffers.
 *
 * <p>Two graphs differ in their node count, four times as many in the second, with the same number
 * of edges per node; the heap difference of a warmed execution is what the extra bound nodes cost.
 */
@Timeout(300)
class TopKBoundaryFlattenAllocationTest {

  private static final int PERSONS = 200;
  private static final String QUERY =
      "MATCH (p:P {id: 7})-[:R*1..2]-(f:P)<-[:C]-(c:M) RETURN f.id, c.id, c.day"
          + " ORDER BY c.day DESC, c.id LIMIT 20";
  private static final PassSequence BOUNDARY =
      OptimizerRules.only(List.of("TopKBoundaryFlatten")).sequence();

  private static InMemoryTables graph(int comments) {
    TestCatalog catalog =
        new TestCatalog()
            .node("P", "id", property("id", LogicalTypeId.INT64))
            .node(
                "M",
                "id",
                property("id", LogicalTypeId.INT64),
                property("day", LogicalTypeId.INT64))
            .rel("R", "P", "P")
            .rel("C", "M", "P");
    Object[] persons = new Object[PERSONS];
    for (int i = 0; i < PERSONS; i++) {
      persons[i] = (long) i;
    }
    Object[] ids = new Object[comments];
    Object[] days = new Object[comments];
    Random random = new Random(79);
    for (int i = 0; i < comments; i++) {
      ids[i] = (long) i;
      days[i] = (long) random.nextInt(1_000_000);
    }
    InMemoryTables.Builder builder =
        InMemoryTables.builder(catalog)
            .column("P", "id", persons)
            .column("M", "id", ids)
            .column("M", "day", days);
    for (int p = 0; p < PERSONS; p++) {
      for (int k = 1; k <= 3; k++) {
        builder.edge("R", p, (p + k) % PERSONS);
      }
    }
    for (int i = 0; i < comments; i++) {
      builder.edge("C", i, i % PERSONS);
    }
    return builder.build();
  }

  /** Worker heap bytes and native owners of each of {@code runs} executions. */
  private static long[][] measure(InMemoryTables tables, int runs) {
    InMemoryStorage storage = InMemoryStorage.of(tables);
    PhysicalPlan plan =
        InMemoryQueries.map(
            storage,
            InMemoryStatistics.of(storage),
            QUERY,
            ParameterValues.empty(),
            "UTC",
            BOUNDARY);
    assertTrue(plan.explain().contains("topKBoundary"), plan.explain());
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    long[][] measured = new long[runs][];
    try (TaskScheduler scheduler = TaskScheduler.create(1);
        Transaction transaction = storage.transaction()) {
      for (int run = 0; run < runs; run++) {
        long owners = governor.metrics().snapshot().ownersAllocated();
        long before = scheduler.workerAllocatedBytes();
        MemoryScope scope =
            MemoryScope.create("top-k boundary flatten allocation", ScopeRole.QUERY);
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
  void warmedExecutionsAllocateNothingPerFlattenedBatchAndLeaseTheSameBuffers() {
    int fewComments = 120_000;
    int manyComments = 480_000;
    long[][] few;
    long[][] many;
    try (InMemoryTables tables = graph(fewComments)) {
      few = measure(tables, 30);
    }
    try (InMemoryTables tables = graph(manyComments)) {
      many = measure(tables, 30);
    }
    long fewBytes = minimumOfLast(few, 10, 0);
    long manyBytes = minimumOfLast(many, 10, 0);
    // An object per row would cost at least 16 bytes for each of the 360,000 extra comments; the
    // extra scan morsels and batches cost their borrowed shells, a per-batch constant.
    long extraBatches = 2L * (manyComments - fewComments) / 2048 + 1;
    assertTrue(
        manyBytes - fewBytes <= 256 * extraBatches + 4096,
        "more comments cost " + (manyBytes - fewBytes) + " bytes; few " + fewBytes);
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
