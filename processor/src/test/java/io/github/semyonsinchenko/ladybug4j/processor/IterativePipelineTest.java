package io.github.semyonsinchenko.ladybug4j.processor;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static io.github.semyonsinchenko.ladybug4j.processor.TestPlans.CountingSink;
import static io.github.semyonsinchenko.ladybug4j.processor.TestPlans.NumberSource;
import static io.github.semyonsinchenko.ladybug4j.processor.TestPlans.call;
import static io.github.semyonsinchenko.ladybug4j.processor.TestPlans.context;
import static io.github.semyonsinchenko.ladybug4j.processor.TestPlans.descriptor;
import static io.github.semyonsinchenko.ladybug4j.processor.TestPlans.literal;
import static io.github.semyonsinchenko.ladybug4j.processor.TestPlans.ref;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.graph.Activation;
import io.github.semyonsinchenko.ladybug4j.graph.RecursiveGraph;
import io.github.semyonsinchenko.ladybug4j.graph.RecursiveRun;
import io.github.semyonsinchenko.ladybug4j.processor.recursive.LevelRunner;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultCollector;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

class IterativePipelineTest {
  static InMemoryTables.Builder graph(int n) {
    Object[] ids = new Object[n];
    for (int i = 0; i < n; i++) ids[i] = (long) i;
    return InMemoryTables.builder(
            new TestCatalog()
                .node("N", "id", property("id", LogicalTypeId.INT64))
                .rel(
                    "E",
                    "N",
                    "N",
                    TestCatalog.StoredDirections.FWD,
                    TestCatalog.Multiplicity.MANY,
                    TestCatalog.Multiplicity.MANY,
                    property("weight", LogicalTypeId.INT64)))
        .column("N", "id", ids);
  }

  static RecursiveGraph topology(InMemoryTables tables, int nodes) {
    return new RecursiveGraph(
        List.of(new RecursiveGraph.NodeExtent(0, nodes - 1)),
        List.of(
            new RecursiveGraph.RelStep(
                tables.relTable("E"), List.of(RelDirection.FWD), 0, 0, List.of(0, 2))));
  }

  static RecursiveRun policy(int max, int threshold) {
    return new RecursiveRun(Activation.WALK, true, List.of(), max, threshold);
  }

  static PhysicalPlan plan(RecursiveTestOperator recursive) {
    var scan = new RecursiveTestOperator.Scan(recursive);
    var descriptor = descriptor(4);
    var collector =
        new ResultCollector(
            2,
            scan,
            true,
            List.of("source", "target", "level", "multiplicity"),
            Collections.nCopies(4, LogicalTypeId.INT64),
            List.of(new DataPos(0, 0), new DataPos(0, 1), new DataPos(0, 2), new DataPos(0, 3)),
            new int[] {0},
            descriptor);
    var dependency =
        new Pipeline(
            0, List.of(recursive), List.of(), new ResultSetDescriptor(List.of()), List.of());
    var root =
        new Pipeline(1, List.of(scan, collector), List.of(dependency), descriptor, List.of());
    return new PhysicalPlan(
        collector,
        List.of(dependency, root),
        List.of(recursive, scan, collector),
        List.of("source", "target", "level", "multiplicity"));
  }

  static List<List<Long>> execute(
      PhysicalPlan plan, ExecutionContext context, TaskScheduler scheduler) {
    try (var result = ResultBatches.execute(scheduler, plan, context)) {
      List<List<Long>> rows = new ArrayList<>();
      for (long i = 0; i < result.rowCount(); i++)
        rows.add(
            List.of(
                result.getLong(i, 0),
                result.getLong(i, 1),
                result.getLong(i, 2),
                result.getLong(i, 3)));
      return rows;
    }
  }

  @Test
  void rejectsMisplacedIterativeOperatorsBeforeSharedState() {
    try (var tables = graph(1).build()) {
      var operator =
          new RecursiveTestOperator(
              topology(tables, 1), policy(2, 0), new long[] {0}, Long.MAX_VALUE, null, null, null);
      assertTrue(
          assertThrows(IllegalStateException.class, () -> TestPlans.plan(descriptor(0), operator))
              .getMessage()
              .contains("iterative operator 0"));
      var sink = new CountingSink(1, operator, new int[] {0}, false, null);
      assertTrue(
          assertThrows(
                  IllegalStateException.class, () -> TestPlans.plan(descriptor(0), operator, sink))
              .getMessage()
              .contains("iterative operator 0"));
    }
  }

  @Test
  void workerIdentityAndDriverRejection() throws Exception {
    try (var scheduler = TaskScheduler.create(1);
        var scope = MemoryScope.create("test", ScopeRole.QUERY);
        var tables = graph(1).build()) {
      assertFalse(scheduler.isWorkerThread(Thread.currentThread()));
      var operator =
          new RecursiveTestOperator(
              topology(tables, 1), policy(2, 0), new long[] {0}, Long.MAX_VALUE, null, null, null);
      var plan = plan(operator);
      var context =
          context(
              new MemoryGovernor(1 << 24, new MemoryMetrics()),
              scope,
              ExecutionOptions.withThreads(1));
      context.start(plan, null);
      scheduler
          .submit(
              () -> {
                assertTrue(scheduler.isWorkerThread(Thread.currentThread()));
                assertThrows(
                    IllegalStateException.class,
                    () -> new LevelRunner(plan, plan.pipelines().getFirst(), context, scheduler));
                var failure =
                    assertThrows(
                        QueryExecutionException.class,
                        () -> new Task(plan, plan.pipelines().getFirst(), context).run(scheduler));
                assertInstanceOf(IllegalStateException.class, failure.getCause());
                assertTrue(failure.getMessage().contains("iterative operator 0"));
                assertTrue(operator.reportedLevels.isEmpty());
                assertEquals(0, scheduler.queuedJobs());
                return null;
              })
          .get(5, TimeUnit.SECONDS);
    }
  }

  @Test
  void predicateAndProfilesAndCoordinatorLevels() {
    try (var tables =
            graph(5)
                .edge("E", 0, 1, 3L)
                .edge("E", 0, 2, 6L)
                .edge("E", 0, 3, (Object) null)
                .edge("E", 0, 4, 9L)
                .edge("E", 2, 4, 8L)
                .build();
        var scheduler = TaskScheduler.create(2);
        var scope = MemoryScope.create("test", ScopeRole.QUERY)) {
      var predicate =
          call("GREATER_THAN", ref(LogicalTypeId.INT64, 0, 1), literal(LogicalTypeId.INT64, 5L));
      var operator =
          new RecursiveTestOperator(
              topology(tables, 5),
              policy(2, 1),
              new long[] {0},
              Long.MAX_VALUE,
              predicate,
              null,
              null);
      var context =
          context(
              new MemoryGovernor(1 << 24, new MemoryMetrics()),
              scope,
              ExecutionOptions.withThreads(2));
      assertEquals(
          List.of(
              List.of(0L, 0L, 0L, 1L),
              List.of(0L, 2L, 1L, 1L),
              List.of(0L, 4L, 1L, 1L),
              List.of(0L, 4L, 2L, 1L)),
          execute(plan(operator), context, scheduler));
      assertTrue(operator.levelThreads.stream().allMatch(t -> t == Thread.currentThread()));
      assertEquals(List.of(0, 1, 2), operator.reportedLevels);
      assertEquals(List.of(1L, 2L, 1L), operator.frontierCounts);
      assertEquals(Thread.currentThread(), operator.batchThreads.getFirst());
      assertTrue(scheduler.isWorkerThread(operator.batchThreads.getLast()));
      assertEquals(4, operator.jobThreads.size());
      assertTrue(operator.jobThreads.stream().allMatch(scheduler::isWorkerThread));
      assertEquals(4, context.profile().get(QueryProfile.Metric.FRONTIER_ENTRIES, 0));
      assertEquals(5, context.profile().get(QueryProfile.Metric.EDGE_STEP_ROWS_IN, 0));
      assertEquals(2, context.profile().get(QueryProfile.Metric.EDGE_STEP_CALLS, 0));
      assertEquals(1, context.profile().get(QueryProfile.Metric.FRONTIER_DENSE_SWITCHES, 0));
      assertNoLeaseLeaks(scope);
      assertEquals(1, context.profile().get(QueryProfile.Metric.RECURSIVE_SOURCE_RUNS, 0));
      assertEquals(3, context.profile().get(QueryProfile.Metric.RECURSIVE_LEVELS, 0));
      assertEquals(5, context.profile().get(QueryProfile.Metric.RECURSIVE_EDGES_SCANNED, 0));
      assertEquals(1, context.profile().get(QueryProfile.Metric.LEVELS_INLINE, 0));
      assertEquals(1, context.profile().get(QueryProfile.Metric.LEVELS_DISPATCHED, 0));
      assertEquals(3, context.profile().get(QueryProfile.Metric.EDGE_STEP_ROWS_OUT, 0));
    }
  }

  @Test
  void earlyCompletionFinalizesAndStartsDependentPipeline() {
    try (var tables =
            graph(7)
                .edge("E", 0, 1, 1L)
                .edge("E", 1, 2, 1L)
                .edge("E", 2, 3, 1L)
                .edge("E", 2, 4, 1L)
                .edge("E", 2, 5, 1L)
                .edge("E", 3, 6, 1L)
                .build();
        var scheduler = TaskScheduler.create(2);
        var scope = MemoryScope.create("test", ScopeRole.QUERY)) {
      var operator =
          new RecursiveTestOperator(
              topology(tables, 7), policy(20, 0), new long[] {0, 1}, 5, null, null, null);
      var context =
          context(
              new MemoryGovernor(1 << 24, new MemoryMetrics()),
              scope,
              ExecutionOptions.withThreads(2));
      var rows = execute(plan(operator), context, scheduler);
      assertEquals(5, rows.size());
      assertEquals(List.of(0, 1, 2, 3), operator.reportedLevels);
      assertEquals(4, context.profile().get(QueryProfile.Metric.RECURSIVE_LEVELS, 0));
      assertNoLeaseLeaks(scope);
      assertEquals(List.of(0L, 4L, 3L, 1L), rows.getLast());
      assertNull(context.firstError());
      assertEquals(1, context.profile().get(QueryProfile.Metric.EARLY_COMPLETIONS, 0));
      assertEquals(1, context.profile().get(QueryProfile.Metric.RECURSIVE_SOURCE_RUNS, 0));
    }
  }

  @Test
  void cancellationBetweenSourcesAndDuringDenseBatch() {
    for (boolean between : new boolean[] {false, true})
      try (var tables = graph(3).edge("E", 0, 1, 1L).edge("E", 1, 2, 1L).build();
          var scheduler = TaskScheduler.create(2);
          var scope = MemoryScope.create("test", ScopeRole.QUERY)) {
        AtomicReference<ExecutionContext> active = new AtomicReference<>();
        var operator =
            new RecursiveTestOperator(
                topology(tables, 3),
                policy(20, 0),
                new long[] {0, 1},
                Long.MAX_VALUE,
                null,
                between ? i -> active.get().cancel() : null,
                between ? null : () -> active.get().cancel());
        var context =
            context(
                new MemoryGovernor(1 << 24, new MemoryMetrics()),
                scope,
                ExecutionOptions.withThreads(2));
        active.set(context);
        var error =
            assertThrows(
                QueryExecutionException.class, () -> execute(plan(operator), context, scheduler));
        assertTrue(error.getMessage().contains("LBJ-processor-execution-cancelled"));
        assertEquals(1, context.profile().get(QueryProfile.Metric.RECURSIVE_SOURCE_RUNS, 0));
        assertEquals(
            between ? 3 : 1, context.profile().get(QueryProfile.Metric.RECURSIVE_LEVELS, 0));
      }
  }

  @Test
  @Timeout(70)
  void saturatedPoolMakesProgressWithOrdinaryQueries() throws Exception {
    var callers =
        Executors.newFixedThreadPool(
            24,
            job -> {
              Thread thread = new Thread(job, "recursive-test-caller");
              thread.setDaemon(true);
              return thread;
            });
    AutoCloseable stopCallers =
        () -> {
          callers.shutdownNow();
          if (!callers.awaitTermination(5, TimeUnit.SECONDS))
            throw new AssertionError(threadDump());
        };
    try (var tables =
            graph(6)
                .edge("E", 0, 1, 1L)
                .edge("E", 0, 2, 1L)
                .edge("E", 1, 3, 1L)
                .edge("E", 2, 3, 1L)
                .edge("E", 3, 4, 1L)
                .build();
        var scheduler = TaskScheduler.create(2);
        stopCallers) {
      var topology = topology(tables, 6);
      List<Future<List<List<Long>>>> futures = new ArrayList<>();
      List<List<Long>> expected;
      try (var scope = MemoryScope.create("reference", ScopeRole.QUERY)) {
        expected =
            execute(
                plan(
                    new RecursiveTestOperator(
                        topology, policy(5, 0), new long[] {0}, Long.MAX_VALUE, null, null, null)),
                context(
                    new MemoryGovernor(1 << 24, new MemoryMetrics()),
                    scope,
                    ExecutionOptions.withThreads(4)),
                scheduler);
      }
      for (int q = 0; q < 16; q++)
        futures.add(
            callers.submit(
                () -> {
                  try (var scope = MemoryScope.create("concurrent", ScopeRole.QUERY)) {
                    var operator =
                        new RecursiveTestOperator(
                            topology,
                            policy(5, 0),
                            new long[] {0},
                            Long.MAX_VALUE,
                            null,
                            null,
                            null);
                    return execute(
                        plan(operator),
                        context(
                            new MemoryGovernor(1 << 24, new MemoryMetrics()),
                            scope,
                            ExecutionOptions.withThreads(4)),
                        scheduler);
                  }
                }));
      List<Future<?>> ordinary = new ArrayList<>();
      for (int q = 0; q < 8; q++)
        ordinary.add(
            callers.submit(
                () -> {
                  var source = new NumberSource(0, 20, 20, SelectionForm.ALL, 0, 1, 0, null);
                  var sink = new CountingSink(1, source, new int[] {0}, false, null);
                  var plan = TestPlans.plan(descriptor(1), source, sink);
                  try (var scope = MemoryScope.create("ordinary", ScopeRole.QUERY)) {
                    var context =
                        context(
                            new MemoryGovernor(1 << 24, new MemoryMetrics()),
                            scope,
                            ExecutionOptions.withThreads(4));
                    context.start(plan, null);
                    new Task(plan, plan.pipelines().getFirst(), context).run(scheduler);
                    assertEquals(400, ((CountingSink.Shared) context.sharedState(1)).tuples.get());
                  }
                }));
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
      for (var future : futures) assertEquals(expected, getBeforeDeadline(future, deadline));
      for (var future : ordinary) getBeforeDeadline(future, deadline);
      assertEquals(0, scheduler.queuedJobs());
    }
  }

  private static <T> T getBeforeDeadline(Future<T> future, long deadline) throws Exception {
    try {
      return future.get(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
    } catch (TimeoutException timeout) {
      throw new AssertionError("Concurrent queries exceeded 60 seconds\n" + threadDump(), timeout);
    }
  }

  private static String threadDump() {
    StringBuilder dump = new StringBuilder();
    for (var info :
        java.lang.management.ManagementFactory.getThreadMXBean().dumpAllThreads(true, true)) {
      dump.append(info);
      for (var frame : info.getStackTrace()) dump.append("    at ").append(frame).append('\n');
    }
    return dump.toString();
  }

  static void await(CountDownLatch latch) {
    try {
      assertTrue(latch.await(5, TimeUnit.SECONDS));
    } catch (InterruptedException failure) {
      throw new AssertionError(failure);
    }
  }

  @Test
  @Timeout(15)
  void stuckJobsAreAbandonedWithoutInterruptAndCloseTheirOwnSlots() throws Exception {
    for (boolean finishAtTimeout : new boolean[] {false, true}) {
      CountDownLatch entered = new CountDownLatch(1),
          release = new CountDownLatch(1),
          done = new CountDownLatch(1);
      AtomicBoolean interrupted = new AtomicBoolean();
      try (var tables = graph(1).build();
          var scheduler = TaskScheduler.create(1);
          var scope = MemoryScope.create("stuck", ScopeRole.QUERY);
          var caller = Executors.newSingleThreadExecutor()) {
        var plan =
            plan(
                new RecursiveTestOperator(
                    topology(tables, 1),
                    policy(1, 0),
                    new long[] {0},
                    Long.MAX_VALUE,
                    null,
                    null,
                    null));
        var context =
            context(
                new MemoryGovernor(1 << 24, new MemoryMetrics()),
                scope,
                new ExecutionOptions(1, Duration.ofSeconds(5), Duration.ofMillis(30)));
        context.start(plan, null);
        var runner = new LevelRunner(plan, plan.pipelines().getFirst(), context, scheduler);
        MemoryScope slotScope = runner.worker(0).scope();
        var buffer =
            io.github.semyonsinchenko.ladybug4j.common.vector.ScratchBuffers.allocate(
                64, context.governor(), slotScope);
        var segment = buffer.segment();
        runner.own(
            0,
            () -> {
              buffer.lease().close();
              buffer.owner().close();
            });
        runner.afterJobDone(done::countDown);
        if (finishAtTimeout)
          runner.beforeAbandon(
              () -> {
                release.countDown();
                await(done);
              });
        Future<?> result =
            caller.submit(
                () -> {
                  try (runner) {
                    runner.run(
                        1,
                        slot -> {
                          entered.countDown();
                          await(release);
                          interrupted.set(Thread.currentThread().isInterrupted());
                        });
                  }
                });
        await(entered);
        context.cancel();
        var failure = assertThrows(ExecutionException.class, () -> result.get(3, TimeUnit.SECONDS));
        assertInstanceOf(ExecutionTimeoutException.class, failure.getCause());
        assertTrue(failure.getCause().getMessage().contains("pipeline 0"));
        assertEquals(finishAtTimeout, slotScope.isClosed());
        release.countDown();
        await(done);
        assertTrue(slotScope.isClosed());
        assertFalse(interrupted.get());
        assertThrows(
            IllegalStateException.class,
            () -> segment.get(java.lang.foreign.ValueLayout.JAVA_BYTE, 0));
      } finally {
        release.countDown();
      }
    }
  }

  @Test
  @Timeout(15)
  void queuedAbandonmentAndSchedulerClosureHaveBoundedCleanup() throws Exception {
    CountDownLatch release = new CountDownLatch(1), occupied = new CountDownLatch(1);
    try (var tables = graph(1).build();
        var scheduler = TaskScheduler.create(1);
        var scope = MemoryScope.create("queued", ScopeRole.QUERY)) {
      Future<?> blocker =
          scheduler.submit(
              () -> {
                occupied.countDown();
                await(release);
                return null;
              });
      await(occupied);
      var plan =
          plan(
              new RecursiveTestOperator(
                  topology(tables, 1),
                  policy(1, 0),
                  new long[] {0},
                  Long.MAX_VALUE,
                  null,
                  null,
                  null));
      var context =
          context(
              new MemoryGovernor(1 << 24, new MemoryMetrics()),
              scope,
              new ExecutionOptions(1, Duration.ofMillis(20), Duration.ofMillis(20)));
      context.start(plan, null);
      var runner = new LevelRunner(plan, plan.pipelines().getFirst(), context, scheduler);
      MemoryScope slot = runner.worker(0).scope();
      AtomicInteger calls = new AtomicInteger();
      assertThrows(
          ExecutionTimeoutException.class, () -> runner.run(1, s -> calls.incrementAndGet()));
      runner.close();
      assertFalse(slot.isClosed());
      assertEquals(0, calls.get());
      scope.close();
      assertTrue(slot.isClosed());
      release.countDown();
      blocker.get(3, TimeUnit.SECONDS);
    } finally {
      release.countDown();
    }
    try (var tables = graph(1).build();
        var scheduler = TaskScheduler.create(1);
        var scope = MemoryScope.create("closing", ScopeRole.QUERY)) {
      var plan =
          plan(
              new RecursiveTestOperator(
                  topology(tables, 1),
                  policy(1, 0),
                  new long[] {0},
                  Long.MAX_VALUE,
                  null,
                  null,
                  null));
      var context =
          context(
              new MemoryGovernor(1 << 24, new MemoryMetrics()),
              scope,
              ExecutionOptions.withThreads(2));
      context.start(plan, null);
      CountDownLatch first = new CountDownLatch(1);
      AtomicInteger submits = new AtomicInteger();
      scheduler.beforeEachSubmit(
          () -> {
            if (submits.incrementAndGet() == 2) {
              await(first);
              scheduler.close(Duration.ZERO);
            }
          });
      try (var runner = new LevelRunner(plan, plan.pipelines().getFirst(), context, scheduler)) {
        QueryExecutionException failure =
            assertThrows(
                QueryExecutionException.class,
                () ->
                    runner.run(
                        2,
                        s -> {
                          first.countDown();
                          while (!context.isCancelled()) Thread.onSpinWait();
                        }));
        assertTrue(failure.getMessage().contains("LBJ-processor-execution-cancelled"));
        assertEquals(QueryExecutionException.NO_OPERATOR, failure.operatorId());
      }
    }
  }

  @Test
  void sparseCoordinatorObservesQueryDeadlineWithoutAJoin() {
    try (var tables = graph(2).edge("E", 0, 1, 1L).build();
        var scheduler = TaskScheduler.create(1);
        var scope = MemoryScope.create("inline-timeout", ScopeRole.QUERY)) {
      AtomicReference<ExecutionContext> active = new AtomicReference<>();
      var operator =
          new RecursiveTestOperator(
              topology(tables, 2),
              policy(100, 1000),
              new long[] {0},
              Long.MAX_VALUE,
              null,
              null,
              () -> {
                while (active.get().remainingNanos() > 0)
                  java.util.concurrent.locks.LockSupport.parkNanos(active.get().remainingNanos());
              });
      var context =
          context(
              new MemoryGovernor(1 << 24, new MemoryMetrics()),
              scope,
              new ExecutionOptions(1, Duration.ofMillis(30), Duration.ofMillis(30)));
      active.set(context);
      var error =
          assertThrows(
              QueryExecutionException.class, () -> execute(plan(operator), context, scheduler));
      assertTrue(error.getMessage().contains("LBJ-processor-execution-timeout"));
      assertEquals(0, context.profile().get(QueryProfile.Metric.LEVELS_DISPATCHED, 0));
    }
  }

  @Test
  void denseChecksUseWorkerLocalProfiles() {
    try (var tables = graph(1).build();
        var scheduler = TaskScheduler.create(4);
        var scope = MemoryScope.create("slot-profiles", ScopeRole.QUERY)) {
      var plan =
          plan(
              new RecursiveTestOperator(
                  topology(tables, 1),
                  policy(1, 0),
                  new long[] {0},
                  Long.MAX_VALUE,
                  null,
                  null,
                  null));
      var context =
          context(
              new MemoryGovernor(1 << 24, new MemoryMetrics()),
              scope,
              ExecutionOptions.withThreads(4));
      context.start(plan, null);
      try (var runner = new LevelRunner(plan, plan.pipelines().getFirst(), context, scheduler)) {
        runner.run(
            4,
            slot -> {
              for (int i = 0; i < 10000; i++) assertFalse(runner.control(slot).stopRequested());
            });
        assertEquals(40004, context.profile().get(QueryProfile.Metric.CANCELLATION_CHECKS, 0));
      }
    }
  }

  static void assertNoLeaseLeaks(MemoryScope scope) {
    assertEquals(0, scope.registeredLeases(), scope.name());
    for (MemoryScope child : scope.children()) assertNoLeaseLeaks(child);
  }

  @Test
  void emptyPhysicalPlanHasADeterministicValidationError() {
    assertTrue(
        assertThrows(
                IllegalArgumentException.class,
                () -> new PhysicalPlan(null, List.of(), List.of(), List.of()))
            .getMessage()
            .contains("pipeline"));
  }

  @Test
  void recursiveLevelJfrEventsDescribeEveryReportedFrontier(
      @org.junit.jupiter.api.io.TempDir java.nio.file.Path directory) throws Exception {
    try (var tables = graph(3).edge("E", 0, 1, 1L).edge("E", 0, 2, 1L).edge("E", 1, 2, 1L).build();
        var scheduler = TaskScheduler.create(2);
        var scope = MemoryScope.create("jfr", ScopeRole.QUERY);
        var recording = new jdk.jfr.Recording()) {
      recording.enable("ladybug4j.RecursiveLevel");
      recording.start();
      var operator =
          new RecursiveTestOperator(
              topology(tables, 3), policy(2, 1), new long[] {0}, Long.MAX_VALUE, null, null, null);
      var context =
          context(
              new MemoryGovernor(1 << 24, new MemoryMetrics()),
              scope,
              ExecutionOptions.withThreads(2));
      execute(plan(operator), context, scheduler);
      recording.stop();
      var output = directory.resolve("levels.jfr");
      recording.dump(output);
      var events =
          jdk.jfr.consumer.RecordingFile.readAllEvents(output).stream()
              .filter(event -> event.getEventType().getName().equals("ladybug4j.RecursiveLevel"))
              .toList();
      assertEquals(3, events.size());
      for (int i = 0; i < events.size(); i++) {
        var event = events.get(i);
        assertEquals(i, event.getInt("level"));
        assertEquals(operator.frontierCounts.get(i).longValue(), event.getLong("entries"));
        assertEquals(context.executionId(), event.getLong("executionId"));
        assertEquals(0, event.getInt("operatorId"));
        assertEquals(0, event.getInt("pipelineId"));
        assertEquals(Thread.currentThread().threadId(), event.getThread().getJavaThreadId());
      }
    }
  }

  @Test
  @Timeout(15)
  void stuckFrontierJobThroughTaskStartsNoFurtherLevel() throws Exception {
    CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
    AtomicBoolean interrupted = new AtomicBoolean();
    try (var tables = graph(2).edge("E", 0, 1, 1L).build();
        var scheduler = TaskScheduler.create(1);
        var scope = MemoryScope.create("stuck-frontier", ScopeRole.QUERY);
        var caller = Executors.newSingleThreadExecutor()) {
      var operator =
          new RecursiveTestOperator(
              topology(tables, 2),
              policy(20, 0),
              new long[] {0, 1},
              Long.MAX_VALUE,
              null,
              null,
              () -> {
                entered.countDown();
                await(release);
                interrupted.set(Thread.currentThread().isInterrupted());
              });
      var plan = plan(operator);
      var context =
          context(
              new MemoryGovernor(1 << 24, new MemoryMetrics()),
              scope,
              new ExecutionOptions(1, Duration.ofSeconds(5), Duration.ofMillis(30)));
      context.start(plan, null);
      Future<?> task =
          caller.submit(() -> new Task(plan, plan.pipelines().getFirst(), context).run(scheduler));
      await(entered);
      context.cancel();
      var failed = assertThrows(ExecutionException.class, () -> task.get(3, TimeUnit.SECONDS));
      var cancelled = assertInstanceOf(QueryExecutionException.class, failed.getCause());
      assertEquals(QueryExecutionException.CANCELLED, cancelled.diagnosticId());
      assertEquals(1, cancelled.getSuppressed().length);
      assertInstanceOf(ExecutionTimeoutException.class, cancelled.getSuppressed()[0]);
      assertEquals(List.of(0), operator.reportedLevels);
      release.countDown();
      scheduler.submit(() -> null).get(3, TimeUnit.SECONDS);
      assertFalse(interrupted.get());
      assertEquals(List.of(0), operator.reportedLevels);
      context.sharedState(0).close();
      assertNoLeaseLeaks(scope);
      assertDoesNotThrow(scope::close);
    } finally {
      release.countDown();
    }
  }

  @Test
  void failedIterationStillRecordsJoinedCpu() {
    try (var tables = graph(2).edge("E", 0, 1, 1L).build();
        var scheduler = TaskScheduler.create(1);
        var scope = MemoryScope.create("failed-cpu", ScopeRole.QUERY)) {
      var operator =
          new RecursiveTestOperator(
              topology(tables, 2),
              policy(20, 0),
              new long[] {0},
              Long.MAX_VALUE,
              null,
              null,
              () -> {
                throw new IllegalStateException("batch failure");
              });
      var plan = plan(operator);
      var context =
          context(
              new MemoryGovernor(1 << 24, new MemoryMetrics()),
              scope,
              ExecutionOptions.withThreads(1));
      context.start(plan, null);
      assertThrows(
          QueryExecutionException.class,
          () -> new Task(plan, plan.pipelines().getFirst(), context).run(scheduler));
      assertTrue(context.profile().pipelineCpuNanos(0) > 0);
      context.sharedState(0).close();
      assertNoLeaseLeaks(scope);
    }
  }
}
