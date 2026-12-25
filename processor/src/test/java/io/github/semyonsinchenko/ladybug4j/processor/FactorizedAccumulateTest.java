package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.spill.MemoryPlanner;
import io.github.semyonsinchenko.ladybug4j.common.spill.QueryMemoryPlan;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillManager;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillOptions;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.processor.accumulate.FactorizedTable;
import io.github.semyonsinchenko.ladybug4j.processor.accumulate.FactorizedTableScan;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultCollector;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * An accumulate whose payloads lie in several groups stores one factorized tuple per input batch,
 * each unflat group's rows as one list, and its scan emits each stored tuple as one batch. The
 * child pipeline is source {@code 0} (chunk 0 {@code v}, chunk 1 {@code w}) into accumulate {@code
 * 1}; the parent is scan {@code 2}, optionally a pass-through marked as an extend, and counting
 * sink {@code 3} or {@code 4}.
 */
@Timeout(120)
class FactorizedAccumulateTest {

  private final MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());

  @TempDir Path spillRoot;

  private static final FactorizedTable.Shape TWO_LISTS =
      new FactorizedTable.Shape(new int[0], new int[][] {{0}, {1}});

  private static final FactorizedTable.Shape FLAT_AND_LIST =
      new FactorizedTable.Shape(new int[] {1}, new int[][] {{0}});

  /**
   * The plan of {@code source} accumulated as {@code shape}, scanned, optionally behind an extend.
   */
  private static PhysicalPlan plan(
      TestPlans.NumberSource source, FactorizedTable.Shape shape, boolean extendPipeline) {
    ResultSetDescriptor childDescriptor = TestPlans.descriptor(1, 1);
    ResultCollector accumulate =
        ResultCollector.accumulate(
            1,
            source,
            List.of("v", "w"),
            List.of(LogicalType.of(LogicalTypeId.INT64), LogicalType.of(LogicalTypeId.INT64)),
            List.of(new DataPos(0, 0), new DataPos(1, 0)),
            new int[] {0, 1},
            childDescriptor,
            new boolean[2],
            shape);
    boolean flatW = shape.flatColumns() > 0;
    FactorizedTableScan scan =
        new FactorizedTableScan(
            2,
            accumulate,
            new int[] {0, 1},
            flatW ? new int[] {1} : new int[0],
            new int[] {0, 1},
            new int[] {0, 1},
            false,
            shape);
    List<PhysicalOperator> parentChain = new ArrayList<>();
    parentChain.add(scan);
    PhysicalOperator top = scan;
    if (extendPipeline) {
      top = new ExtendMarker(4, scan);
      parentChain.add(top);
    }
    TestPlans.CountingSink sink = new TestPlans.CountingSink(3, top, new int[] {0, 1}, true, null);
    parentChain.add(sink);
    ResultSetDescriptor parentDescriptor =
        new ResultSetDescriptor(
            List.of(
                new ResultSetDescriptor.ChunkDescriptor(
                    false, false, List.of("v"), List.of(LogicalTypeId.INT64), false),
                new ResultSetDescriptor.ChunkDescriptor(
                    flatW, flatW, List.of("w"), List.of(LogicalTypeId.INT64), false)));
    Pipeline child =
        new Pipeline(0, List.of(source, accumulate), List.of(), childDescriptor, List.of());
    Pipeline parent = new Pipeline(1, parentChain, List.of(child), parentDescriptor, List.of());
    List<PhysicalOperator> operators = new ArrayList<>(List.of(source, accumulate, scan, sink));
    if (extendPipeline) {
      operators.add(top);
    }
    return new PhysicalPlan(
        sink, List.of(child, parent), TestPlans.byId(operators), List.of("v", "w"));
  }

  private record Outcome(TestPlans.CountingSink.Shared sink, QueryProfile profile) {}

  private Outcome run(PhysicalPlan plan, int threads) {
    try (TaskScheduler scheduler = TaskScheduler.create(threads)) {
      return run(plan, ExecutionOptions.withThreads(threads), scheduler);
    }
  }

  private Outcome run(PhysicalPlan plan, ExecutionOptions options, TaskScheduler scheduler) {
    return run(plan, options, scheduler, null);
  }

  /** Runs {@code plan}; with {@code memoryPlan}, the accumulate is a spillable consumer. */
  private Outcome run(
      PhysicalPlan plan,
      ExecutionOptions options,
      TaskScheduler scheduler,
      QueryMemoryPlan memoryPlan) {
    try (MemoryScope scope = MemoryScope.create("factorized", ScopeRole.QUERY)) {
      ExecutionContext context = TestPlans.context(governor, scope, options);
      if (memoryPlan != null) {
        context.useMemoryPlan(memoryPlan);
      }
      context.start(plan);
      try {
        for (Pipeline pipeline : plan.pipelines()) {
          new Task(plan, pipeline, context).run(scheduler);
        }
        return new Outcome(
            (TestPlans.CountingSink.Shared) context.sharedStates()[3], context.profile());
      } finally {
        for (OperatorSharedState state : context.sharedStates()) {
          if (state != null) {
            state.close();
          }
        }
      }
    }
  }

  /**
   * "One batch per stored tuple" and "Accumulate counts no flattened rows": a flat {@code w} and an
   * unflat {@code v} with multiplicity 2 store one tuple row per batch and copy, repeated, and the
   * scan emits each as one batch whose {@code v} chunk selects the batch's rows.
   */
  @Test
  void aFlatAndAnUnflatGroupStoreOneTuplePerBatch() {
    int batches = 9;
    int rows = 700;
    TestPlans.NumberSource source =
        new TestPlans.NumberSource(0, batches, rows, SelectionForm.INDEXED, 1, 2, 0, null);
    PhysicalPlan plan = plan(source, FLAT_AND_LIST, false);
    long selected = source.selectedPerBatch();
    for (int threads : new int[] {1, 3}) {
      Outcome outcome = run(plan, threads);
      String label = threads + " workers";
      assertEquals(batches * selected * 2, outcome.sink().tuples.get(), label);
      assertEquals(batches * 2, outcome.sink().forms.size(), "one batch per stored tuple " + label);
      assertEquals(0, outcome.profile().get(QueryProfile.Metric.FLATTENED_ROWS, 1), label);
      assertEquals(
          batches * selected * 2, outcome.profile().get(QueryProfile.Metric.OUTPUT_ROWS, 1), label);
      List<Long> values = new ArrayList<>(outcome.sink().values);
      values.sort(null);
      List<Long> expected = new ArrayList<>();
      for (long batch = 0; batch < batches; batch++) {
        for (int i = 0; i < rows; i += 2) {
          expected.add(batch * rows + i);
          expected.add(batch * rows + i);
        }
      }
      assertEquals(expected, values, label);
    }
  }

  /**
   * "Lists longer than the scan's chunk": lists of 2,000 and 1,500 rows, stored by a pipeline at
   * the execution capacity, go to a parent pipeline whose extend gives it 1,024-row chunks. Each
   * tuple goes out as every combination of its lists' pieces, two by two, and the tuples equal
   * those of the same plan without the extend.
   */
  @Test
  void listsLongerThanTheScanChunksGoOutInPieces() {
    int batches = 4;
    int rows = 2000;
    int second = 1500;
    TestPlans.NumberSource source =
        new TestPlans.NumberSource(0, batches, rows, SelectionForm.ALL, second, 1, 0, null);
    for (boolean extend : new boolean[] {false, true}) {
      PhysicalPlan plan = plan(source, TWO_LISTS, extend);
      for (int threads : new int[] {1, 3}) {
        Outcome outcome = run(plan, threads);
        String label = (extend ? "1,024-row chunks, " : "execution chunks, ") + threads;
        assertEquals((long) batches * rows * second, outcome.sink().tuples.get(), label);
        int pieces = extend ? 4 : 1;
        assertEquals(batches * pieces, outcome.sink().forms.size(), label);
        long secondRows = 0;
        for (long count : outcome.sink().secondSelected) {
          secondRows += count;
        }
        assertEquals((long) batches * second * (extend ? 2 : 1), secondRows, label);
        List<Long> values = new ArrayList<>(outcome.sink().values);
        values.sort(null);
        int copies = extend ? 2 : 1;
        assertEquals((long) batches * rows * copies, values.size(), label);
        for (int i = 0; i < values.size(); i++) {
          assertEquals(i / copies, values.get(i), label + " at " + i);
        }
      }
    }
  }

  /** "Empty groups store nothing": batches whose {@code v} group selects no row store no tuple. */
  @Test
  void batchesWithAnEmptyGroupStoreNothing() {
    TestPlans.NumberSource source =
        new TestPlans.NumberSource(0, 5, 0, SelectionForm.ALL, 3, 1, 0, null);
    for (int threads : new int[] {1, 3}) {
      Outcome outcome = run(plan(source, TWO_LISTS, false), threads);
      assertEquals(0, outcome.sink().tuples.get());
      assertEquals(0, outcome.sink().forms.size());
      assertEquals(0, outcome.profile().get(QueryProfile.Metric.OUTPUT_ROWS, 1));
      assertEquals(0, governor.outstandingBytes(), "native bytes at baseline");
    }
  }

  /**
   * The factorized append and the tuple scan allocate no more than the plan's batch shells per
   * extra input batch: four operators of the child and parent pipelines times {@link
   * OperatorLocalState#BATCH_SHELL_BUDGET_BYTES}.
   */
  @Test
  @Tag(AllocationBudget.TAG)
  void theFactorizedAppendAndScanStayWithinTheBatchShellBudget() {
    PhysicalPlan few =
        plan(
            new TestPlans.NumberSource(0, 50, 300, SelectionForm.ALL, 3, 1, 0, null),
            TWO_LISTS,
            false);
    PhysicalPlan many =
        plan(
            new TestPlans.NumberSource(0, 450, 300, SelectionForm.ALL, 3, 1, 0, null),
            TWO_LISTS,
            false);
    ExecutionOptions options = ExecutionOptions.withThreads(1);
    try (TaskScheduler scheduler = TaskScheduler.create(1)) {
      AllocationBudget.assertSteadyState(
          "factorized accumulate and tuple scan",
          4 * OperatorLocalState.BATCH_SHELL_BUDGET_BYTES,
          5,
          () -> {
            long before = scheduler.workerAllocatedBytes();
            long fewBatches =
                run(few, options, scheduler).profile().get(QueryProfile.Metric.BATCHES, 1);
            long small = scheduler.workerAllocatedBytes() - before;
            before = scheduler.workerAllocatedBytes();
            long manyBatches =
                run(many, options, scheduler).profile().get(QueryProfile.Metric.BATCHES, 1);
            long large = scheduler.workerAllocatedBytes() - before;
            long batches = manyBatches - fewBatches;
            assertTrue(batches >= 200, "batches " + batches);
            return Math.max(0, (large - small) / batches);
          });
    }
  }

  /**
   * With spilling on and room to spare, the accumulate appends through its spillable consumer,
   * whose grant check runs at every block: the append and the scan of its runs stay within the same
   * batch shell budget per extra input batch.
   */
  @Test
  @Tag(AllocationBudget.TAG)
  void theSpillableAppendAndScanStayWithinTheBatchShellBudget() {
    PhysicalPlan few =
        plan(
            new TestPlans.NumberSource(0, 50, 300, SelectionForm.ALL, 3, 1, 0, null),
            TWO_LISTS,
            false);
    PhysicalPlan many =
        plan(
            new TestPlans.NumberSource(0, 450, 300, SelectionForm.ALL, 3, 1, 0, null),
            TWO_LISTS,
            false);
    ExecutionOptions options = ExecutionOptions.withThreads(1);
    MemoryManager manager = new MemoryManager(1L << 32, 1L << 32, Duration.ofSeconds(5));
    try (SpillManager spill = SpillManager.open(new SpillOptions(spillRoot, 0));
        TaskScheduler scheduler = TaskScheduler.create(1)) {
      MemoryPlanner planner = new MemoryPlanner(manager, spill, MemoryPlanner.Settings.defaults());
      long[] executions = {0};
      AllocationBudget.assertSteadyState(
          "spillable factorized accumulate and tuple scan",
          4 * OperatorLocalState.BATCH_SHELL_BUDGET_BYTES,
          5,
          () -> {
            long before = scheduler.workerAllocatedBytes();
            long fewBatches;
            try (QueryMemoryPlan memoryPlan = planner.openQuery(governor, ++executions[0])) {
              fewBatches =
                  run(few, options, scheduler, memoryPlan)
                      .profile()
                      .get(QueryProfile.Metric.BATCHES, 1);
            }
            long small = scheduler.workerAllocatedBytes() - before;
            before = scheduler.workerAllocatedBytes();
            long manyBatches;
            try (QueryMemoryPlan memoryPlan = planner.openQuery(governor, ++executions[0])) {
              manyBatches =
                  run(many, options, scheduler, memoryPlan)
                      .profile()
                      .get(QueryProfile.Metric.BATCHES, 1);
            }
            long large = scheduler.workerAllocatedBytes() - before;
            long batches = manyBatches - fewBatches;
            assertTrue(batches >= 200, "batches " + batches);
            return Math.max(0, (large - small) / batches);
          });
    }
  }

  /**
   * A pass-through typed as an extend, so its pipeline gets {@link Pipeline#BOUND_NODE_CAPACITY}
   * rows per chunk.
   */
  private static final class ExtendMarker implements PhysicalOperator {

    private final int id;
    private final PhysicalOperator child;

    ExtendMarker(int id, PhysicalOperator child) {
      this.id = id;
      this.child = child;
    }

    @Override
    public int id() {
      return id;
    }

    @Override
    public PhysicalOperatorType type() {
      return PhysicalOperatorType.SCAN_REL_TABLE;
    }

    @Override
    public List<PhysicalOperator> children() {
      return List.of(child);
    }

    @Override
    public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState input) {
      return new StreamingState(id, worker) {
        @Override
        public boolean next() {
          return input.getNextTuple();
        }
      };
    }

    @Override
    public String describe() {
      return "extend marker";
    }
  }
}
