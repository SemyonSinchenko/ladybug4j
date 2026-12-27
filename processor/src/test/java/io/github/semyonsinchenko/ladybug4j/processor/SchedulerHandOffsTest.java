package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.LogicalTypeFrame;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.processor.join.MaskBindings;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultHandOff;
import io.github.semyonsinchenko.ladybug4j.processor.scan.DummyScan;
import io.github.semyonsinchenko.ladybug4j.processor.scan.NodeScanMorsels;
import io.github.semyonsinchenko.ladybug4j.storage.SemiMask;
import io.github.semyonsinchenko.ladybug4j.storage.TestSemiMasks;
import io.github.semyonsinchenko.ladybug4j.storage.model.ColumnPredicateSet;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexDescriptor;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanRowFilter;
import io.github.semyonsinchenko.ladybug4j.storage.spi.IndexProbeContext;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeOffsetMask;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeTableScan;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeTableSource;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ProviderMemory;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ReadSnapshot;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A one-worker dependency pipeline runs on its coordinator with the results, first error,
 * cancellation, deadline, interrupt, and cleanup of a scheduler job; worker counts follow the
 * source's exact work. The spin before park lost its gate and was removed.
 */
@Timeout(60)
class SchedulerHandOffsTest {

  private final MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());

  /** A pass-through operator that records the thread of every worker instance it creates. */
  private static final class ThreadProbe implements PhysicalOperator {
    final int id;
    final PhysicalOperator child;
    final Set<Thread> threads = ConcurrentHashMap.newKeySet();
    final CountDownLatch started = new CountDownLatch(1);

    ThreadProbe(int id, PhysicalOperator child) {
      this.id = id;
      this.child = child;
    }

    @Override
    public int id() {
      return id;
    }

    @Override
    public PhysicalOperatorType type() {
      return PhysicalOperatorType.FILTER;
    }

    @Override
    public List<PhysicalOperator> children() {
      return List.of(child);
    }

    @Override
    public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState input) {
      threads.add(Thread.currentThread());
      return new OperatorLocalState() {
        @Override
        public boolean getNextTuple() {
          started.countDown();
          return input.getNextTuple();
        }

        @Override
        public void close() {}
      };
    }

    @Override
    public String describe() {
      return "thread probe";
    }
  }

  /** A source of {@code batches} batches of 64 rows that reports {@code work} rows of work. */
  private static TestPlans.NumberSource source(int batches, long pauseNanos, long work) {
    TestPlans.NumberSource source =
        new TestPlans.NumberSource(0, batches, 64, SelectionForm.ALL, 0, 1, pauseNanos, null);
    source.reportedWork = work;
    return source;
  }

  /** Runs every pipeline of {@code plan} like {@link QueryProcessor} on the calling thread. */
  private static void runAll(PhysicalPlan plan, ExecutionContext context, TaskScheduler scheduler) {
    context.start(plan, null);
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
  }

  private static void assertBalanced(MemoryGovernor governor) {
    assertEquals(0, governor.outstandingBytes(), "native bytes back at the baseline");
    MemoryMetrics.Snapshot snapshot = governor.metrics().snapshot();
    assertEquals(0, snapshot.ownersOutstanding(), "owners released");
    assertEquals(0, snapshot.leasesOutstanding(), "leases released");
  }

  /** Counts the tuples of a source, probe, and counting-sink plan; returns the probe's threads. */
  private Set<Thread> countOnce(ExecutionOptions options, long work, long[] tuples) {
    TestPlans.NumberSource source = source(40, 0, work);
    ThreadProbe probe = new ThreadProbe(1, source);
    TestPlans.CountingSink sink = new TestPlans.CountingSink(2, probe, new int[] {0}, false, null);
    PhysicalPlan plan = TestPlans.plan(TestPlans.descriptor(1), source, probe, sink);
    try (TaskScheduler scheduler = TaskScheduler.create(options.maxThreads());
        MemoryScope scope = MemoryScope.create("hand-offs", ScopeRole.QUERY)) {
      ExecutionContext context = TestPlans.context(governor, scope, options);
      runAll(plan, context, scheduler);
      tuples[0] = ((TestPlans.CountingSink.Shared) context.sharedStates()[2]).tuples.get();
      assertEquals(0, scheduler.queuedJobs());
    }
    assertBalanced(governor);
    return probe.threads;
  }

  // ---- Caller-runs ----

  @Test
  void aOneWorkerDependencyPipelineRunsOnItsCoordinatorWithTheSameResult() {
    long[] inline = new long[1];
    // Two rows of work under the default rows per worker: one worker, on this thread.
    Set<Thread> threads = countOnce(ExecutionOptions.withThreads(4), 2, inline);
    assertEquals(Set.of(Thread.currentThread()), threads, "the worker ran on the coordinator");
    long[] submitted = new long[1];
    Set<Thread> workers =
        countOnce(ExecutionOptions.withThreads(4).withRowsPerWorker(1), 2, submitted);
    assertEquals(2, workers.size(), "one row per worker: two scheduler jobs");
    assertFalse(workers.contains(Thread.currentThread()));
    assertEquals(40L * 64, inline[0]);
    assertEquals(submitted[0], inline[0], "the inline run counts what the jobs count");
  }

  @Test
  void aCoordinatorOnASchedulerThreadStillSubmitsItsOneWorker() throws Exception {
    TestPlans.NumberSource source = source(10, 0, 1);
    ThreadProbe probe = new ThreadProbe(1, source);
    TestPlans.CountingSink sink = new TestPlans.CountingSink(2, probe, new int[] {0}, false, null);
    PhysicalPlan plan = TestPlans.plan(TestPlans.descriptor(1), source, probe, sink);
    ExecutionOptions options = ExecutionOptions.withThreads(2);
    try (TaskScheduler scheduler = TaskScheduler.create(2);
        MemoryScope scope = MemoryScope.create("nested-coordinator", ScopeRole.QUERY)) {
      ExecutionContext context = TestPlans.context(governor, scope, options);
      Future<Thread> coordinator =
          scheduler.submit(
              () -> {
                runAll(plan, context, scheduler);
                return Thread.currentThread();
              });
      Thread thread = coordinator.get(20, TimeUnit.SECONDS);
      assertTrue(scheduler.isWorkerThread(thread));
      assertEquals(1, probe.threads.size());
      assertNotEquals(thread, probe.threads.iterator().next(), "the worker ran as its own job");
    }
    assertBalanced(governor);
  }

  @Test
  void aFirstErrorOfAnInlineRunIsTheExecutionError() {
    TestPlans.NumberSource source = source(10, 0, 1);
    TestPlans.ScriptedOperator failing =
        TestPlans.ScriptedOperator.staggeredAfterFailure(1, source, 0, 0, 1);
    TestPlans.CountingSink sink =
        new TestPlans.CountingSink(2, failing, new int[] {0}, false, null);
    PhysicalPlan plan = TestPlans.plan(TestPlans.descriptor(1), source, failing, sink);
    try (TaskScheduler scheduler = TaskScheduler.create(4);
        MemoryScope scope = MemoryScope.create("inline-failure", ScopeRole.QUERY)) {
      ExecutionContext context =
          TestPlans.context(governor, scope, ExecutionOptions.withThreads(4));
      QueryExecutionException failure =
          assertThrows(QueryExecutionException.class, () -> runAll(plan, context, scheduler));
      assertEquals(QueryExecutionException.FAILED, failure.diagnosticId());
      assertEquals(1, failure.operatorId());
      assertEquals(0, failure.pipelineId());
    }
    assertBalanced(governor);
  }

  @Test
  void aCancellationDuringAnInlineRunStopsBetweenBatchesAndReleasesEverything() throws Exception {
    TestPlans.NumberSource source = source(1_000_000, 200_000, 1);
    ThreadProbe probe = new ThreadProbe(1, source);
    TestPlans.CountingSink sink = new TestPlans.CountingSink(2, probe, new int[] {0}, false, null);
    PhysicalPlan plan = TestPlans.plan(TestPlans.descriptor(1), source, probe, sink);
    ExecutionOptions options =
        new ExecutionOptions(4, Duration.ofMinutes(1), Duration.ofSeconds(5));
    try (TaskScheduler scheduler = TaskScheduler.create(4)) {
      MemoryScope scope = MemoryScope.create("inline-cancel", ScopeRole.QUERY);
      ExecutionContext context = TestPlans.context(governor, scope, options);
      CompletableFuture<Throwable> outcome = new CompletableFuture<>();
      Thread coordinator =
          new Thread(
              () -> {
                try {
                  runAll(plan, context, scheduler);
                  outcome.complete(null);
                } catch (RuntimeException failure) {
                  outcome.complete(failure);
                }
              });
      coordinator.start();
      assertTrue(probe.started.await(10, TimeUnit.SECONDS));
      context.cancel();
      Throwable failure = outcome.get(20, TimeUnit.SECONDS);
      QueryExecutionException cancelled = assertInstanceOf(QueryExecutionException.class, failure);
      assertEquals(QueryExecutionException.CANCELLED, cancelled.diagnosticId());
      assertEquals(Set.of(coordinator), probe.threads, "the run was inline");
      coordinator.join(10_000);
      scope.close();
    }
    assertBalanced(governor);
  }

  @Test
  void theQueryDeadlineStopsAnInlineRun() {
    TestPlans.NumberSource source = source(1_000_000, 200_000, 1);
    TestPlans.CountingSink sink = new TestPlans.CountingSink(1, source, new int[] {0}, false, null);
    PhysicalPlan plan = TestPlans.plan(TestPlans.descriptor(1), source, sink);
    ExecutionOptions options =
        new ExecutionOptions(4, Duration.ofMillis(200), Duration.ofSeconds(5));
    try (TaskScheduler scheduler = TaskScheduler.create(4)) {
      MemoryScope scope = MemoryScope.create("inline-deadline", ScopeRole.QUERY);
      long start = System.nanoTime();
      ExecutionTimeoutException timeout =
          assertThrows(
              ExecutionTimeoutException.class,
              () -> runAll(plan, TestPlans.context(governor, scope, options), scheduler));
      assertEquals(ExecutionTimeoutException.TIMED_OUT, timeout.diagnosticId());
      assertTrue(timeout.getMessage().contains("query deadline"), timeout.getMessage());
      assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(5), "stopped near the end");
      scope.close();
    }
    assertBalanced(governor);
  }

  @Test
  void anInterruptOfAnInlineCoordinatorCancelsAndIsRestored() throws Exception {
    TestPlans.NumberSource source = source(1_000_000, 200_000, 1);
    ThreadProbe probe = new ThreadProbe(1, source);
    TestPlans.CountingSink sink = new TestPlans.CountingSink(2, probe, new int[] {0}, false, null);
    PhysicalPlan plan = TestPlans.plan(TestPlans.descriptor(1), source, probe, sink);
    ExecutionOptions options =
        new ExecutionOptions(4, Duration.ofMinutes(1), Duration.ofSeconds(5));
    try (TaskScheduler scheduler = TaskScheduler.create(4)) {
      MemoryScope scope = MemoryScope.create("inline-interrupt", ScopeRole.QUERY);
      CompletableFuture<Object[]> outcome = new CompletableFuture<>();
      Thread coordinator =
          new Thread(
              () -> {
                RuntimeException failure = null;
                try {
                  runAll(plan, TestPlans.context(governor, scope, options), scheduler);
                } catch (RuntimeException executionFailure) {
                  failure = executionFailure;
                }
                outcome.complete(new Object[] {failure, Thread.currentThread().isInterrupted()});
              });
      coordinator.start();
      assertTrue(probe.started.await(10, TimeUnit.SECONDS));
      coordinator.interrupt();
      Object[] result = outcome.get(20, TimeUnit.SECONDS);
      QueryExecutionException cancelled =
          assertInstanceOf(QueryExecutionException.class, result[0]);
      assertEquals(QueryExecutionException.CANCELLED, cancelled.diagnosticId());
      assertTrue((boolean) result[1], "the interrupt is restored when the task returns");
      coordinator.join(10_000);
      scope.close();
    }
    assertBalanced(governor);
  }

  // ---- Worker count from the source's exact work ----

  private static Pipeline pipelineOf(PhysicalOperator source) {
    return new Pipeline(0, List.of(source), List.of(), TestPlans.descriptor(1), List.of());
  }

  @Test
  void theWorkerCountFollowsTheExactWork() {
    Pipeline pipeline = pipelineOf(source(1, 0, -1));
    ExecutionOptions four = ExecutionOptions.withThreads(4).withRowsPerWorker(4);
    assertEquals(4, pipeline.workerCount(four, -1), "a count-less source keeps the threads");
    assertEquals(1, pipeline.workerCount(four, 0), "at least one worker");
    assertEquals(1, pipeline.workerCount(four, 3), "small: fewer rows than one worker's");
    assertEquals(1, pipeline.workerCount(four, 4));
    assertEquals(2, pipeline.workerCount(four, 5));
    assertEquals(4, pipeline.workerCount(four, 1_000), "large: capped by the threads");
    assertEquals(4, pipeline.workerCount(four, Long.MAX_VALUE), "no overflow");
    assertEquals(1, pipeline.workerCount(four.withSingleWorkerPipelines(true), 1_000));
    PhysicalOperator single = new DummyScan(0, 0, true);
    assertEquals(1, pipelineOf(single).workerCount(four, 1_000), "the source's parallelism caps");
  }

  /** A node table of {@code rows} visible rows; only the morsel planner's reads are answered. */
  private record SizedTable(long rows) implements NodeTableSource {
    @Override
    public int numNodeGroups() {
      return (int) ((rows + NativeFormat.NODE_GROUP_SIZE - 1) / NativeFormat.NODE_GROUP_SIZE);
    }

    @Override
    public long numRowsInNodeGroup(int groupIndex) {
      return Math.min(
          NativeFormat.NODE_GROUP_SIZE, rows - groupIndex * NativeFormat.NODE_GROUP_SIZE);
    }

    @Override
    public String tableName() {
      return "sized";
    }

    @Override
    public long tableId() {
      return 0;
    }

    @Override
    public int columnCount() {
      throw new UnsupportedOperationException();
    }

    @Override
    public String columnName(int columnId) {
      throw new UnsupportedOperationException();
    }

    @Override
    public LogicalTypeFrame columnType(int columnId) {
      throw new UnsupportedOperationException();
    }

    @Override
    public List<VectorLayout> scanVectorLayouts(int[] columnIds) {
      throw new UnsupportedOperationException();
    }

    @Override
    public long cardinality() {
      return rows;
    }

    @Override
    public boolean isVisible(long offset) {
      return offset < rows;
    }

    @Override
    public int primaryKeyColumnId() {
      throw new UnsupportedOperationException();
    }

    @Override
    public IndexDescriptor indexDescriptor(String name) {
      throw new UnsupportedOperationException();
    }

    @Override
    public IndexProbeContext newIndexReadContext(ProviderMemory memory) {
      throw new UnsupportedOperationException();
    }

    @Override
    public long lookupPrimaryKey(ValueVector keys, int position, IndexProbeContext context) {
      throw new UnsupportedOperationException();
    }

    @Override
    public NodeTableScan scan(
        ReadSnapshot snapshot,
        List<Integer> columnIds,
        Map<Integer, ColumnPredicateSet> predicates,
        NodeOffsetMask semiMask,
        ScanRowFilter rowFilter,
        ProviderMemory memory) {
      throw new UnsupportedOperationException();
    }
  }

  /**
   * Both morsel regimes: a small table split into 2048-row morsels and a table of eight node groups
   * with one morsel each get the workers their rows need, not their morsel count's.
   */
  @Test
  void aNodeScanRunsTheWorkersItsRowsNeedInBothMorselRegimes() {
    ExecutionOptions options = ExecutionOptions.withThreads(4);
    int perWorker = options.rowsPerWorker();
    Pipeline pipeline = pipelineOf(source(1, 0, -1));
    NodeScanMorsels small = NodeScanMorsels.plan(List.of(new SizedTable(perWorker - 1)), 4, false);
    assertEquals(perWorker - 1, small.rows());
    assertEquals(1, pipeline.workerCount(options, small.rows()), "fewer rows than one worker's");
    NodeScanMorsels two = NodeScanMorsels.plan(List.of(new SizedTable(2L * perWorker)), 4, false);
    assertTrue(two.morselCount() > 2, two.morselCount() + " morsels");
    assertEquals(2, pipeline.workerCount(options, two.rows()));
    NodeScanMorsels large =
        NodeScanMorsels.plan(List.of(new SizedTable(8L * NativeFormat.NODE_GROUP_SIZE)), 4, false);
    assertEquals(8, large.morselCount(), "one morsel per node group");
    assertEquals(8L * NativeFormat.NODE_GROUP_SIZE, large.rows());
    assertEquals(4, pipeline.workerCount(options, large.rows()), "every thread");
  }

  /**
   * A range split for more workers than ranges: a 1,343-row table at eight workers and slices of at
   * least 64 rows becomes 20 slices of its one range, covering its rows once; a table with as many
   * ranges as workers, or a range too small for two slices, stays whole.
   */
  @Test
  void aSmallNodeScanSplitsItsRangeIntoSlices() {
    NodeScanMorsels small = NodeScanMorsels.plan(List.of(new SizedTable(1343)), 8, false);
    assertEquals(1, small.morselCount());
    small.split(8, 64);
    assertEquals(20, small.morselCount(), "min(8 * 4, 1343 / 64) slices");
    assertEquals(1343, small.rows(), "the range counts once");
    for (int m = 0; m < small.morselCount(); m++) {
      assertEquals(0, small.start(m));
      assertEquals(1343, small.end(m));
      assertEquals(m, small.slice(m));
      assertEquals(20, small.sliceCount(m));
    }
    NodeScanMorsels many =
        NodeScanMorsels.plan(List.of(new SizedTable(8L * NativeFormat.NODE_GROUP_SIZE)), 8, false);
    many.split(8, 64);
    assertEquals(8, many.morselCount(), "as many ranges as workers");
    assertEquals(1, many.sliceCount(0));
    NodeScanMorsels tiny = NodeScanMorsels.plan(List.of(new SizedTable(100)), 8, false);
    tiny.split(8, 64);
    assertEquals(1, tiny.morselCount(), "too small for two slices");
    Pipeline pipeline = pipelineOf(source(1, 0, -1));
    assertEquals(
        1, pipeline.workerCount(ExecutionOptions.withThreads(8), 1343), "a scan alone: one worker");
  }

  /**
   * Under a semi mask, a range is sliced by its masked offsets, the only rows its slices emit,
   * while its exact work stays its rows: the scan walks the whole range, skipping the unmasked
   * pages.
   */
  @Test
  void aSemiMaskedRangeSlicesByItsMaskedOffsetsAndCountsItsRows() {
    SemiMask sparse = TestSemiMasks.create(1342);
    for (int offset = 0; offset < 100; offset++) {
      sparse.mask(offset * 13L);
    }
    sparse.enable();
    NodeScanMorsels few = NodeScanMorsels.plan(List.of(new SizedTable(1343)), 8, false);
    few.bindMasks(MaskBindings.borrowing(sparse));
    assertEquals(1343, few.rows(), "the range's rows, not its 100 masked offsets");
    few.split(8, 64);
    assertEquals(1, few.morselCount(), "100 masked offsets: too few for two slices of 64");
    SemiMask dense = TestSemiMasks.create(1342);
    dense.maskRange(0, 640);
    dense.enable();
    NodeScanMorsels many = NodeScanMorsels.plan(List.of(new SizedTable(1343)), 8, false);
    many.bindMasks(MaskBindings.borrowing(dense));
    many.split(8, 64);
    assertEquals(10, many.morselCount(), "640 masked offsets: slices of at least 64");
    assertEquals(1343, many.rows());
  }

  /**
   * With every table split, a table of eight node groups at four threads gets the 32 morsels of
   * eight per thread, each a quarter of a node group, covering the same rows; a small table is
   * split as without the setting.
   */
  @Test
  void splittingEveryNodeTableAimsAtEightMorselsPerThread() {
    long groupRows = NativeFormat.NODE_GROUP_SIZE;
    NodeScanMorsels large = NodeScanMorsels.plan(List.of(new SizedTable(8L * groupRows)), 4, true);
    assertEquals(32, large.morselCount());
    assertEquals(8L * groupRows, large.rows());
    NodeScanMorsels odd =
        NodeScanMorsels.plan(List.of(new SizedTable(8L * groupRows + 5000)), 4, true);
    assertEquals(8L * groupRows + 5000, odd.rows());
    int smallRows = 100_000;
    assertEquals(
        NodeScanMorsels.plan(List.of(new SizedTable(smallRows)), 4, false).morselCount(),
        NodeScanMorsels.plan(List.of(new SizedTable(smallRows)), 4, true).morselCount());
  }

  /**
   * A table of eight node groups whose enabled semi mask marks fewer offsets than one worker's rows
   * keeps one morsel per node group at four and eight threads with every table split; a mask of at
   * least that many offsets, a mask not enabled, and no mask split it as before. A table with fewer
   * node groups than threads is split whatever its mask marks.
   */
  @Test
  void aFewOffsetsSemiMaskKeepsTheSplitOfEveryTableOff() {
    long groupRows = NativeFormat.NODE_GROUP_SIZE;
    long tableRows = 8L * groupRows;
    int perWorker = ExecutionOptions.withThreads(4).rowsPerWorker();
    SemiMask few = TestSemiMasks.create(tableRows - 1);
    for (long offset = 0; offset < perWorker - 1; offset++) {
      few.mask(offset * 61L % tableRows);
    }
    few.enable();
    assertTrue(few.getNumMaskedNodes() < perWorker, few.getNumMaskedNodes() + " masked");
    SemiMask enough = TestSemiMasks.create(tableRows - 1);
    enough.maskRange(0, perWorker);
    enough.enable();
    SemiMask disabled = TestSemiMasks.create(tableRows - 1);
    disabled.mask(5);
    for (int threads : new int[] {4, 8}) {
      NodeScanMorsels whole =
          NodeScanMorsels.plan(
              List.of(new SizedTable(tableRows)),
              threads,
              true,
              MaskBindings.borrowing(few),
              perWorker);
      assertEquals(8, whole.morselCount(), threads + " threads: one morsel per node group");
      assertEquals(tableRows, whole.rows());
      assertEquals(
          threads * NodeScanMorsels.MORSELS_PER_THREAD_TARGET,
          NodeScanMorsels.plan(
                  List.of(new SizedTable(tableRows)),
                  threads,
                  true,
                  MaskBindings.borrowing(enough),
                  perWorker)
              .morselCount(),
          threads + " threads: a mask of one worker's rows is split");
      assertEquals(
          threads * NodeScanMorsels.MORSELS_PER_THREAD_TARGET,
          NodeScanMorsels.plan(
                  List.of(new SizedTable(tableRows)),
                  threads,
                  true,
                  MaskBindings.borrowing(disabled),
                  perWorker)
              .morselCount(),
          threads + " threads: a mask not enabled is no mask");
      assertEquals(
          threads * NodeScanMorsels.MORSELS_PER_THREAD_TARGET,
          NodeScanMorsels.plan(List.of(new SizedTable(tableRows)), threads, true).morselCount(),
          threads + " threads: no mask");
    }
    SemiMask fewOfTwo = TestSemiMasks.create(2L * groupRows - 1);
    fewOfTwo.mask(7);
    fewOfTwo.enable();
    assertTrue(
        NodeScanMorsels.plan(
                    List.of(new SizedTable(2L * groupRows)),
                    8,
                    true,
                    MaskBindings.borrowing(fewOfTwo),
                    perWorker)
                .morselCount()
            > 2,
        "two node groups at eight threads: split as without the setting");
    for (SemiMask mask : new SemiMask[] {few, enough, disabled, fewOfTwo}) {
      mask.close();
    }
  }

  /**
   * One thread keeps one morsel per node group with or without splitting every table: a table of
   * one partial node group stays one morsel, where four threads split it.
   */
  @Test
  void oneThreadDoesNotSplitNodeGroups() {
    int rows = 100_000;
    for (boolean splitEveryTable : new boolean[] {false, true}) {
      NodeScanMorsels morsels =
          NodeScanMorsels.plan(List.of(new SizedTable(rows)), 1, splitEveryTable);
      assertEquals(1, morsels.morselCount(), "split every table: " + splitEveryTable);
      assertEquals(rows, morsels.rows());
    }
    assertTrue(NodeScanMorsels.plan(List.of(new SizedTable(rows)), 4, true).morselCount() > 1);
  }

  @Test
  void aCountedRootRunsFewerWorkersAndAHandOffOfTheirSize() {
    ResultHandOff<Object> handOff = new ResultHandOff<>(4);
    assertEquals(8, handOff.capacity());
    handOff.workersStarting(4);
    handOff.fewerWorkers(3);
    assertEquals(2, handOff.capacity(), "two slots per started worker, at least two");
    assertThrows(IllegalStateException.class, () -> handOff.fewerWorkers(1));
  }
}
