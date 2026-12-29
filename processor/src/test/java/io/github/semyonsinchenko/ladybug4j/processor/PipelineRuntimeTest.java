package io.github.semyonsinchenko.ladybug4j.processor;

import static io.github.semyonsinchenko.ladybug4j.processor.TestPlans.call;
import static io.github.semyonsinchenko.ladybug4j.processor.TestPlans.literal;
import static io.github.semyonsinchenko.ladybug4j.processor.TestPlans.ref;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.processor.accumulate.FactorizedTable;
import io.github.semyonsinchenko.ladybug4j.processor.accumulate.FactorizedTableScan;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultCollector;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The processor runtime over test-only operators: finalize-once and dependency order, first-error
 * propagation, cancellation, the join timeout, and balances on every path (5.3), the result
 * collector's expansion, multiplicity, and ordering (5.1), the streaming operators' in-place
 * selection edits (4.3, 4.4), and steady-state allocation budgets (4.3, 4.4).
 */
class PipelineRuntimeTest {

  private final MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());

  /** Runs every pipeline like {@link QueryProcessor}, for plans rooted at a test sink. */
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

  private ExecutionContext run(PhysicalPlan plan, int threads) {
    ExecutionOptions options = ExecutionOptions.withThreads(threads);
    try (TaskScheduler scheduler = TaskScheduler.create(threads);
        MemoryScope scope = MemoryScope.create("test-query", ScopeRole.QUERY)) {
      ExecutionContext context = TestPlans.context(governor, scope, options);
      runAll(plan, context, scheduler);
      return context;
    }
  }

  private List<List<Object>> collect(PhysicalPlan plan, ExecutionOptions options) {
    try (TaskScheduler scheduler = TaskScheduler.create(options.maxThreads())) {
      MemoryScope scope = MemoryScope.create("test-query", ScopeRole.QUERY);
      ResultBatches.Drained table;
      try {
        table = ResultBatches.execute(scheduler, plan, TestPlans.context(governor, scope, options));
      } finally {
        scope.close();
      }
      try (table) {
        List<List<Object>> rows = new ArrayList<>();
        for (long row = 0; row < table.rowCount(); row++) {
          List<Object> values = new ArrayList<>();
          for (int column = 0; column < table.columnCount(); column++) {
            values.add(
                table.isNull(row, column)
                    ? null
                    : table.columnType(column) == LogicalTypeId.BOOL
                        ? (Object) table.getBoolean(row, column)
                        : (Object) table.getLong(row, column));
          }
          rows.add(values);
        }
        return rows;
      }
    }
  }

  private static ResultCollector collector(
      int id,
      PhysicalOperator child,
      List<DataPos> payloads,
      int[] expand,
      ResultSetDescriptor descriptor) {
    List<String> names = new ArrayList<>();
    List<LogicalTypeId> types = new ArrayList<>();
    for (int i = 0; i < payloads.size(); i++) {
      names.add("c" + i);
      types.add(LogicalTypeId.INT64);
    }
    return new ResultCollector(id, child, true, names, types, payloads, expand, descriptor);
  }

  // ---------------------------------------------------------------------------------------------
  // Finalize and dependencies.

  @Test
  void finalizeRunsExactlyOnceAfterEveryCombine() {
    TestPlans.Events events = new TestPlans.Events();
    TestPlans.NumberSource source =
        new TestPlans.NumberSource(0, 40, 64, SelectionForm.ALL, 0, 1, 0, null);
    TestPlans.CountingSink sink =
        new TestPlans.CountingSink(1, source, new int[] {0}, false, events);
    ExecutionContext context = run(TestPlans.plan(TestPlans.descriptor(1), source, sink), 4);
    TestPlans.CountingSink.Shared shared =
        (TestPlans.CountingSink.Shared) context.sharedStates()[1];
    assertEquals(1, shared.finalizes.get());
    assertEquals(40L * 64, shared.tuples.get());
    assertEquals(5, events.log.size(), events.log.toString());
    assertEquals("finalize", events.log.getLast());
    for (String event : events.log.subList(0, 4)) {
      assertTrue(event.startsWith("combine:"), events.log.toString());
    }
  }

  @Test
  void aDependentPipelineStartsOnlyAfterItsDependencyWasFinalized() {
    TestPlans.Events events = new TestPlans.Events();
    TestPlans.NumberSource source =
        new TestPlans.NumberSource(0, 30, 100, SelectionForm.ALL, 0, 1, 0, events);
    ResultSetDescriptor childDescriptor = TestPlans.descriptor(1);
    ResultCollector accumulate =
        new ResultCollector(
            1,
            source,
            false,
            List.of("v"),
            List.of(LogicalTypeId.INT64),
            List.of(new DataPos(0, 0)),
            new int[] {0},
            childDescriptor);
    FactorizedTableScan scan = new FactorizedTableScan(2, accumulate, 0, new int[] {0});
    TestPlans.CountingSink sink = new TestPlans.CountingSink(3, scan, new int[] {0}, true, events);
    Pipeline child =
        new Pipeline(0, List.of(source, accumulate), List.of(), childDescriptor, List.of());
    Pipeline parent =
        new Pipeline(1, List.of(scan, sink), List.of(child), TestPlans.descriptor(1), List.of());
    PhysicalPlan plan =
        new PhysicalPlan(
            sink, List.of(child, parent), List.of(source, accumulate, scan, sink), List.of("v"));
    ExecutionContext context = run(plan, 4);
    TestPlans.CountingSink.Shared shared =
        (TestPlans.CountingSink.Shared) context.sharedStates()[3];
    assertEquals(3000, shared.tuples.get(), "the parent observes every accumulated row");
    List<Long> values = new ArrayList<>(shared.values);
    values.sort(null);
    for (int i = 0; i < 3000; i++) {
      assertEquals(i, values.get(i));
    }
    int finalize = events.log.indexOf("finalize:0");
    assertTrue(finalize >= 0, events.log.toString());
    for (int i = 0; i < finalize; i++) {
      assertTrue(events.log.get(i).startsWith("start:"), events.log.toString());
    }
    assertEquals("finalize", events.log.getLast());
  }

  /**
   * An accumulate whose payloads lie in two unflat groups stores one tuple per input batch with
   * both groups' rows as lists, repeated for the multiplicity, and its scan emits each stored tuple
   * as one batch, so the parent sees every tuple of the input once: the cross product of both
   * groups times the multiplicity.
   */
  @Test
  void anAccumulateOverTwoUnflatGroupsReturnsEveryTupleOnce() {
    int batches = 6;
    int rows = 50;
    int second = 3;
    long multiplicity = 2;
    TestPlans.NumberSource source =
        new TestPlans.NumberSource(
            0, batches, rows, SelectionForm.ALL, second, multiplicity, 0, null);
    ResultSetDescriptor childDescriptor = TestPlans.descriptor(1, 1);
    FactorizedTable.Shape shape = new FactorizedTable.Shape(new int[0], new int[][] {{0}, {1}});
    ResultCollector accumulate = twoColumnAccumulate(source, childDescriptor, shape);
    FactorizedTableScan scan =
        new FactorizedTableScan(
            2,
            accumulate,
            new int[] {0, 1},
            new int[0],
            new int[] {0, 1},
            new int[] {0, 1},
            false,
            shape);
    TestPlans.CountingSink sink = new TestPlans.CountingSink(3, scan, new int[] {0, 1}, true, null);
    Pipeline child =
        new Pipeline(0, List.of(source, accumulate), List.of(), childDescriptor, List.of());
    Pipeline parent =
        new Pipeline(1, List.of(scan, sink), List.of(child), TestPlans.descriptor(1, 1), List.of());
    PhysicalPlan plan =
        new PhysicalPlan(
            sink,
            List.of(child, parent),
            List.of(source, accumulate, scan, sink),
            List.of("v", "w"));
    for (int threads : new int[] {1, 3}) {
      ExecutionContext context = run(plan, threads);
      TestPlans.CountingSink.Shared shared =
          (TestPlans.CountingSink.Shared) context.sharedStates()[3];
      assertEquals(batches * rows * second * multiplicity, shared.tuples.get(), threads + "");
      // A batch carries both lists factorized: each first-group value appears once per stored
      // tuple, which is repeated per multiplicity unit, never once per second-group row.
      List<Long> values = new ArrayList<>(shared.values);
      values.sort(null);
      assertEquals(batches * rows * multiplicity, values.size(), threads + "");
      for (int i = 0; i < values.size(); i++) {
        assertEquals(i / multiplicity, values.get(i), threads + " at " + i);
      }
      assertEquals(batches * multiplicity, shared.forms.size(), "one batch per stored tuple");
    }
  }

  /**
   * The one-row-per-batch scan of an empty accumulate yields its row of nulls with a one-row window
   * in every column, including the column of a single-state chunk, whose chunk the scan does not
   * reset.
   */
  @Test
  void theNullRowOfAnEmptyAccumulateCoversItsSingleStateColumn() {
    TestPlans.NumberSource source = TestPlans.NumberSource.of(0, 0, 1, SelectionForm.ALL);
    ResultSetDescriptor childDescriptor = TestPlans.descriptor(1, 1);
    FactorizedTable.Shape shape = new FactorizedTable.Shape(new int[] {1}, new int[][] {{0}});
    ResultCollector accumulate = twoColumnAccumulate(source, childDescriptor, shape);
    FactorizedTableScan scan =
        new FactorizedTableScan(
            2,
            accumulate,
            new int[] {0, 1},
            new int[] {1},
            new int[] {0},
            new int[] {0, 1},
            true,
            shape);
    WindowSink sink = new WindowSink(3, scan);
    ResultSetDescriptor parentDescriptor =
        new ResultSetDescriptor(
            List.of(
                new ResultSetDescriptor.ChunkDescriptor(
                    false, false, List.of("v"), List.of(LogicalTypeId.INT64), false),
                new ResultSetDescriptor.ChunkDescriptor(
                    true, true, List.of("w"), List.of(LogicalTypeId.INT64), false)));
    Pipeline child =
        new Pipeline(0, List.of(source, accumulate), List.of(), childDescriptor, List.of());
    Pipeline parent =
        new Pipeline(1, List.of(scan, sink), List.of(child), parentDescriptor, List.of());
    PhysicalPlan plan =
        new PhysicalPlan(
            sink,
            List.of(child, parent),
            List.of(source, accumulate, scan, sink),
            List.of("v", "w"));
    for (int threads : new int[] {1, 3}) {
      ExecutionContext context = run(plan, threads);
      List<String> windows = ((WindowSink.Shared) context.sharedStates()[3]).windows;
      assertEquals(List.of("v: 1 null, w: 1 null"), windows, threads + " workers");
    }
  }

  /**
   * Accumulate {@code 1} of {@code v} (chunk 0) and {@code w} (chunk 1) stored as {@code shape}.
   */
  private static ResultCollector twoColumnAccumulate(
      TestPlans.NumberSource source, ResultSetDescriptor descriptor, FactorizedTable.Shape shape) {
    return ResultCollector.accumulate(
        1,
        source,
        List.of("v", "w"),
        List.of(
            io.github.semyonsinchenko.ladybug4j.common.types.LogicalType.of(LogicalTypeId.INT64),
            io.github.semyonsinchenko.ladybug4j.common.types.LogicalType.of(LogicalTypeId.INT64)),
        List.of(new DataPos(0, 0), new DataPos(1, 0)),
        new int[] {0, 1},
        descriptor,
        new boolean[2],
        shape);
  }

  /** Records, per batch, the window size of slot 0 of chunks 0 and 1 and whether row 0 is null. */
  private static final class WindowSink implements PhysicalOperator {
    private final int id;
    private final PhysicalOperator child;

    WindowSink(int id, PhysicalOperator child) {
      this.id = id;
      this.child = child;
    }

    static final class Shared implements OperatorSharedState {
      final List<String> windows = java.util.Collections.synchronizedList(new ArrayList<>());
    }

    @Override
    public int id() {
      return id;
    }

    @Override
    public PhysicalOperatorType type() {
      return PhysicalOperatorType.RESULT_COLLECTOR;
    }

    @Override
    public List<PhysicalOperator> children() {
      return List.of(child);
    }

    @Override
    public boolean isSink() {
      return true;
    }

    @Override
    public OperatorSharedState createSharedState(ExecutionContext context) {
      return new Shared();
    }

    @Override
    public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState input) {
      Shared shared = (Shared) worker.execution().sharedState(id);
      return new Sink() {
        @Override
        public void execute() {
          while (input.getNextTuple()) {
            ValueVector v = worker.chunk(0).vector(0);
            ValueVector w = worker.chunk(1).vector(0);
            shared.windows.add(
                "v: "
                    + v.count()
                    + (v.count() > 0 && v.isNull(0) ? " null" : "")
                    + ", w: "
                    + w.count()
                    + (w.count() > 0 && w.isNull(0) ? " null" : ""));
          }
        }

        @Override
        public void combine() {}

        @Override
        public void close() {}
      };
    }

    @Override
    public String describe() {
      return "window sink";
    }
  }

  @Test
  @Timeout(30)
  void theSchedulerClosesWithABoundedJoin() throws Exception {
    TaskScheduler idle = TaskScheduler.create(2);
    assertTrue(idle.close(Duration.ofSeconds(5)));
    TaskScheduler stuck = TaskScheduler.create(1);
    CompletableFuture<Void> started = new CompletableFuture<>();
    stuck.submit(
        () -> {
          started.complete(null);
          long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
          while (System.nanoTime() < until) {
            try {
              Thread.sleep(5);
            } catch (InterruptedException ignored) {
              // Ignores the interrupt on purpose.
            }
          }
          return null;
        });
    started.get(5, TimeUnit.SECONDS);
    long start = System.nanoTime();
    assertTrue(!stuck.close(Duration.ofMillis(200)), "a stuck worker is reported, not waited for");
    assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(2));
    assertTrue(stuck.close(Duration.ofSeconds(10)));
  }

  // ---------------------------------------------------------------------------------------------
  // Failure, cancellation, timeout, and balances.

  private void assertBalanced(MemoryGovernor governor) {
    assertEquals(0, governor.outstandingBytes(), "native bytes back at the baseline");
    MemoryMetrics.Snapshot snapshot = governor.metrics().snapshot();
    assertEquals(0, snapshot.ownersOutstanding(), "owners released");
    assertEquals(0, snapshot.leasesOutstanding(), "leases released");
  }

  @Test
  @Timeout(60)
  void theFirstWorkerFailureIsTheExecutionErrorWithItsOperatorAndPipeline() {
    MemoryGovernor local = new MemoryGovernor(1L << 30, new MemoryMetrics());
    TestPlans.NumberSource source = TestPlans.NumberSource.of(0, 400, 256, SelectionForm.ALL);
    TestPlans.FailingOperator failing = new TestPlans.FailingOperator(1, source, 25);
    ResultSetDescriptor descriptor = TestPlans.descriptor(1);
    ResultCollector sink =
        collector(2, failing, List.of(new DataPos(0, 0)), new int[] {0}, descriptor);
    PhysicalPlan plan = TestPlans.plan(descriptor, source, failing, sink);
    try (TaskScheduler scheduler = TaskScheduler.create(4)) {
      MemoryScope scope = MemoryScope.create("failing-query", ScopeRole.QUERY);
      QueryExecutionException failure =
          assertThrows(
              QueryExecutionException.class,
              () ->
                  ResultBatches.execute(
                      scheduler,
                      plan,
                      TestPlans.context(local, scope, ExecutionOptions.withThreads(4))));
      scope.close();
      assertEquals(QueryExecutionException.FAILED, failure.diagnosticId());
      assertEquals(1, failure.operatorId());
      assertEquals(0, failure.pipelineId());
      assertInstanceOf(IllegalStateException.class, failure.getCause());
      assertTrue(failure.getCause().getMessage().contains("injected failure at batch 25"));
    }
    assertBalanced(local);
  }

  @Test
  @Timeout(60)
  void anExternalCancellationFailsWithTheStableDiagnostic() throws Exception {
    MemoryGovernor local = new MemoryGovernor(1L << 30, new MemoryMetrics());
    TestPlans.NumberSource source =
        new TestPlans.NumberSource(0, 1_000_000, 64, SelectionForm.ALL, 0, 1, 200_000, null);
    ResultSetDescriptor descriptor = TestPlans.descriptor(1);
    ResultCollector sink =
        collector(1, source, List.of(new DataPos(0, 0)), new int[] {0}, descriptor);
    PhysicalPlan plan = TestPlans.plan(descriptor, source, sink);
    ExecutionOptions options =
        new ExecutionOptions(4, Duration.ofMinutes(1), Duration.ofSeconds(5));
    try (TaskScheduler scheduler = TaskScheduler.create(4)) {
      MemoryScope scope = MemoryScope.create("cancelled-query", ScopeRole.QUERY);
      ExecutionContext context = TestPlans.context(local, scope, options);
      CompletableFuture<Throwable> outcome =
          CompletableFuture.supplyAsync(
              () -> {
                try {
                  ResultBatches.execute(scheduler, plan, context).close();
                  return null;
                } catch (RuntimeException failure) {
                  return failure;
                }
              });
      Thread.sleep(100);
      long cancelledAt = System.nanoTime();
      context.cancel();
      Throwable failure = outcome.get(20, TimeUnit.SECONDS);
      assertTrue(System.nanoTime() - cancelledAt < options.joinTimeout().toNanos());
      QueryExecutionException cancelled = assertInstanceOf(QueryExecutionException.class, failure);
      assertEquals(QueryExecutionException.CANCELLED, cancelled.diagnosticId());
      scope.close();
    }
    assertBalanced(local);
  }

  @Test
  @Timeout(60)
  void aWorkerIgnoringCancellationFailsWithTheTimeoutDiagnostic() throws Exception {
    MemoryGovernor local = new MemoryGovernor(1L << 30, new MemoryMetrics());
    TestPlans.NumberSource source = TestPlans.NumberSource.of(0, 100, 64, SelectionForm.ALL);
    TestPlans.BlockingOperator blocking = new TestPlans.BlockingOperator(1, source, 2_000);
    ResultSetDescriptor descriptor = TestPlans.descriptor(1);
    ResultCollector sink =
        collector(2, blocking, List.of(new DataPos(0, 0)), new int[] {0}, descriptor);
    PhysicalPlan plan = TestPlans.plan(descriptor, source, blocking, sink);
    ExecutionOptions options =
        new ExecutionOptions(2, Duration.ofMillis(300), Duration.ofMillis(300));
    try (TaskScheduler scheduler = TaskScheduler.create(2)) {
      MemoryScope scope = MemoryScope.create("stuck-query", ScopeRole.QUERY);
      long start = System.nanoTime();
      ExecutionTimeoutException timeout =
          assertThrows(
              ExecutionTimeoutException.class,
              () ->
                  ResultBatches.execute(scheduler, plan, TestPlans.context(local, scope, options)));
      assertTrue(
          System.nanoTime() - start < TimeUnit.MILLISECONDS.toNanos(1_500), "not waited for");
      assertEquals(ExecutionTimeoutException.TIMED_OUT, timeout.diagnosticId());
      assertTrue(timeout.getMessage().contains("pipeline 0"), timeout.getMessage());
      assertTrue(blocking.released.await(10, TimeUnit.SECONDS));
      // The stuck worker cleans up its own state once it observes the cancellation.
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (local.metrics().snapshot().ownersOutstanding() > 0 && System.nanoTime() < deadline) {
        Thread.sleep(10);
      }
      scope.close();
    }
    assertBalanced(local);
  }

  @Test
  @Timeout(60)
  void aCancelledExecutionWhoseWorkersMissTheJoinTimeoutFailsWithTheCancellation()
      throws Exception {
    MemoryGovernor local = new MemoryGovernor(1L << 30, new MemoryMetrics());
    TestPlans.NumberSource source = TestPlans.NumberSource.of(0, 100, 64, SelectionForm.ALL);
    TestPlans.BlockingOperator blocking = new TestPlans.BlockingOperator(1, source, 2_000);
    ResultSetDescriptor descriptor = TestPlans.descriptor(1);
    ResultCollector sink =
        collector(2, blocking, List.of(new DataPos(0, 0)), new int[] {0}, descriptor);
    PhysicalPlan plan = TestPlans.plan(descriptor, source, blocking, sink);
    ExecutionOptions options =
        new ExecutionOptions(2, Duration.ofMinutes(1), Duration.ofMillis(200));
    try (TaskScheduler scheduler = TaskScheduler.create(2);
        ExecutorService caller = Executors.newSingleThreadExecutor()) {
      MemoryScope scope = MemoryScope.create("cancelled-stuck-query", ScopeRole.QUERY);
      ExecutionContext context = TestPlans.context(local, scope, options);
      Future<?> run = caller.submit(() -> ResultBatches.execute(scheduler, plan, context));
      assertTrue(blocking.blocked.await(10, TimeUnit.SECONDS));
      context.cancel();
      ExecutionException failed =
          assertThrows(ExecutionException.class, () -> run.get(10, TimeUnit.SECONDS));
      QueryExecutionException cancelled =
          assertInstanceOf(QueryExecutionException.class, failed.getCause());
      assertEquals(QueryExecutionException.CANCELLED, cancelled.diagnosticId());
      assertEquals(1, cancelled.getSuppressed().length, "the join timeout is kept as suppressed");
      ExecutionTimeoutException timeout =
          assertInstanceOf(ExecutionTimeoutException.class, cancelled.getSuppressed()[0]);
      assertEquals(0, timeout.pipelineId());
      assertTrue(blocking.released.await(10, TimeUnit.SECONDS));
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (local.metrics().snapshot().ownersOutstanding() > 0 && System.nanoTime() < deadline) {
        Thread.sleep(10);
      }
      scope.close();
    }
    assertBalanced(local);
  }

  @Test
  @Timeout(60)
  void anAbandonedWorkerIsNeverInterrupted() throws Exception {
    MemoryGovernor local = new MemoryGovernor(1L << 30, new MemoryMetrics());
    TestPlans.NumberSource source = TestPlans.NumberSource.of(0, 100, 64, SelectionForm.ALL);
    TestPlans.BlockingOperator blocking = new TestPlans.BlockingOperator(1, source, 1_000);
    ResultSetDescriptor descriptor = TestPlans.descriptor(1);
    ResultCollector sink =
        collector(2, blocking, List.of(new DataPos(0, 0)), new int[] {0}, descriptor);
    PhysicalPlan plan = TestPlans.plan(descriptor, source, blocking, sink);
    ExecutionOptions options =
        new ExecutionOptions(2, Duration.ofMillis(200), Duration.ofMillis(200));
    try (TaskScheduler scheduler = TaskScheduler.create(2)) {
      MemoryScope scope = MemoryScope.create("abandoned-query", ScopeRole.QUERY);
      assertThrows(
          ExecutionTimeoutException.class,
          () -> ResultBatches.execute(scheduler, plan, TestPlans.context(local, scope, options)));
      assertTrue(blocking.released.await(10, TimeUnit.SECONDS));
      assertFalse(blocking.interrupted.get(), "the abandoned worker was interrupted");
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (local.metrics().snapshot().ownersOutstanding() > 0 && System.nanoTime() < deadline) {
        Thread.sleep(10);
      }
      scope.close();
    }
    assertBalanced(local);
  }

  @Test
  @Timeout(60)
  void closingTheSchedulerNeverInterruptsARunningWorker() throws Exception {
    MemoryGovernor local = new MemoryGovernor(1L << 30, new MemoryMetrics());
    TestPlans.NumberSource source = TestPlans.NumberSource.of(0, 100, 64, SelectionForm.ALL);
    TestPlans.BlockingOperator blocking = new TestPlans.BlockingOperator(1, source, 500);
    ResultSetDescriptor descriptor = TestPlans.descriptor(1);
    ResultCollector sink =
        collector(2, blocking, List.of(new DataPos(0, 0)), new int[] {0}, descriptor);
    PhysicalPlan plan = TestPlans.plan(descriptor, source, blocking, sink);
    TaskScheduler scheduler = TaskScheduler.create(1);
    MemoryScope scope = MemoryScope.create("closing-query", ScopeRole.QUERY);
    ExecutionContext context =
        TestPlans.context(
            local, scope, new ExecutionOptions(1, Duration.ofMinutes(1), Duration.ofSeconds(5)));
    CompletableFuture<Throwable> outcome =
        CompletableFuture.supplyAsync(
            () -> {
              try {
                ResultBatches.execute(scheduler, plan, context).close();
                return null;
              } catch (Throwable t) {
                return t;
              }
            });
    assertTrue(blocking.blocked.await(10, TimeUnit.SECONDS));
    context.cancel();
    assertTrue(scheduler.close(Duration.ofSeconds(10)), "the worker stops on its own");
    assertFalse(blocking.interrupted.get(), "scheduler close interrupted a running worker");
    assertInstanceOf(QueryExecutionException.class, outcome.get(10, TimeUnit.SECONDS));
    scope.close();
    assertBalanced(local);
  }

  private QueryExecutionException failScripted(
      TestPlans.ScriptedOperator scripted,
      TestPlans.NumberSource source,
      MemoryGovernor local,
      TaskScheduler scheduler,
      ExecutionOptions options) {
    TestPlans.CountingSink sink =
        new TestPlans.CountingSink(2, scripted, new int[] {0}, false, null);
    PhysicalPlan plan = TestPlans.plan(TestPlans.descriptor(1), source, scripted, sink);
    MemoryScope scope = MemoryScope.create("scripted-query", ScopeRole.QUERY);
    try {
      return assertThrows(
          QueryExecutionException.class,
          () -> runAll(plan, TestPlans.context(local, scope, options), scheduler));
    } finally {
      // Workers abandoned after a join timeout release their own state once they stop.
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (local.metrics().snapshot().ownersOutstanding() > 0 && System.nanoTime() < deadline) {
        Thread.onSpinWait();
      }
      scope.close();
    }
  }

  @Test
  @Timeout(60)
  void sharedStateAndFinalizeFailuresCarryTheirOperatorAndPipeline() {
    MemoryGovernor local = new MemoryGovernor(1L << 30, new MemoryMetrics());
    try (TaskScheduler scheduler = TaskScheduler.create(2)) {
      TestPlans.NumberSource source = TestPlans.NumberSource.of(0, 8, 64, SelectionForm.ALL);
      QueryExecutionException creation =
          failScripted(
              TestPlans.ScriptedOperator.failingSharedState(1, source),
              source,
              local,
              scheduler,
              ExecutionOptions.withThreads(2));
      assertEquals(QueryExecutionException.FAILED, creation.diagnosticId());
      assertEquals(1, creation.operatorId());
      assertEquals(0, creation.pipelineId());
      assertTrue(creation.getCause().getMessage().contains("injected shared-state failure"));

      TestPlans.NumberSource second = TestPlans.NumberSource.of(0, 8, 64, SelectionForm.ALL);
      QueryExecutionException finalize =
          failScripted(
              TestPlans.ScriptedOperator.failingFinalize(1, second),
              second,
              local,
              scheduler,
              ExecutionOptions.withThreads(2));
      assertEquals(QueryExecutionException.FAILED, finalize.diagnosticId());
      assertEquals(1, finalize.operatorId());
      assertTrue(finalize.getCause().getMessage().contains("injected finalize failure"));
    }
    assertBalanced(local);
  }

  @Test
  @Timeout(60)
  void theJoinAfterCancellationIsBoundedByOneJoinTimeoutAndKeepsTheFirstError() throws Exception {
    MemoryGovernor local = new MemoryGovernor(1L << 30, new MemoryMetrics());
    TestPlans.NumberSource source = TestPlans.NumberSource.of(0, 8, 64, SelectionForm.ALL);
    // Worker 0 fails; workers 1, 2, 3 stop 300, 600, 900 ms after the cancellation. Each one
    // stops within a join timeout of its predecessor, but not all within one join timeout.
    TestPlans.ScriptedOperator scripted =
        TestPlans.ScriptedOperator.staggeredAfterFailure(1, source, 0, 300, 4);
    ExecutionOptions options =
        new ExecutionOptions(4, Duration.ofMinutes(1), Duration.ofMillis(450));
    try (TaskScheduler scheduler = TaskScheduler.create(4)) {
      QueryExecutionException failure = failScripted(scripted, source, local, scheduler, options);
      assertEquals(QueryExecutionException.FAILED, failure.diagnosticId());
      assertEquals(1, failure.operatorId());
      assertEquals(1, failure.getSuppressed().length, "the join timeout is kept as suppressed");
      ExecutionTimeoutException timeout =
          assertInstanceOf(ExecutionTimeoutException.class, failure.getSuppressed()[0]);
      assertEquals(0, timeout.pipelineId());
    }
    assertBalanced(local);
  }

  @Test
  @Timeout(60)
  void anInterruptedCoordinatorCancelsWithoutSpinningAndKeepsItsInterrupt() throws Exception {
    MemoryGovernor local = new MemoryGovernor(1L << 30, new MemoryMetrics());
    TestPlans.NumberSource source = TestPlans.NumberSource.of(0, 8, 64, SelectionForm.ALL);
    TestPlans.ScriptedOperator scripted =
        TestPlans.ScriptedOperator.stoppingAfterCancellation(1, source, 600, 2);
    TestPlans.CountingSink sink =
        new TestPlans.CountingSink(2, scripted, new int[] {0}, false, null);
    PhysicalPlan plan = TestPlans.plan(TestPlans.descriptor(1), source, scripted, sink);
    ExecutionOptions options =
        new ExecutionOptions(2, Duration.ofMinutes(1), Duration.ofSeconds(10));
    java.lang.management.ThreadMXBean threads =
        java.lang.management.ManagementFactory.getThreadMXBean();
    try (TaskScheduler scheduler = TaskScheduler.create(2)) {
      MemoryScope scope = MemoryScope.create("interrupted-query", ScopeRole.QUERY);
      CompletableFuture<Object[]> outcome = new CompletableFuture<>();
      Thread coordinator =
          new Thread(
              () -> {
                long cpuStart = threads.getCurrentThreadCpuTime();
                long wallStart = System.nanoTime();
                RuntimeException failure = null;
                try {
                  runAll(plan, TestPlans.context(local, scope, options), scheduler);
                } catch (RuntimeException executionFailure) {
                  failure = executionFailure;
                }
                outcome.complete(
                    new Object[] {
                      failure,
                      threads.getCurrentThreadCpuTime() - cpuStart,
                      System.nanoTime() - wallStart,
                      Thread.currentThread().isInterrupted()
                    });
              });
      coordinator.start();
      assertTrue(scripted.stalling.await(10, TimeUnit.SECONDS));
      coordinator.interrupt();
      Object[] result = outcome.get(20, TimeUnit.SECONDS);
      QueryExecutionException cancelled =
          assertInstanceOf(QueryExecutionException.class, result[0]);
      assertEquals(QueryExecutionException.CANCELLED, cancelled.diagnosticId());
      long cpu = (long) result[1];
      long wall = (long) result[2];
      assertTrue(wall >= TimeUnit.MILLISECONDS.toNanos(600), "waited for the workers to stop");
      assertTrue(cpu < wall / 2, "the coordinator waited instead of spinning: cpu=" + cpu);
      assertTrue((boolean) result[3], "the interrupt is restored when the task returns");
      coordinator.join(10_000);
      scope.close();
    }
    assertBalanced(local);
  }

  @Test
  @Timeout(60)
  void closingTheSchedulerCancelsQueuedWorkerJobs() throws Exception {
    MemoryGovernor local = new MemoryGovernor(1L << 30, new MemoryMetrics());
    TestPlans.NumberSource source = TestPlans.NumberSource.of(0, 8, 64, SelectionForm.ALL);
    // Two worker jobs on one thread: the first stalls until the close drained the queue, so the
    // second is still queued when the close cancels it, however the threads are scheduled.
    TaskScheduler scheduler = TaskScheduler.create(1);
    AtomicBoolean closing = new AtomicBoolean();
    TestPlans.ScriptedOperator scripted =
        TestPlans.ScriptedOperator.stallingUntil(
            1, source, () -> closing.get() && scheduler.queuedJobs() == 0);
    TestPlans.CountingSink sink =
        new TestPlans.CountingSink(2, scripted, new int[] {0}, false, null);
    PhysicalPlan plan = TestPlans.plan(TestPlans.descriptor(1), source, scripted, sink);
    MemoryScope scope = MemoryScope.create("closed-scheduler-query", ScopeRole.QUERY);
    CompletableFuture<Throwable> outcome =
        runAsync(plan, TestPlans.context(local, scope, ExecutionOptions.withThreads(2)), scheduler);
    assertTrue(scripted.stalling.await(10, TimeUnit.SECONDS));
    awaitQueued(scheduler, 1);
    closing.set(true);
    assertTrue(scheduler.close(Duration.ofSeconds(10)));
    QueryExecutionException cancelled =
        assertInstanceOf(QueryExecutionException.class, outcome.get(20, TimeUnit.SECONDS));
    assertEquals(QueryExecutionException.CANCELLED, cancelled.diagnosticId());
    scope.close();
    assertBalanced(local);
  }

  @Test
  @Timeout(60)
  void aSchedulerClosedBetweenTwoWorkerSubmissionsCancelsTheExecution() throws Exception {
    MemoryGovernor local = new MemoryGovernor(1L << 30, new MemoryMetrics());
    TestPlans.NumberSource source = TestPlans.NumberSource.of(0, 8, 64, SelectionForm.ALL);
    TestPlans.ScriptedOperator scripted = TestPlans.ScriptedOperator.stalling(1, source, 300);
    TestPlans.CountingSink sink =
        new TestPlans.CountingSink(2, scripted, new int[] {0}, false, null);
    PhysicalPlan plan = TestPlans.plan(TestPlans.descriptor(1), source, scripted, sink);
    TaskScheduler scheduler = TaskScheduler.create(1);
    AtomicInteger submissions = new AtomicInteger();
    // The second submission finds the scheduler closing, so the executor rejects it.
    scheduler.beforeEachSubmit(
        () -> {
          if (submissions.incrementAndGet() == 2) {
            scheduler.close(Duration.ZERO);
          }
        });
    MemoryScope scope = MemoryScope.create("rejected-worker-query", ScopeRole.QUERY);
    CompletableFuture<Throwable> outcome =
        runAsync(plan, TestPlans.context(local, scope, ExecutionOptions.withThreads(2)), scheduler);
    QueryExecutionException cancelled =
        assertInstanceOf(QueryExecutionException.class, outcome.get(20, TimeUnit.SECONDS));
    assertEquals(QueryExecutionException.CANCELLED, cancelled.diagnosticId());
    assertEquals(2, submissions.get());
    assertTrue(scheduler.close(Duration.ofSeconds(10)));
    scope.close();
    assertBalanced(local);
  }

  @Test
  @Timeout(60)
  void aStreamedRootRejectedAtStartFailsWithCancellation() {
    MemoryGovernor local = new MemoryGovernor(1L << 30, new MemoryMetrics());
    TestPlans.NumberSource source = TestPlans.NumberSource.of(0, 8, 64, SelectionForm.ALL);
    ResultSetDescriptor descriptor = TestPlans.descriptor(1);
    ResultCollector sink =
        collector(1, source, List.of(new DataPos(0, 0)), new int[] {0}, descriptor);
    PhysicalPlan plan = TestPlans.plan(descriptor, source, sink);
    TaskScheduler scheduler = TaskScheduler.create(2);
    assertTrue(scheduler.close(Duration.ofSeconds(10)));
    MemoryScope scope = MemoryScope.create("rejected-stream", ScopeRole.QUERY);
    ExecutionContext context = TestPlans.context(local, scope, ExecutionOptions.withThreads(2));
    QueryExecutionException cancelled =
        assertThrows(
            QueryExecutionException.class,
            () -> ResultBatches.execute(scheduler, plan, context).close());
    assertEquals(QueryExecutionException.CANCELLED, cancelled.diagnosticId());
    scope.close();
    assertBalanced(local);
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 4})
  @Timeout(60)
  void aWorkerFailureAfterAnExternalCancelReportsCancellation(int threads) throws Exception {
    MemoryGovernor local = new MemoryGovernor(1L << 30, new MemoryMetrics());
    TestPlans.NumberSource source = TestPlans.NumberSource.of(0, 8, 64, SelectionForm.ALL);
    TestPlans.ScriptedOperator scripted =
        TestPlans.ScriptedOperator.failingAfterCancellation(1, source, threads);
    TestPlans.CountingSink sink =
        new TestPlans.CountingSink(2, scripted, new int[] {0}, false, null);
    PhysicalPlan plan = TestPlans.plan(TestPlans.descriptor(1), source, scripted, sink);
    try (TaskScheduler scheduler = TaskScheduler.create(threads)) {
      MemoryScope scope = MemoryScope.create("cancelled-query", ScopeRole.QUERY);
      ExecutionContext context =
          TestPlans.context(local, scope, ExecutionOptions.withThreads(threads));
      CompletableFuture<Throwable> outcome = runAsync(plan, context, scheduler);
      assertTrue(scripted.stalling.await(10, TimeUnit.SECONDS));
      context.cancel();
      QueryExecutionException cancelled =
          assertInstanceOf(QueryExecutionException.class, outcome.get(20, TimeUnit.SECONDS));
      assertEquals(QueryExecutionException.CANCELLED, cancelled.diagnosticId());
      scope.close();
    }
    assertBalanced(local);
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 4})
  @Timeout(60)
  void aStreamedWorkerFailureAfterAnExternalCancelReportsCancellation(int threads)
      throws Exception {
    MemoryGovernor local = new MemoryGovernor(1L << 30, new MemoryMetrics());
    TestPlans.NumberSource source = TestPlans.NumberSource.of(0, 8, 64, SelectionForm.ALL);
    TestPlans.ScriptedOperator scripted =
        TestPlans.ScriptedOperator.failingAfterCancellation(1, source, threads);
    ResultSetDescriptor descriptor = TestPlans.descriptor(1);
    ResultCollector sink =
        collector(2, scripted, List.of(new DataPos(0, 0)), new int[] {0}, descriptor);
    PhysicalPlan plan = TestPlans.plan(descriptor, source, scripted, sink);
    try (TaskScheduler scheduler = TaskScheduler.create(threads)) {
      MemoryScope scope = MemoryScope.create("cancelled-stream", ScopeRole.QUERY);
      ExecutionContext context =
          TestPlans.context(local, scope, ExecutionOptions.withThreads(threads));
      ResultBatches.Stream stream = ResultBatches.start(scheduler, plan, context);
      assertTrue(scripted.stalling.await(10, TimeUnit.SECONDS));
      stream.stream().cancel();
      QueryExecutionException cancelled =
          assertThrows(QueryExecutionException.class, () -> ResultBatches.drain(stream));
      assertEquals(QueryExecutionException.CANCELLED, cancelled.diagnosticId());
      scope.close();
    }
    assertBalanced(local);
  }

  @Test
  @Timeout(60)
  void aFailureBeforeTheCancelIsKept() throws Exception {
    MemoryGovernor local = new MemoryGovernor(1L << 30, new MemoryMetrics());
    TestPlans.NumberSource source = TestPlans.NumberSource.of(0, 8, 64, SelectionForm.ALL);
    // Worker 0 fails; worker 1 stops 300 ms after the failure raised the flag, which leaves time
    // to cancel while the execution still runs.
    TestPlans.ScriptedOperator scripted =
        TestPlans.ScriptedOperator.staggeredAfterFailure(1, source, 0, 300, 2);
    TestPlans.CountingSink sink =
        new TestPlans.CountingSink(2, scripted, new int[] {0}, false, null);
    PhysicalPlan plan = TestPlans.plan(TestPlans.descriptor(1), source, scripted, sink);
    try (TaskScheduler scheduler = TaskScheduler.create(2)) {
      MemoryScope scope = MemoryScope.create("failed-then-cancelled", ScopeRole.QUERY);
      ExecutionContext context = TestPlans.context(local, scope, ExecutionOptions.withThreads(2));
      CompletableFuture<Throwable> outcome = runAsync(plan, context, scheduler);
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (context.firstError() == null && System.nanoTime() < deadline) {
        Thread.onSpinWait();
      }
      context.cancel();
      QueryExecutionException failure =
          assertInstanceOf(QueryExecutionException.class, outcome.get(20, TimeUnit.SECONDS));
      assertEquals(QueryExecutionException.FAILED, failure.diagnosticId());
      assertEquals(1, failure.operatorId());
      assertTrue(failure.getCause().getMessage().contains("injected failure on worker 0"));
      scope.close();
    }
    assertBalanced(local);
  }

  @Test
  @Timeout(60)
  void aCancelledExecutionWhoseWorkersStopQuietlyNeverFinalizesOrStartsTheNextPipeline()
      throws Exception {
    MemoryGovernor local = new MemoryGovernor(1L << 30, new MemoryMetrics());
    // Pipeline 0's workers return end of input once they observe the cancellation, recording no
    // error of their own; pipeline 1 depends on it.
    TestPlans.NumberSource source = TestPlans.NumberSource.of(0, 8, 64, SelectionForm.ALL);
    TestPlans.ScriptedOperator scripted =
        TestPlans.ScriptedOperator.stoppingAfterCancellation(1, source, 0, 2);
    TestPlans.CountingSink sink =
        new TestPlans.CountingSink(2, scripted, new int[] {0}, false, null);
    TestPlans.NumberSource next = TestPlans.NumberSource.of(3, 8, 64, SelectionForm.ALL);
    TestPlans.CountingSink nextSink =
        new TestPlans.CountingSink(4, next, new int[] {0}, false, null);
    ResultSetDescriptor descriptor = TestPlans.descriptor(1);
    Pipeline first =
        new Pipeline(0, List.of(source, scripted, sink), List.of(), descriptor, List.of());
    Pipeline second =
        new Pipeline(1, List.of(next, nextSink), List.of(first), descriptor, List.of());
    PhysicalPlan plan =
        new PhysicalPlan(
            nextSink,
            List.of(first, second),
            TestPlans.byId(List.of(source, scripted, sink, next, nextSink)),
            List.of("v"));
    try (TaskScheduler scheduler = TaskScheduler.create(2)) {
      MemoryScope scope = MemoryScope.create("quietly-cancelled", ScopeRole.QUERY);
      ExecutionContext context = TestPlans.context(local, scope, ExecutionOptions.withThreads(2));
      CompletableFuture<Throwable> outcome = runAsync(plan, context, scheduler);
      assertTrue(scripted.stalling.await(10, TimeUnit.SECONDS));
      context.cancel();
      QueryExecutionException cancelled =
          assertInstanceOf(QueryExecutionException.class, outcome.get(20, TimeUnit.SECONDS));
      assertEquals(QueryExecutionException.CANCELLED, cancelled.diagnosticId());
      TestPlans.CountingSink.Shared shared =
          (TestPlans.CountingSink.Shared) context.sharedStates()[2];
      assertEquals(0, shared.finalizes.get(), "a cancelled pipeline is never finalized");
      assertEquals(null, context.sharedStates()[4], "the dependent pipeline never started");
      scope.close();
    }
    assertBalanced(local);
  }

  /** Runs {@code plan} on a separate thread; completes with its failure, or null on success. */
  private static CompletableFuture<Throwable> runAsync(
      PhysicalPlan plan, ExecutionContext context, TaskScheduler scheduler) {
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
            },
            "test-coordinator");
    coordinator.setDaemon(true);
    coordinator.start();
    return outcome;
  }

  private static void awaitQueued(TaskScheduler scheduler, int jobs) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (scheduler.queuedJobs() < jobs) {
      assertTrue(System.nanoTime() < deadline, "the scheduler never queued " + jobs + " jobs");
      Thread.onSpinWait();
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Result collector.

  @Test
  void theCollectorExpandsFactorizedTuplesTimesMultiplicityInBatchOrder() {
    TestPlans.NumberSource source =
        new TestPlans.NumberSource(0, 2, 10, SelectionForm.ALL, 3, 2, 0, null);
    ResultSetDescriptor descriptor = TestPlans.descriptor(1, 1);
    ResultCollector sink =
        collector(
            1, source, List.of(new DataPos(0, 0), new DataPos(1, 0)), new int[] {0, 1}, descriptor);
    PhysicalPlan plan = TestPlans.plan(descriptor, source, sink);
    long resultCopies = governor.metrics().snapshot().resultCopyBytes();
    List<List<Object>> rows = collect(plan, ExecutionOptions.withThreads(1));
    assertEquals(120, rows.size());
    List<List<Object>> expected = new ArrayList<>();
    for (int batch = 0; batch < 2; batch++) {
      for (int copy = 0; copy < 2; copy++) {
        for (int value = 0; value < 10; value++) {
          for (int second = 0; second < 3; second++) {
            expected.add(List.of((long) batch * 10 + value, (long) second));
          }
        }
      }
    }
    assertEquals(expected, rows, "single-worker order: morsel, batch, then expansion order");
    assertEquals(rows, collect(plan, ExecutionOptions.withThreads(1)), "repeatable order");
    assertTrue(
        governor.metrics().snapshot().resultCopyBytes() > resultCopies, "RESULT copies counted");
    List<List<Object>> parallel = collect(plan, ExecutionOptions.withThreads(4));
    parallel.sort((a, b) -> a.toString().compareTo(b.toString()));
    List<List<Object>> sorted = new ArrayList<>(expected);
    sorted.sort((a, b) -> a.toString().compareTo(b.toString()));
    assertEquals(sorted, parallel, "several workers: the same multiset");
  }

  // ---------------------------------------------------------------------------------------------
  // Streaming operators.

  @ParameterizedTest
  @ValueSource(ints = {1, 8})
  void skipAndLimitTotalsAreExactAcrossWorkers(int threads) {
    for (long[] skipLimit : new long[][] {{250, 777}, {250, 100_000}, {0, 1}, {4_999, 10}}) {
      TestPlans.NumberSource source = TestPlans.NumberSource.of(0, 50, 100, SelectionForm.ALL);
      PhysicalOperator top = source;
      int next = 1;
      if (skipLimit[0] > 0) {
        top = new Skip(next++, top, skipLimit[0], new int[] {0}, 0);
      }
      top = new Limit(next++, top, skipLimit[1], new int[] {0}, 0);
      ResultSetDescriptor descriptor = TestPlans.descriptor(1);
      ResultCollector sink =
          collector(next, top, List.of(new DataPos(0, 0)), new int[] {0}, descriptor);
      List<PhysicalOperator> chain = new ArrayList<>();
      for (PhysicalOperator operator = sink; ; operator = operator.children().getFirst()) {
        chain.addFirst(operator);
        if (operator.isSource()) {
          break;
        }
      }
      PhysicalPlan plan = TestPlans.plan(descriptor, chain.toArray(PhysicalOperator[]::new));
      List<List<Object>> rows = collect(plan, ExecutionOptions.withThreads(threads));
      long expected = Math.min(skipLimit[1], 5_000 - skipLimit[0]);
      assertEquals(expected, rows.size(), java.util.Arrays.toString(skipLimit));
      if (threads == 1) {
        for (int i = 0; i < rows.size(); i++) {
          assertEquals(skipLimit[0] + i, rows.get(i).getFirst());
        }
      }
    }
  }

  @Test
  void flattenExposesEverySelectedRowOnceAndRestoresTheSelection() {
    TestPlans.NumberSource source =
        new TestPlans.NumberSource(0, 5, 50, SelectionForm.INDEXED, 0, 2, 0, null);
    MultiplicityReducer reducer = new MultiplicityReducer(1, source, new int[] {0});
    Flatten flatten = new Flatten(2, reducer, 0, new int[] {0});
    TestPlans.CountingSink sink = new TestPlans.CountingSink(3, flatten, new int[] {0}, true, null);
    long copied = governor.metrics().snapshot().totalCopiedBytes();
    ExecutionContext context =
        run(TestPlans.plan(TestPlans.descriptor(1), source, reducer, flatten, sink), 1);
    TestPlans.CountingSink.Shared shared =
        (TestPlans.CountingSink.Shared) context.sharedStates()[3];
    List<Long> expected = new ArrayList<>();
    for (int batch = 0; batch < 5; batch++) {
      for (int copy = 0; copy < 2; copy++) {
        for (int row = 0; row < 50; row += 2) {
          expected.add((long) batch * 50 + row);
        }
      }
    }
    assertEquals(
        expected, shared.values, "each re-emitted batch is flattened from the restored selection");
    for (String form : shared.forms) {
      assertEquals("FLAT/INDEXED", form);
    }
    assertEquals(250, context.profile().get(QueryProfile.Metric.FLATTENED_ROWS, 2));
    assertEquals(250, context.profile().get(QueryProfile.Metric.OUTPUT_ROWS, 1));
    assertEquals(copied, governor.metrics().snapshot().totalCopiedBytes(), "no vector data copied");
  }

  @ParameterizedTest
  @EnumSource(SelectionForm.class)
  void aFilterRefinesInPlaceKeepingItsFormAndOtherGroups(SelectionForm form) {
    TestPlans.NumberSource source = new TestPlans.NumberSource(0, 4, 100, form, 7, 1, 0, null);
    Filter filter =
        new Filter(
            1,
            source,
            call(
                "GREATER_THAN", ref(LogicalTypeId.INT64, 0, 0), literal(LogicalTypeId.INT64, 150L)),
            new int[] {0, 1});
    TestPlans.CountingSink sink =
        new TestPlans.CountingSink(2, filter, new int[] {0, 1}, true, null);
    long copied = governor.metrics().snapshot().totalCopiedBytes();
    long compacted = governor.metrics().snapshot().compactions();
    ExecutionContext context =
        run(TestPlans.plan(TestPlans.descriptor(1, 1), source, filter, sink), 2);
    TestPlans.CountingSink.Shared shared =
        (TestPlans.CountingSink.Shared) context.sharedStates()[2];
    List<Long> expected = new ArrayList<>();
    for (long value = 151; value < 400; value++) {
      boolean selected =
          switch (form) {
            case ALL -> true;
            case INDEXED -> value % 100 % 2 == 0;
            case BITMASK -> value % 100 % 3 == 0;
          };
      if (selected) {
        expected.add(value);
      }
    }
    List<Long> values = new ArrayList<>(shared.values);
    values.sort(null);
    assertEquals(expected, values);
    String refined = form == SelectionForm.BITMASK ? "UNFLAT/BITMASK" : "UNFLAT/INDEXED";
    for (String recorded : shared.forms) {
      assertEquals(refined, recorded);
    }
    for (long secondSelected : shared.secondSelected) {
      assertEquals(7, secondSelected, "the other factorization group is untouched");
    }
    assertEquals(copied, governor.metrics().snapshot().totalCopiedBytes(), "no copy");
    assertEquals(compacted, governor.metrics().snapshot().compactions(), "no compaction");
  }

  @ParameterizedTest
  @EnumSource(SelectionForm.class)
  void aNodeLabelFilterKeepsOnlyItsTables(SelectionForm form) {
    TestPlans.NumberSource source = TestPlans.NumberSource.of(0, 6, 90, form);
    source.ids = true;
    NodeLabelFilter labels =
        new NodeLabelFilter(1, source, new DataPos(0, 0), new long[] {1}, new int[] {0});
    TestPlans.CountingSink sink = new TestPlans.CountingSink(2, labels, new int[] {0}, false, null);
    ExecutionContext context =
        run(TestPlans.plan(TestPlans.descriptor(1), source, labels, sink), 3);
    long expected = 0;
    for (long value = 0; value < 540; value++) {
      boolean selected =
          switch (form) {
            case ALL -> true;
            case INDEXED -> value % 90 % 2 == 0;
            case BITMASK -> value % 90 % 3 == 0;
          };
      if (selected && value % 3 == 1) {
        expected++;
      }
    }
    assertEquals(
        expected, ((TestPlans.CountingSink.Shared) context.sharedStates()[2]).tuples.get());
  }

  @Test
  void projectionsInstallUnflatResultsAndGroupFlatOnesWithoutCopies() {
    TestPlans.NumberSource source = TestPlans.NumberSource.of(0, 3, 20, SelectionForm.ALL);
    Projection unflat =
        new Projection(
            1,
            source,
            List.of("c0.0 > 10"),
            List.of(
                new ExpressionStageRegion.Computed(
                    call(
                        "GREATER_THAN",
                        ref(LogicalTypeId.INT64, 0, 0),
                        literal(LogicalTypeId.INT64, 10L)),
                    new DataPos(0, 1),
                    false)),
            new int[0],
            new int[] {0});
    ResultSetDescriptor descriptor = TestPlans.descriptor(2);
    ResultCollector sink =
        new ResultCollector(
            2,
            unflat,
            true,
            List.of("v", "big"),
            List.of(LogicalTypeId.INT64, LogicalTypeId.BOOL),
            List.of(new DataPos(0, 0), new DataPos(0, 1)),
            new int[] {0},
            descriptor);
    List<List<Object>> rows =
        collect(TestPlans.plan(descriptor, source, unflat, sink), ExecutionOptions.withThreads(1));
    assertEquals(60, rows.size());
    for (List<Object> row : rows) {
      assertEquals((Long) row.get(0) > 10, row.get(1));
    }
    Flatten flatten =
        new Flatten(1, TestPlans.NumberSource.of(0, 2, 5, SelectionForm.ALL), 0, new int[] {0});
    Projection flat =
        new Projection(
            2,
            flatten,
            List.of("c0.0 > 3"),
            List.of(
                new ExpressionStageRegion.Computed(
                    call(
                        "GREATER_THAN",
                        ref(LogicalTypeId.INT64, 0, 0),
                        literal(LogicalTypeId.INT64, 3L)),
                    new DataPos(1, 0),
                    true)),
            new int[0],
            new int[] {0, 1});
    ResultSetDescriptor flatDescriptor =
        new ResultSetDescriptor(
            List.of(
                TestPlans.descriptor(1).chunks().getFirst(),
                new ResultSetDescriptor.ChunkDescriptor(
                    true, true, List.of("c0.0 > 3"), List.of(LogicalTypeId.BOOL), true)));
    ResultCollector flatSink =
        new ResultCollector(
            3,
            flat,
            true,
            List.of("v", "big"),
            List.of(LogicalTypeId.INT64, LogicalTypeId.BOOL),
            List.of(new DataPos(0, 0), new DataPos(1, 0)),
            new int[] {0, 1},
            flatDescriptor);
    List<List<Object>> flatRows =
        collect(
            TestPlans.plan(flatDescriptor, flatten.children().getFirst(), flatten, flat, flatSink),
            ExecutionOptions.withThreads(1));
    assertEquals(10, flatRows.size());
    for (List<Object> row : flatRows) {
      assertEquals((Long) row.get(0) > 3, row.get(1));
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Early completion: a satisfied limit completes its pipeline for every worker.

  private static final int MANY_MORSELS = 2_000;

  /** Source, a filter keeping only the value 0 (row 0 of morsel 0), a limit, a counting sink. */
  private static PhysicalPlan limitOverRareFilter(long limit, long pauseNanos) {
    TestPlans.NumberSource source =
        new TestPlans.NumberSource(0, MANY_MORSELS, 64, SelectionForm.ALL, 0, 1, pauseNanos, null);
    Filter filter =
        new Filter(
            1,
            source,
            call("EQUALS", ref(LogicalTypeId.INT64, 0, 0), literal(LogicalTypeId.INT64, 0L)),
            new int[] {0});
    Limit cut = new Limit(2, filter, limit, new int[] {0}, 0);
    TestPlans.CountingSink sink = new TestPlans.CountingSink(3, cut, new int[] {0}, true, null);
    return TestPlans.plan(TestPlans.descriptor(1), source, filter, cut, sink);
  }

  private static long completionStops(PhysicalPlan plan, QueryProfile profile) {
    return profile.pipelineTotal(plan, 0, QueryProfile.Metric.EARLY_COMPLETION_STOPS);
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 4})
  @Timeout(60)
  void aSatisfiedLimitStopsTheOtherWorkersEarly(int threads) {
    for (int round = 0; round < 3; round++) {
      MemoryGovernor local = new MemoryGovernor(1L << 30, new MemoryMetrics());
      PhysicalPlan plan = limitOverRareFilter(1, TimeUnit.MICROSECONDS.toNanos(100));
      ExecutionContext context;
      ExecutionOptions options = ExecutionOptions.withThreads(threads);
      try (TaskScheduler scheduler = TaskScheduler.create(threads);
          MemoryScope scope = MemoryScope.create("test-query", ScopeRole.QUERY)) {
        context = TestPlans.context(local, scope, options);
        runAll(plan, context, scheduler);
      }
      assertBalanced(local);
      TestPlans.CountingSink.Shared shared =
          (TestPlans.CountingSink.Shared) context.sharedStates()[3];
      assertEquals(1, shared.tuples.get());
      assertEquals(List.of(0L), shared.values);
      assertEquals(1, shared.finalizes.get(), "completion is a successful end");
      assertEquals(null, context.firstError(), "no error, no cancellation");
      assertFalse(context.isCancelled());
      QueryProfile profile = context.profile();
      long morsels = profile.get(QueryProfile.Metric.MORSELS, 0);
      assertTrue(morsels < MANY_MORSELS, threads + " workers claimed " + morsels + " morsels");
      // Counters match the stop.
      assertEquals(1, profile.get(QueryProfile.Metric.EARLY_COMPLETIONS, 2));
      assertEquals(1, profile.total(QueryProfile.Metric.EARLY_COMPLETIONS));
      long stops = completionStops(plan, profile);
      assertTrue(stops >= 1 && stops <= threads, "stops " + stops + " for " + threads);
    }
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 4})
  void aLimitLargerThanItsInputCountsNoCompletion(int threads) {
    PhysicalPlan plan = limitOverRareFilter(10, 0);
    ExecutionContext context = run(plan, threads);
    TestPlans.CountingSink.Shared shared =
        (TestPlans.CountingSink.Shared) context.sharedStates()[3];
    assertEquals(1, shared.tuples.get());
    QueryProfile profile = context.profile();
    assertEquals(MANY_MORSELS, profile.get(QueryProfile.Metric.MORSELS, 0));
    assertEquals(0, profile.total(QueryProfile.Metric.EARLY_COMPLETIONS));
    assertEquals(0, profile.total(QueryProfile.Metric.EARLY_COMPLETION_STOPS));

    // No completion without a limit.
    TestPlans.NumberSource source = TestPlans.NumberSource.of(0, 40, 64, SelectionForm.ALL);
    TestPlans.CountingSink sink = new TestPlans.CountingSink(1, source, new int[] {0}, false, null);
    QueryProfile unlimited =
        run(TestPlans.plan(TestPlans.descriptor(1), source, sink), threads).profile();
    assertEquals(0, unlimited.total(QueryProfile.Metric.EARLY_COMPLETIONS));
    assertEquals(0, unlimited.total(QueryProfile.Metric.EARLY_COMPLETION_STOPS));
  }

  /**
   * Source (50 batches of 100) → limit 150 → flatten → upper limit → counting sink. The flatten
   * turns the limit's truncated last batch into 50 one-row batches, all above the lower limit.
   */
  private static PhysicalPlan limitThenFlatten(long upperLimit) {
    TestPlans.NumberSource source =
        new TestPlans.NumberSource(
            0, 50, 100, SelectionForm.ALL, 0, 1, TimeUnit.MICROSECONDS.toNanos(50), null);
    Limit lower = new Limit(1, source, 150, new int[] {0}, 0);
    Flatten flatten = new Flatten(2, lower, 0, new int[] {0});
    Limit upper = new Limit(3, flatten, upperLimit, new int[] {0}, 0);
    TestPlans.CountingSink sink = new TestPlans.CountingSink(4, upper, new int[] {0}, true, null);
    return TestPlans.plan(TestPlans.descriptor(1), source, lower, flatten, upper, sink);
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 4})
  void operatorsAboveACompletedLimitDrainItsLastBatch(int threads) {
    PhysicalPlan plan = limitThenFlatten(10_000);
    ExecutionContext context = run(plan, threads);
    TestPlans.CountingSink.Shared shared =
        (TestPlans.CountingSink.Shared) context.sharedStates()[4];
    assertEquals(150, shared.tuples.get(), "every row of the truncated batch reached the sink");
    assertEquals(150, shared.values.stream().distinct().count());
    QueryProfile profile = context.profile();
    assertEquals(150, profile.get(QueryProfile.Metric.FLATTENED_ROWS, 2));
    // Lower limit leaves the upper one running.
    assertEquals(1, profile.get(QueryProfile.Metric.EARLY_COMPLETIONS, 1));
    assertEquals(0, profile.get(QueryProfile.Metric.EARLY_COMPLETIONS, 3));
    assertEquals(0, profile.get(QueryProfile.Metric.EARLY_COMPLETION_STOPS, 2));
    assertEquals(0, profile.get(QueryProfile.Metric.EARLY_COMPLETION_STOPS, 3));
    assertTrue(profile.get(QueryProfile.Metric.MORSELS, 0) < 50, "the source stopped early");
    if (threads == 1) {
      List<Long> expected = new ArrayList<>();
      for (long value = 0; value < 150; value++) {
        expected.add(value);
      }
      assertEquals(expected, shared.values);
    }
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 4})
  void aSatisfiedUpperLimitStopsTheOperatorsBelowIt(int threads) {
    PhysicalPlan plan = limitThenFlatten(20);
    ExecutionContext context = run(plan, threads);
    TestPlans.CountingSink.Shared shared =
        (TestPlans.CountingSink.Shared) context.sharedStates()[4];
    assertEquals(20, shared.tuples.get());
    QueryProfile profile = context.profile();
    assertEquals(1, profile.get(QueryProfile.Metric.EARLY_COMPLETIONS, 3));
    assertTrue(profile.get(QueryProfile.Metric.FLATTENED_ROWS, 2) < 150, "the flatten stopped");
    long stops = completionStops(plan, profile);
    assertTrue(stops >= 1 && stops <= threads, "stops " + stops + " for " + threads);
  }

  @Test
  void limitedRowsAreASubMultisetOfTheUnlimitedPlan() {
    List<List<Object>> unlimited = collect(limitedPlan(-1), ExecutionOptions.withThreads(1));
    for (int threads : new int[] {1, 1, 4, 4}) {
      List<List<Object>> limited = collect(limitedPlan(777), ExecutionOptions.withThreads(threads));
      assertEquals(777, limited.size());
      Map<List<Object>, Integer> remaining = new HashMap<>();
      for (List<Object> row : unlimited) {
        remaining.merge(row, 1, Integer::sum);
      }
      for (List<Object> row : limited) {
        Integer left = remaining.merge(row, -1, Integer::sum);
        assertTrue(left != null && left >= 0, row + " is not a row of the unlimited plan");
      }
    }
  }

  /** Source (50 batches of 100) → optional limit → result collector; no limit when negative. */
  private static PhysicalPlan limitedPlan(long limit) {
    TestPlans.NumberSource source = TestPlans.NumberSource.of(0, 50, 100, SelectionForm.ALL);
    ResultSetDescriptor descriptor = TestPlans.descriptor(1);
    if (limit < 0) {
      ResultCollector sink =
          collector(1, source, List.of(new DataPos(0, 0)), new int[] {0}, descriptor);
      return TestPlans.plan(descriptor, source, sink);
    }
    Limit cut = new Limit(1, source, limit, new int[] {0}, 0);
    ResultCollector sink = collector(2, cut, List.of(new DataPos(0, 0)), new int[] {0}, descriptor);
    return TestPlans.plan(descriptor, source, cut, sink);
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 4})
  @Timeout(60)
  void aCancellationAfterCompletionIsTheExecutionsError(int threads) {
    MemoryGovernor local = new MemoryGovernor(1L << 30, new MemoryMetrics());
    TestPlans.NumberSource source = TestPlans.NumberSource.of(0, 400, 64, SelectionForm.ALL);
    Limit cut = new Limit(1, source, 100, new int[] {0}, 0);
    CancelAfterCompletion cancelling = new CancelAfterCompletion(2, cut, 1);
    TestPlans.CountingSink sink =
        new TestPlans.CountingSink(3, cancelling, new int[] {0}, false, null);
    PhysicalPlan plan = TestPlans.plan(TestPlans.descriptor(1), source, cut, cancelling, sink);
    ExecutionOptions options = ExecutionOptions.withThreads(threads);
    try (TaskScheduler scheduler = TaskScheduler.create(threads);
        MemoryScope scope = MemoryScope.create("test-query", ScopeRole.QUERY)) {
      ExecutionContext context = TestPlans.context(local, scope, options);
      QueryExecutionException failure =
          assertThrows(QueryExecutionException.class, () -> runAll(plan, context, scheduler));
      assertEquals(QueryExecutionException.CANCELLED, failure.diagnosticId());
      assertEquals("LBJ-processor-execution-cancelled", failure.diagnosticId());
      assertEquals(1, context.profile().get(QueryProfile.Metric.EARLY_COMPLETIONS, 1));
    }
    assertBalanced(local);
  }

  /**
   * Passes batches through; the first time it sees its pipeline completed at {@code completedAt},
   * it cancels the execution before handing on the batch in progress.
   */
  private static final class CancelAfterCompletion implements PhysicalOperator {
    private final int id;
    private final PhysicalOperator child;
    private final int completedAt;

    CancelAfterCompletion(int id, PhysicalOperator child, int completedAt) {
      this.id = id;
      this.child = child;
      this.completedAt = completedAt;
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
      return new StreamingState(id, worker) {
        @Override
        public boolean next() {
          if (!input.getNextTuple()) {
            return false;
          }
          if (worker.completedAt(completedAt)) {
            worker.execution().cancel();
          }
          return true;
        }
      };
    }

    @Override
    public String describe() {
      return "cancels after completion";
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Steady-state allocation: per-batch heap bytes differenced between 50 and 450 batches.

  private long perBatchBytes(java.util.function.IntFunction<PhysicalPlan> plans) {
    try (TaskScheduler scheduler = TaskScheduler.create(1)) {
      ExecutionOptions options = ExecutionOptions.withThreads(1);
      long[] bytes = new long[2];
      long[] owners = new long[2];
      int[] batches = {50, 450};
      for (int warm = 0; warm < 3; warm++) {
        for (int round = 0; round < 2; round++) {
          PhysicalPlan plan = plans.apply(batches[round]);
          try (MemoryScope scope = MemoryScope.create("budget", ScopeRole.QUERY)) {
            long ownersBefore = governor.metrics().snapshot().ownersAllocated();
            long before = scheduler.workerAllocatedBytes();
            runAll(plan, TestPlans.context(governor, scope, options), scheduler);
            bytes[round] = scheduler.workerAllocatedBytes() - before;
            owners[round] = governor.metrics().snapshot().ownersAllocated() - ownersBefore;
          }
        }
      }
      assertEquals(owners[0], owners[1], "no native allocation per batch");
      return Math.max(0, (bytes[1] - bytes[0]) / (batches[1] - batches[0]));
    }
  }

  @ParameterizedTest
  @EnumSource(SelectionForm.class)
  void streamingOperatorsStayWithinTheShellBudget(SelectionForm form) {
    long budget = OperatorLocalState.BATCH_SHELL_BUDGET_BYTES;
    long filter =
        perBatchBytes(
            batches -> {
              TestPlans.NumberSource source = TestPlans.NumberSource.of(0, batches, 512, form);
              Filter predicate =
                  new Filter(
                      1,
                      source,
                      call(
                          "GREATER_THAN",
                          ref(LogicalTypeId.INT64, 0, 0),
                          literal(LogicalTypeId.INT64, -1L)),
                      new int[] {0});
              return TestPlans.plan(
                  TestPlans.descriptor(1),
                  source,
                  predicate,
                  new TestPlans.CountingSink(2, predicate, new int[] {0}, false, null));
            });
    assertTrue(filter <= 3 * budget, form + " filter: " + filter + " bytes per batch");
    long labels =
        perBatchBytes(
            batches -> {
              TestPlans.NumberSource source = TestPlans.NumberSource.of(0, batches, 512, form);
              source.ids = true;
              NodeLabelFilter filterOp =
                  new NodeLabelFilter(
                      1, source, new DataPos(0, 0), new long[] {0, 1, 2}, new int[] {0});
              return TestPlans.plan(
                  TestPlans.descriptor(1),
                  source,
                  filterOp,
                  new TestPlans.CountingSink(2, filterOp, new int[] {0}, false, null));
            });
    assertTrue(labels <= 3 * budget, form + " label filter: " + labels + " bytes per batch");
    long projection =
        perBatchBytes(
            batches -> {
              TestPlans.NumberSource source = TestPlans.NumberSource.of(0, batches, 512, form);
              Projection project =
                  new Projection(
                      1,
                      source,
                      List.of("p"),
                      List.of(
                          new ExpressionStageRegion.Computed(
                              call(
                                  "GREATER_THAN",
                                  ref(LogicalTypeId.INT64, 0, 0),
                                  literal(LogicalTypeId.INT64, 7L)),
                              new DataPos(0, 1),
                              false)),
                      new int[0],
                      new int[] {0});
              return TestPlans.plan(
                  TestPlans.descriptor(2),
                  source,
                  project,
                  new TestPlans.CountingSink(2, project, new int[] {0}, false, null));
            });
    assertTrue(projection <= 3 * budget, form + " projection: " + projection + " bytes per batch");
    long flatten =
        perBatchBytes(
            batches -> {
              TestPlans.NumberSource source =
                  new TestPlans.NumberSource(0, batches, 64, form, 0, 2, 0, null);
              MultiplicityReducer reducer = new MultiplicityReducer(1, source, new int[] {0});
              Flatten flat = new Flatten(2, reducer, 0, new int[] {0});
              return TestPlans.plan(
                  TestPlans.descriptor(1),
                  source,
                  reducer,
                  flat,
                  new TestPlans.CountingSink(3, flat, new int[] {0}, false, null));
            });
    assertTrue(flatten <= 4 * budget, form + " flatten: " + flatten + " bytes per batch");
    long limits =
        perBatchBytes(
            batches -> {
              TestPlans.NumberSource source = TestPlans.NumberSource.of(0, batches, 512, form);
              Skip skip = new Skip(1, source, 100, new int[] {0}, 0);
              Limit limit = new Limit(2, skip, Long.MAX_VALUE / 2, new int[] {0}, 0);
              return TestPlans.plan(
                  TestPlans.descriptor(1),
                  source,
                  skip,
                  limit,
                  new TestPlans.CountingSink(3, limit, new int[] {0}, false, null));
            });
    assertTrue(limits <= 4 * budget, form + " skip/limit: " + limits + " bytes per batch");
    // Steady-state limit allocation: the limit is reached only in the last batch, so every
    // earlier batch reads the completion cell, and the last one completes the pipeline.
    long completing =
        perBatchBytes(
            batches -> {
              TestPlans.NumberSource source = TestPlans.NumberSource.of(0, batches, 512, form);
              long selected = batches * source.selectedPerBatch();
              Skip skip = new Skip(1, source, 100, new int[] {0}, 0);
              Limit limit = new Limit(2, skip, selected - 101, new int[] {0}, 0);
              return TestPlans.plan(
                  TestPlans.descriptor(1),
                  source,
                  skip,
                  limit,
                  new TestPlans.CountingSink(3, limit, new int[] {0}, false, null));
            });
    assertTrue(
        completing <= 4 * budget,
        form + " completing skip/limit: " + completing + " bytes per batch");
  }
}
