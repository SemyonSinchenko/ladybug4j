package io.github.semyonsinchenko.ladybug4j.processor;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription;
import io.github.semyonsinchenko.ladybug4j.graph.PathSemantic;
import io.github.semyonsinchenko.ladybug4j.graph.RecursiveGraph;
import io.github.semyonsinchenko.ladybug4j.processor.accumulate.FactorizedTableScan;
import io.github.semyonsinchenko.ladybug4j.processor.recursive.RecursiveExtend;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultCollector;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeTableSource;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Cleanup and allocation of the production recursive extend: cancellation during enumeration, a
 * denied memory reservation, early stream close, a failing edge step, and warmed steady-state
 * {@code ThreadMXBean} allocation on the coordinator and the workers.
 */
class RecursiveExtendCleanupTest {

  private static final List<VectorLayout> LAYOUTS =
      List.of(
          VectorLayout.internalId(false),
          VectorLayout.internalId(false),
          VectorLayout.fixedWidth(8, false));
  private static final List<String> NAMES = List.of("a._ID", "b._ID", "r._LENGTH");

  private static TestCatalog schema() {
    return new TestCatalog()
        .node("N", "id", property("id", LogicalTypeId.INT64))
        .rel(
            "E",
            "N",
            "N",
            TestCatalog.StoredDirections.FWD,
            TestCatalog.Multiplicity.MANY,
            TestCatalog.Multiplicity.MANY);
  }

  private static InMemoryTables dense() {
    int nodes = 1400;
    Object[] ids = new Object[nodes];
    for (int i = 0; i < nodes; i++) ids[i] = (long) i;
    InMemoryTables.Builder builder = InMemoryTables.builder(schema()).column("N", "id", ids);
    for (int i = 1; i < nodes; i++) builder.edge("E", 0, i);
    return builder.build();
  }

  private static InMemoryTables layered() {
    int nodes = 400;
    Object[] ids = new Object[nodes];
    for (int i = 0; i < nodes; i++) ids[i] = (long) i;
    InMemoryTables.Builder builder = InMemoryTables.builder(schema()).column("N", "id", ids);
    for (int i = 0; i + 1 < nodes; i++) {
      builder.edge("E", i, i + 1);
      builder.edge("E", i, (i * 7 + 3) % nodes);
    }
    return builder.build();
  }

  // -------------------------------------------------------------------------------------------

  @Test
  @Timeout(60)
  void cancellationDuringEnumerationLeavesNoLease() throws Exception {
    try (InMemoryTables tables = layered()) {
      Fixture fixture = fixture(tables, 1, 25, true, PathSemantic.TRAIL, Long.MAX_VALUE, 1L << 30);
      ExecutorService caller = Executors.newSingleThreadExecutor();
      try {
        Future<?> query =
            caller.submit(
                () -> {
                  try (TaskScheduler scheduler = TaskScheduler.create(1);
                      ResultBatches.Drained result =
                          ResultBatches.execute(scheduler, fixture.plan, fixture.context)) {
                    return result.rowCount();
                  }
                });
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (fixture.context.profile() == null && System.nanoTime() < deadline) {
          Thread.onSpinWait();
        }
        Thread.sleep(50);
        fixture.context.cancel();
        ExecutionException failure =
            assertThrows(ExecutionException.class, () -> query.get(30, TimeUnit.SECONDS));
        assertTrue(
            failure.getCause().getMessage().contains("LBJ-processor-execution-cancelled"),
            failure.getCause().getMessage());
        fixture.close();
        assertEquals(0, fixture.governor.outstandingBytes(), "governor bytes after cancellation");
        IterativePipelineTest.assertNoLeaseLeaks(fixture.scope);
      } finally {
        caller.shutdownNow();
      }
    }
  }

  @Test
  @Timeout(60)
  void cancellationDuringSourceParallelWalkLeavesNoLease() throws Exception {
    try (InMemoryTables tables = layered()) {
      Fixture fixture =
          fixture(
              tables,
              1,
              25,
              false,
              PathSemantic.WALK,
              Long.MAX_VALUE,
              1L << 30,
              null,
              ExecutionOptions.withThreads(4).withParallelWalkSources(true));
      ExecutorService caller = Executors.newSingleThreadExecutor();
      try {
        Future<?> query =
            caller.submit(
                () -> {
                  try (TaskScheduler scheduler = TaskScheduler.create(4);
                      ResultBatches.Drained result =
                          ResultBatches.execute(scheduler, fixture.plan, fixture.context)) {
                    return result.rowCount();
                  }
                });
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (fixture.context.profile() == null && System.nanoTime() < deadline) {
          Thread.onSpinWait();
        }
        Thread.sleep(50);
        fixture.context.cancel();
        ExecutionException failure =
            assertThrows(ExecutionException.class, () -> query.get(30, TimeUnit.SECONDS));
        assertTrue(
            failure.getCause().getMessage().contains("LBJ-processor-execution-cancelled"),
            failure.getCause().getMessage());
        assertEquals(
            1,
            fixture.context.profile().get(QueryProfile.Metric.PARALLEL_SOURCE_WALKS, 0),
            "the walk ran its sources in parallel");
        fixture.close();
        assertEquals(0, fixture.governor.outstandingBytes(), "governor bytes after cancellation");
        IterativePipelineTest.assertNoLeaseLeaks(fixture.scope);
      } finally {
        caller.shutdownNow();
      }
    }
  }

  @Test
  @Timeout(60)
  void deniedReservationFailsWithTheManagedMemoryError() {
    try (InMemoryTables tables = dense()) {
      Fixture fixture = fixture(tables, 1, 2, false, PathSemantic.WALK, Long.MAX_VALUE, 120_000);
      try (TaskScheduler scheduler = TaskScheduler.create(1)) {
        QueryExecutionException failure =
            assertThrows(
                QueryExecutionException.class,
                () -> ResultBatches.execute(scheduler, fixture.plan, fixture.context));
        assertTrue(
            failure.getMessage().contains("LBJ-processor-memory-limit")
                || (failure.getCause() != null
                    && failure.getCause().getMessage() != null
                    && failure.getCause().getMessage().contains("LBJ-processor-memory-limit")),
            failure.getMessage());
      }
      fixture.close();
      assertEquals(0, fixture.governor.outstandingBytes(), "governor bytes after memory denial");
      IterativePipelineTest.assertNoLeaseLeaks(fixture.scope);
    }
  }

  @Test
  @Timeout(60)
  void earlyStreamCloseLeavesNoLeaseOrGovernorByte() {
    try (InMemoryTables tables = dense()) {
      Fixture fixture = fixture(tables, 1, 2, false, PathSemantic.WALK, Long.MAX_VALUE, 1L << 30);
      try (TaskScheduler scheduler = TaskScheduler.create(2);
          ResultBatches.Stream stream =
              ResultBatches.start(scheduler, fixture.plan, fixture.context)) {
        assertNotNull(stream.stream().next());
      }
      fixture.close();
      assertEquals(0, fixture.governor.outstandingBytes(), "governor bytes after early close");
      IterativePipelineTest.assertNoLeaseLeaks(fixture.scope);
    }
  }

  @Test
  @Timeout(60)
  void failureInTheEdgeStepFailsTheQuery() {
    try (InMemoryTables tables = dense()) {
      Fixture fixture =
          fixture(
              tables,
              1,
              2,
              false,
              PathSemantic.WALK,
              Long.MAX_VALUE,
              1L << 30,
              TestPlans.ref(LogicalTypeId.INT64, 0, 99));
      try (TaskScheduler scheduler = TaskScheduler.create(1)) {
        QueryExecutionException failure =
            assertThrows(
                QueryExecutionException.class,
                () -> ResultBatches.execute(scheduler, fixture.plan, fixture.context));
        assertFalse(failure.getMessage().contains("LBJ-processor-memory-limit"));
      }
      fixture.close();
      assertEquals(0, fixture.governor.outstandingBytes());
    }
  }

  /**
   * Documented steady-state allowance of the warmed operator (the processor spec "Recursive extend
   * allocation"): one small object graph per source run and per output batch. The values are well
   * below one primitive object per row or per path, so a per-row allocation fails the bound.
   */
  private static final long COORDINATOR_BYTES_PER_SOURCE_RUN = 256;

  private static final long COORDINATOR_BYTES_PER_OUTPUT_BATCH = 8_192;

  /** The runtime's documented per-submitted-job shell allowance (FrontierRuntime Javadoc). */
  private static final long WORKER_BYTES_PER_JOB = 1_024;

  private static final long WORKER_BYTES_PER_OUTPUT_BATCH = 8_192;

  /**
   * 1000 source nodes, each with 100 outgoing edges to its own targets, so one warmed run emits 100
   * rows per source (100 000 rows, about 49 output batches) and would spend megabytes on one object
   * per row or per path.
   */
  private static InMemoryTables wide() {
    return wide(1000);
  }

  private static InMemoryTables wide(int sources) {
    int fanout = 100;
    int nodes = sources + fanout;
    Object[] ids = new Object[nodes];
    for (int i = 0; i < nodes; i++) ids[i] = (long) i;
    InMemoryTables.Builder builder = InMemoryTables.builder(schema()).column("N", "id", ids);
    for (int source = 0; source < sources; source++) {
      for (int target = 0; target < fanout; target++) {
        builder.edge("E", source, sources + target);
      }
    }
    return builder.build();
  }

  @Tag("allocation")
  @Test
  @Timeout(180)
  void warmedCoordinatorRunAllocatesAConstantPerSourceAndBatch() {
    try (InMemoryTables tables = wide()) {
      Fixture fixture = fixture(tables, 1, 1, false, PathSemantic.WALK, Long.MAX_VALUE, 1L << 30);
      com.sun.management.ThreadMXBean threads =
          (com.sun.management.ThreadMXBean)
              java.lang.management.ManagementFactory.getThreadMXBean();
      // Warm the plan once.
      try (TaskScheduler scheduler = TaskScheduler.create(1)) {
        try (ResultBatches.Drained ignored =
            ResultBatches.execute(scheduler, fixture.plan, fixture.context)) {
          // Warm-up execution.
        }
      }
      Fixture second = fixture(tables, 1, 1, false, PathSemantic.WALK, Long.MAX_VALUE, 1L << 30);
      long before = threads.getCurrentThreadAllocatedBytes();
      long rows;
      try (TaskScheduler scheduler = TaskScheduler.create(1)) {
        try (ResultBatches.Drained result =
            ResultBatches.execute(scheduler, second.plan, second.context)) {
          rows = result.rowCount();
        }
      }
      long allocated = threads.getCurrentThreadAllocatedBytes() - before;
      long sources = 1000;
      long batches = (rows + Limits.DEFAULT_VECTOR_CAPACITY - 1) / Limits.DEFAULT_VECTOR_CAPACITY;
      long budget =
          sources * COORDINATOR_BYTES_PER_SOURCE_RUN + batches * COORDINATOR_BYTES_PER_OUTPUT_BATCH;
      assertTrue(rows >= 100_000, "the warmed query produced 100 rows per source, got " + rows);
      assertTrue(
          allocated <= budget,
          "coordinator allocated "
              + allocated
              + " bytes for "
              + sources
              + " sources and "
              + batches
              + " batches; budget "
              + budget);
      second.close();
      fixture.close();
    }
  }

  /**
   * A 1000-node ring reached from node 0 in one hop: every level holds 999 entries, so ten dense
   * levels dispatch ten rounds and one per-edge object would allocate far more than the budget.
   */
  private static InMemoryTables ring() {
    int nodes = 1000;
    Object[] ids = new Object[nodes];
    for (int i = 0; i < nodes; i++) ids[i] = (long) i;
    InMemoryTables.Builder builder = InMemoryTables.builder(schema()).column("N", "id", ids);
    for (int target = 1; target < nodes; target++) {
      builder.edge("E", 0, target);
      builder.edge("E", target, (target + 1) % nodes);
    }
    return builder.build();
  }

  @Test
  @Timeout(180)
  void warmedWorkersAllocateAConstantPerBatch() {
    try (InMemoryTables tables = ring()) {
      Fixture fixture = fixture(tables, 1, 10, false, PathSemantic.WALK, Long.MAX_VALUE, 1L << 30);
      try (TaskScheduler scheduler = TaskScheduler.create(2)) {
        // Warm the dense levels once.
        try (ResultBatches.Drained ignored =
            ResultBatches.execute(scheduler, fixture.plan, fixture.context)) {
          // Warm-up execution.
        }
        Fixture second = fixture(tables, 1, 10, false, PathSemantic.WALK, Long.MAX_VALUE, 1L << 30);
        long before = scheduler.workerAllocatedBytes();
        long rows;
        try (ResultBatches.Drained result =
            ResultBatches.execute(scheduler, second.plan, second.context)) {
          rows = result.rowCount();
        }
        long allocated = scheduler.workerAllocatedBytes() - before;
        long sources = 1;
        long batches = (rows + Limits.DEFAULT_VECTOR_CAPACITY - 1) / Limits.DEFAULT_VECTOR_CAPACITY;
        // Each dense level submits one expand and one apply job per slot.
        long jobs = 2L * 2 * 10;
        long budget =
            sources * COORDINATOR_BYTES_PER_SOURCE_RUN
                + batches * WORKER_BYTES_PER_OUTPUT_BATCH
                + jobs * WORKER_BYTES_PER_JOB;
        assertTrue(
            rows > 9000, "the dense levels produced about ten levels of 999 rows, got " + rows);
        assertTrue(
            allocated <= budget,
            "workers allocated "
                + allocated
                + " bytes for "
                + rows
                + " rows in "
                + batches
                + " batches; budget "
                + budget);
        second.close();
      }
      fixture.close();
    }
  }

  /**
   * Rounds that measure the growth of a source-parallel walk; the smallest growth counts, as in the
   * shared allocation-budget helper, so a round that met a JIT deoptimization does not fail it.
   */
  private static final int PARALLEL_WALK_ROUNDS = 5;

  @Tag("allocation")
  @Test
  @Timeout(300)
  void warmedSourceParallelWalkAllocatesAConstantPerSourceAndBatch() {
    int slots = 4;
    ExecutionOptions options = ExecutionOptions.withThreads(slots).withParallelWalkSources(true);
    try (InMemoryTables small = wide(1000);
        InMemoryTables large = wide(2000);
        TaskScheduler scheduler = TaskScheduler.create(slots)) {
      // Per-query and per-slot setup is the same for both sizes and cancels out in the growth.
      for (int warmUp = 0; warmUp < 3; warmUp++) {
        parallelWalkAllocation(scheduler, small, options);
        parallelWalkAllocation(scheduler, large, options);
      }
      long smallest = Long.MAX_VALUE;
      StringBuilder rounds = new StringBuilder();
      for (int round = 0; round < PARALLEL_WALK_ROUNDS; round++) {
        long growth =
            parallelWalkAllocation(scheduler, large, options)
                - parallelWalkAllocation(scheduler, small, options);
        smallest = Math.min(smallest, growth);
        rounds.append(' ').append(growth);
      }
      long extraSources = 1000;
      long extraBatches =
          (100L * extraSources + Limits.DEFAULT_VECTOR_CAPACITY - 1)
              / Limits.DEFAULT_VECTOR_CAPACITY;
      long budget =
          extraSources * COORDINATOR_BYTES_PER_SOURCE_RUN
              + extraBatches * WORKER_BYTES_PER_OUTPUT_BATCH;
      assertTrue(
          smallest <= budget,
          "1000 extra sources and "
              + extraBatches
              + " extra batches of a source-parallel walk on "
              + slots
              + " slots allocated, per round,"
              + rounds
              + " bytes; budget "
              + budget);
    }
  }

  /**
   * Runs one warmed source-parallel walk of {@code tables} and returns the heap bytes the calling
   * thread and the scheduler's workers allocated.
   */
  private static long parallelWalkAllocation(
      TaskScheduler scheduler, InMemoryTables tables, ExecutionOptions options) {
    com.sun.management.ThreadMXBean threads =
        (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
    Fixture fixture =
        fixture(tables, 1, 1, false, PathSemantic.WALK, Long.MAX_VALUE, 1L << 30, null, options);
    long before = scheduler.workerAllocatedBytes() + threads.getCurrentThreadAllocatedBytes();
    long rows;
    try (ResultBatches.Drained result =
        ResultBatches.execute(scheduler, fixture.plan, fixture.context)) {
      rows = result.rowCount();
    }
    long allocated =
        scheduler.workerAllocatedBytes() + threads.getCurrentThreadAllocatedBytes() - before;
    long walks = fixture.context.profile().get(QueryProfile.Metric.PARALLEL_SOURCE_WALKS, 0);
    fixture.close();
    assertEquals(100L * (tables.nodeTable("N").cardinality() - 100), rows, "100 rows per source");
    assertEquals(1, walks, "the walk ran its sources in parallel");
    return allocated;
  }

  // -------------------------------------------------------------------------------------------

  private static final class Fixture implements AutoCloseable {
    final PhysicalPlan plan;
    final ExecutionContext context;
    final MemoryScope scope;
    final MemoryGovernor governor;
    private boolean closed;

    Fixture(
        PhysicalPlan plan, ExecutionContext context, MemoryScope scope, MemoryGovernor governor) {
      this.plan = plan;
      this.context = context;
      this.scope = scope;
      this.governor = governor;
    }

    @Override
    public void close() {
      if (closed) return;
      closed = true;
      scope.close();
      governor.close();
    }
  }

  private static Fixture fixture(
      InMemoryTables tables,
      int lowerBound,
      int upperBound,
      boolean recording,
      PathSemantic semantic,
      long limit,
      long governorLimit) {
    return fixture(tables, lowerBound, upperBound, recording, semantic, limit, governorLimit, null);
  }

  private static Fixture fixture(
      InMemoryTables tables,
      int lowerBound,
      int upperBound,
      boolean recording,
      PathSemantic semantic,
      long limit,
      long governorLimit,
      ExpressionDescription predicate) {
    return fixture(
        tables,
        lowerBound,
        upperBound,
        recording,
        semantic,
        limit,
        governorLimit,
        predicate,
        ExecutionOptions.withThreads(1));
  }

  private static Fixture fixture(
      InMemoryTables tables,
      int lowerBound,
      int upperBound,
      boolean recording,
      PathSemantic semantic,
      long limit,
      long governorLimit,
      ExpressionDescription predicate,
      ExecutionOptions options) {
    NodeTableSource node = tables.nodeTable("N");
    List<Integer> columns = new ArrayList<>();
    columns.add(0);
    if (recording) columns.add(1);
    if (predicate != null && tables.relTable("E").columnCount() > 2) columns.add(2);
    RecursiveGraph graph =
        new RecursiveGraph(
            List.of(new RecursiveGraph.NodeExtent(node.tableId(), node.cardinality() - 1)),
            List.of(
                new RecursiveGraph.RelStep(
                    tables.relTable("E"), List.of(RelDirection.FWD), 0, 0, columns)));
    RecursiveExtend recursive =
        new RecursiveExtend(
            0,
            graph,
            new NodeTableSource[] {node},
            new long[] {node.tableId()},
            new long[] {node.tableId()},
            lowerBound,
            upperBound,
            limit,
            recording,
            recording,
            false,
            false,
            false,
            semantic,
            new ExpressionDescription[] {predicate},
            NAMES,
            LAYOUTS,
            "cleanup fixture");
    FactorizedTableScan scan = new FactorizedTableScan(1, recursive, 0, new int[] {0});
    ResultCollector collector =
        new ResultCollector(
            2,
            scan,
            true,
            NAMES,
            List.of(LogicalTypeId.INTERNAL_ID, LogicalTypeId.INTERNAL_ID, LogicalTypeId.INT64),
            List.of(new DataPos(0, 0), new DataPos(0, 1), new DataPos(0, 2)),
            new int[] {0},
            TestPlans.descriptor(3));
    Pipeline iterative =
        new Pipeline(
            0, List.of(recursive), List.of(), new ResultSetDescriptor(List.of()), List.of());
    Pipeline probe =
        new Pipeline(
            1, List.of(scan, collector), List.of(iterative), TestPlans.descriptor(3), List.of());
    PhysicalPlan plan =
        new PhysicalPlan(
            collector,
            List.of(iterative, probe),
            TestPlans.byId(List.of(recursive, scan, collector)),
            NAMES);
    MemoryScope scope = MemoryScope.create("recursive-cleanup", ScopeRole.QUERY);
    MemoryGovernor governor = new MemoryGovernor(governorLimit, new MemoryMetrics());
    ExecutionContext context = TestPlans.context(governor, scope, options);
    return new Fixture(plan, context, scope, governor);
  }
}
