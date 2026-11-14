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
import io.github.semyonsinchenko.ladybug4j.storage.ColumnPredicateSet;
import io.github.semyonsinchenko.ladybug4j.storage.IndexDescriptor;
import io.github.semyonsinchenko.ladybug4j.storage.IndexReadContext;
import io.github.semyonsinchenko.ladybug4j.storage.NodeTableScan;
import io.github.semyonsinchenko.ladybug4j.storage.NodeTableSource;
import io.github.semyonsinchenko.ladybug4j.storage.ReadSnapshot;
import io.github.semyonsinchenko.ladybug4j.storage.SemiMask;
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
 * Change 124.13: a one-worker dependency pipeline runs on its coordinator (design D1) with the
 * results, first error, cancellation, deadline, interrupt, and cleanup of a scheduler job; worker
 * counts follow the source's exact morsel count (D2). The spin before park (D3) lost its gate and
 * was removed.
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

  /** A source of {@code batches} batches of 64 rows that reports {@code morsels} morsels. */
  private static TestPlans.NumberSource source(int batches, long pauseNanos, int morsels) {
    TestPlans.NumberSource source =
        new TestPlans.NumberSource(0, batches, 64, SelectionForm.ALL, 0, 1, pauseNanos, null);
    source.reportedMorsels = morsels;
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
  private Set<Thread> countOnce(ExecutionOptions options, int morsels, long[] tuples) {
    TestPlans.NumberSource source = source(40, 0, morsels);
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

  // ---- D1: caller-runs ----

  @Test
  void aOneWorkerDependencyPipelineRunsOnItsCoordinatorWithTheSameResult() {
    long[] inline = new long[1];
    // Two morsels under the default minimum of four per worker: one worker, on this thread.
    Set<Thread> threads = countOnce(ExecutionOptions.withThreads(4), 2, inline);
    assertEquals(Set.of(Thread.currentThread()), threads, "the worker ran on the coordinator");
    long[] submitted = new long[1];
    Set<Thread> workers =
        countOnce(ExecutionOptions.withThreads(4).withMinMorselsPerWorker(1), 2, submitted);
    assertEquals(2, workers.size(), "one morsel per worker: two scheduler jobs");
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

  // ---- D2: worker count from the exact morsel count ----

  private static Pipeline pipelineOf(PhysicalOperator source) {
    return new Pipeline(0, List.of(source), List.of(), TestPlans.descriptor(1), List.of());
  }

  @Test
  void theWorkerCountFollowsTheExactMorselCount() {
    Pipeline pipeline = pipelineOf(source(1, 0, -1));
    ExecutionOptions four = ExecutionOptions.withThreads(4).withMinMorselsPerWorker(4);
    assertEquals(4, pipeline.workerCount(four, -1), "a count-less source keeps the threads");
    assertEquals(1, pipeline.workerCount(four, 0), "at least one worker");
    assertEquals(1, pipeline.workerCount(four, 3), "small: fewer morsels than the minimum");
    assertEquals(1, pipeline.workerCount(four, 4));
    assertEquals(2, pipeline.workerCount(four, 5));
    assertEquals(4, pipeline.workerCount(four, 1_000), "large: capped by the threads");
    assertEquals(4, pipeline.workerCount(four, Integer.MAX_VALUE), "no overflow");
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
    public IndexReadContext newIndexReadContext(MemoryGovernor governor) {
      throw new UnsupportedOperationException();
    }

    @Override
    public long lookupPrimaryKey(ValueVector keys, int position, IndexReadContext context) {
      throw new UnsupportedOperationException();
    }

    @Override
    public NodeTableScan scan(
        ReadSnapshot snapshot,
        List<Integer> columnIds,
        Map<Integer, ColumnPredicateSet> predicates,
        SemiMask semiMask,
        MemoryGovernor governor,
        MemoryScope scope) {
      throw new UnsupportedOperationException();
    }
  }

  @Test
  void aNodeScanOfFewerThanTheMinimumMorselsRunsOneWorker() {
    ExecutionOptions options = ExecutionOptions.withThreads(4);
    int minimum = options.minMorselsPerWorker();
    Pipeline pipeline = pipelineOf(source(1, 0, -1));
    // A small table is split into 2048-row morsels: fewer than the minimum gives one worker.
    long smallRows = (long) (minimum - 1) * NodeScanMorsels.ALIGNMENT;
    int small = NodeScanMorsels.plan(List.of(new SizedTable(smallRows)), 4).morselCount();
    assertTrue(small < minimum, small + " morsels");
    assertEquals(1, pipeline.workerCount(options, small));
    // A table of eight node groups has eight morsels: two workers per four, capped at four.
    int large =
        NodeScanMorsels.plan(List.of(new SizedTable(8L * NativeFormat.NODE_GROUP_SIZE)), 4)
            .morselCount();
    assertEquals(8, large);
    assertEquals(Math.min(4, (8 + minimum - 1) / minimum), pipeline.workerCount(options, large));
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
