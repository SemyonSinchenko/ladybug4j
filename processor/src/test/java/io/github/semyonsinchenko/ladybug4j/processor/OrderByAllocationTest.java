package io.github.semyonsinchenko.ladybug4j.processor;

import static io.github.semyonsinchenko.ladybug4j.processor.AggregateTestPlans.row;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.IntervalMath;
import io.github.semyonsinchenko.ladybug4j.processor.AggregateTestPlans.Batch;
import io.github.semyonsinchenko.ladybug4j.processor.AggregateTestPlans.ChunkSpec;
import io.github.semyonsinchenko.ladybug4j.processor.AggregateTestPlans.Source;
import io.github.semyonsinchenko.ladybug4j.processor.OrderByTestPlans.Key;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntFunction;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Steady-state order-by allocation: per extra batch, the sink (with its combine sort), the top-k
 * boundary filter, and the result scan stay within the documented shell constant, measured as
 * worker-thread heap bytes between a short and a long run of the same batch shape; native owners
 * grow only with the doubling columns and the sort scratch, logarithmically in the rows, never per
 * batch.
 */
@Timeout(600)
class OrderByAllocationTest {

  private static final LogicalTypeId INT64 = LogicalTypeId.INT64;
  private static final LogicalTypeId STRING = LogicalTypeId.STRING;
  private static final LogicalTypeId DATE = LogicalTypeId.DATE;
  private static final LogicalTypeId BOOL = LogicalTypeId.BOOL;

  private final MemoryGovernor governor = new MemoryGovernor(1L << 33, new MemoryMetrics());

  /** Runs every pipeline of a plan topped by a counting sink; returns the profile. */
  private QueryProfile runAll(PhysicalPlan plan, TaskScheduler scheduler) {
    try (MemoryScope scope = MemoryScope.create("budget", ScopeRole.QUERY)) {
      ExecutionContext context =
          // Pins the default capacity: the counted batches are vectors of the native default.
          TestPlans.context(
              governor,
              scope,
              ExecutionOptions.withThreads(1).withVectorCapacity(Limits.DEFAULT_VECTOR_CAPACITY));
      context.start(plan);
      try {
        for (Pipeline pipeline : plan.pipelines()) {
          new Task(plan, pipeline, context).run(scheduler);
        }
      } finally {
        for (OperatorSharedState state : context.sharedStates()) {
          if (state != null) {
            state.close();
          }
        }
      }
      return context.profile();
    }
  }

  /**
   * The worker heap bytes per extra batch of {@code operator} between {@code few} and {@code many},
   * and the extra native owners of {@code many}.
   */
  private long[] perBatch(PhysicalPlan few, PhysicalPlan many, int operator, int minimum) {
    try (TaskScheduler scheduler = TaskScheduler.create(1)) {
      for (int i = 0; i < 3; i++) {
        runAll(few, scheduler);
        runAll(many, scheduler);
      }
      long owners = governor.metrics().snapshot().ownersAllocated();
      long before = scheduler.workerAllocatedBytes();
      long fewBatches = runAll(few, scheduler).get(QueryProfile.Metric.BATCHES, operator);
      long small = scheduler.workerAllocatedBytes() - before;
      long fewOwners = governor.metrics().snapshot().ownersAllocated() - owners;
      owners = governor.metrics().snapshot().ownersAllocated();
      before = scheduler.workerAllocatedBytes();
      long manyBatches = runAll(many, scheduler).get(QueryProfile.Metric.BATCHES, operator);
      long large = scheduler.workerAllocatedBytes() - before;
      long manyOwners = governor.metrics().snapshot().ownersAllocated() - owners;
      long batches = manyBatches - fewBatches;
      assertTrue(batches >= minimum, "batches " + batches);
      return new long[] {Math.max(0, (large - small) / batches), manyOwners - fewOwners};
    }
  }

  private static Object[][] rows(IntFunction<Object[]> row) {
    Object[][] rows = new Object[2048][];
    for (int i = 0; i < rows.length; i++) {
      rows[i] = row.apply(i);
    }
    return rows;
  }

  private static PhysicalPlan counted(
      Source source, long skip, long limit, boolean topK, Key... keys) {
    return OrderByTestPlans.plan(
        source, List.of(keys), skip, limit, topK, JoinTestPlans.counting());
  }

  /**
   * Asserts the sink budget over 4 and 204 batches of {@code batch}: at most two shell constants
   * per batch, and at most {@code growthOwners} more native owners for the long run, which only the
   * doubling columns and the sort scratch allocate.
   */
  private void assertSinkBudget(
      String shape, List<ChunkSpec> chunks, Batch batch, long growthOwners, Key... keys) {
    long[] measured =
        perBatch(
            counted(new Source(0, chunks, List.of(batch), 4), 0, -1, false, keys),
            counted(new Source(0, chunks, List.of(batch), 204), 0, -1, false, keys),
            OrderByTestPlans.SINK,
            200);
    long budget = 2 * OperatorLocalState.BATCH_SHELL_BUDGET_BYTES;
    assertTrue(
        measured[0] <= budget, shape + ": " + measured[0] + " bytes per batch, budget " + budget);
    assertTrue(
        measured[1] <= growthOwners,
        shape + ": " + measured[1] + " extra owners, at most " + growthOwners + " from doubling");
  }

  @Test
  @Tag("allocation")
  void theSinkAndItsSortStayWithinTheShellBudgetPerBatch() {
    // 8 192 to 417 792 rows: at most 6 doublings of every column, plus the sort scratch.
    assertSinkBudget(
        "every key type",
        List.of(ChunkSpec.unflat(BOOL, INT64, DATE, STRING)),
        Batch.of(rows(i -> row(i % 2 == 0, (long) (i * 7919 % 2048), i % 400, "k" + (i % 97)))),
        6 * 12L + 2,
        Key.asc(0, 0),
        Key.desc(0, 1),
        Key.asc(0, 2),
        Key.desc(0, 3));
    // The normalized interval key, with equal values of different spelling.
    assertSinkBudget(
        "INTERVAL key",
        List.of(ChunkSpec.unflat(LogicalTypeId.INTERVAL, INT64)),
        Batch.of(
            rows(
                i ->
                    row(
                        new long[] {IntervalMath.word0(i % 3, 30 - i % 30), i % 5},
                        (long) (i * 7919 % 2048)))),
        6 * 12L + 2,
        Key.desc(0, 0),
        Key.asc(0, 1));
    // One row per batch: 4 and 204 rows inside the first allocation of the flat columns, while
    // the unflat group's 8 192 to 417 792 tuples double its three string buffers 6 times.
    assertSinkBudget(
        "unflat payload group",
        List.of(ChunkSpec.flat(INT64, STRING), ChunkSpec.unflat(STRING)),
        Batch.of(
                rows(i -> row((long) i, "flat-" + i)),
                rows(i -> row("tuple-" + i + "-with-a-long-tail")))
            .flatAt(17, -1),
        6 * 3L + 2,
        Key.asc(0, 0),
        Key.desc(0, 1));
  }

  @Test
  @Tag("allocation")
  void theTopKBoundaryFilterStaysWithinTheShellBudgetPerBatch() {
    // After the first reduction almost every row orders at or after the boundary.
    List<ChunkSpec> chunks = List.of(ChunkSpec.unflat(INT64, STRING));
    Batch batch = Batch.of(rows(i -> row((long) (i * 7919 % 2048), "payload-" + i)));
    long[] measured =
        perBatch(
            counted(new Source(0, chunks, List.of(batch), 12), 0, 10, true, Key.asc(0, 0)),
            counted(new Source(0, chunks, List.of(batch), 212), 0, 10, true, Key.asc(0, 0)),
            OrderByTestPlans.SINK,
            200);
    long budget = 2 * OperatorLocalState.BATCH_SHELL_BUDGET_BYTES;
    assertTrue(measured[0] <= budget, "top-k: " + measured[0] + " bytes per batch");
    assertTrue(measured[1] <= 2, "top-k: " + measured[1] + " extra owners");
    // A descending DOUBLE first key, which the boundary pre-filter rejects before encoding.
    List<ChunkSpec> doubles = List.of(ChunkSpec.unflat(LogicalTypeId.DOUBLE, STRING));
    Batch doubleBatch = Batch.of(rows(i -> row((i * 7919 % 2048) / 8.0, "payload-" + i)));
    long[] doubleMeasured =
        perBatch(
            counted(new Source(0, doubles, List.of(doubleBatch), 12), 0, 10, true, Key.desc(0, 0)),
            counted(new Source(0, doubles, List.of(doubleBatch), 212), 0, 10, true, Key.desc(0, 0)),
            OrderByTestPlans.SINK,
            200);
    assertTrue(
        doubleMeasured[0] <= budget, "DOUBLE top-k: " + doubleMeasured[0] + " bytes per batch");
    assertTrue(doubleMeasured[1] <= 2, "DOUBLE top-k: " + doubleMeasured[1] + " extra owners");
  }

  @Test
  @Tag("allocation")
  void theScanStaysWithinTheShellBudgetPerBatch() {
    List<ChunkSpec> chunks = List.of(ChunkSpec.unflat(INT64, STRING));
    List<Batch> batches = new ArrayList<>();
    for (int b = 0; b < 104; b++) {
      int base = b * 2048;
      batches.add(Batch.of(rows(i -> row((long) (base + i) * 31 % 999_983, "s" + (i % 13)))));
    }
    long[] measured =
        perBatch(
            counted(new Source(0, chunks, batches.subList(0, 4)), 0, -1, false, Key.asc(0, 0)),
            counted(new Source(0, chunks, batches), 0, -1, false, Key.asc(0, 0)),
            OrderByTestPlans.SCAN,
            100);
    // Each extra output batch also stands for one extra input batch of the source and the sink.
    long budget = 3 * OperatorLocalState.BATCH_SHELL_BUDGET_BYTES;
    assertTrue(
        measured[0] <= budget, "scan: " + measured[0] + " bytes per batch, budget " + budget);
  }
}
