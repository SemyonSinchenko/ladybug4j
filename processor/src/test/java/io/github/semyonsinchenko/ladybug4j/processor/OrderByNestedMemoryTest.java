package io.github.semyonsinchenko.ladybug4j.processor;

import static io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues.list;
import static io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues.struct;
import static io.github.semyonsinchenko.ladybug4j.processor.OrderByNestedPlans.row;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryLimitExceededException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.memory.accounting.MemoryLeakException;
import io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType.StructField;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.NestedVectors;
import io.github.semyonsinchenko.ladybug4j.function.row.ValueForm;
import io.github.semyonsinchenko.ladybug4j.processor.OrderByNestedPlans.Batch;
import io.github.semyonsinchenko.ladybug4j.processor.OrderByNestedPlans.ChunkSpec;
import io.github.semyonsinchenko.ladybug4j.processor.OrderByNestedPlans.Key;
import io.github.semyonsinchenko.ladybug4j.processor.OrderByNestedPlans.Outcome;
import io.github.semyonsinchenko.ladybug4j.processor.OrderByNestedPlans.Source;
import io.github.semyonsinchenko.ladybug4j.processor.sort.OrderKeys;
import io.github.semyonsinchenko.ladybug4j.processor.sort.SortRun;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Nested sort cleanup and allocation (order-by scenarios "Top-k reduction releases children" and
 * "Sort memory denial"): a top-k reduction and the combine compaction release the discarded runs'
 * nested child stores, child-store growth over the limit raises the managed memory diagnostic,
 * cancellation while appending, sorting, and merging nested runs returns every byte, and
 * steady-state batches with nested payloads stay within the shell budget.
 */
@Timeout(600)
class OrderByNestedMemoryTest {

  private static final LogicalType INT64 = LogicalType.INT64;
  private static final LogicalType STRING = LogicalType.STRING;

  /** A list of structs carrying long strings: almost every stored byte is a descendant. */
  private static final LogicalType WIDE =
      LogicalType.list(
          LogicalType.struct(
              List.of(new StructField("n", INT64), new StructField("text", STRING))));

  private static final LogicalType UNION_I_S =
      LogicalType.union(List.of(new StructField("i", INT64), new StructField("s", STRING)));

  private static Object wideValue(long n, int elements) {
    if (n % 17 == 0) {
      return null;
    }
    Object[] values = new Object[elements];
    for (int e = 0; e < elements; e++) {
      values[e] = struct(n + e, e == 1 ? null : "padding-padding-padding-padding-" + n + "-" + e);
    }
    return list(values);
  }

  /** {@code batches} batches of {@code rows} rows: a pseudo-random key and a wide payload. */
  private static List<Batch> wide(int batches, int rows, int elements) {
    List<Batch> list = new ArrayList<>();
    for (int b = 0; b < batches; b++) {
      Object[][] data = new Object[rows][];
      for (int i = 0; i < rows; i++) {
        long n = (long) b * rows + i;
        data[i] = row((n * 2_654_435_761L) % 1_000_003, wideValue(n, elements));
      }
      list.add(Batch.of(data));
    }
    return list;
  }

  private static final List<ChunkSpec> WIDE_CHUNKS = List.of(ChunkSpec.unflat(INT64, WIDE));

  private static void assertNoLeakReport(Throwable failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      assertFalse(cause instanceof MemoryLeakException, failure.toString());
      for (Throwable suppressed : cause.getSuppressed()) {
        assertNoLeakReport(suppressed);
      }
    }
  }

  private static boolean causedBy(Throwable failure, Class<? extends Throwable> type) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (type.isInstance(cause)) {
        return true;
      }
    }
    return false;
  }

  /** Runs a failing plan; {@link OrderByNestedPlans#run} checks the baselines on failure too. */
  private static QueryExecutionException fail(
      PhysicalPlan plan, ExecutionOptions options, MemoryGovernor governor) {
    QueryExecutionException failure =
        assertThrows(
            QueryExecutionException.class, () -> OrderByNestedPlans.run(plan, options, governor));
    assertNoLeakReport(failure);
    return failure;
  }

  // ---------------------------------------------------------------------------------------------
  // Top-k reduction and compaction release the discarded child stores.

  @Test
  void repeatedTopKReductionsKeepNestedStateBoundedAndReleaseDiscardedChildren() {
    MemoryGovernor governor = new MemoryGovernor(1L << 32, new MemoryMetrics());
    // Every batch orders before the previous ones, so no row fails the boundary filter and the
    // run reduces about every five batches.
    List<Batch> batches = new ArrayList<>();
    for (int b = 0; b < 40; b++) {
      Object[][] data = new Object[2048][];
      for (int i = 0; i < data.length; i++) {
        long n = (long) b * data.length + i;
        data[i] = row((40L - b) * 10_000 + (i * 7919L) % 2048, wideValue(n, 4));
      }
      batches.add(Batch.of(data));
    }
    long[] peak = new long[2];
    long[] reductions = new long[2];
    int[] totals = {8, 40};
    for (int i = 0; i < totals.length; i++) {
      Outcome outcome =
          OrderByNestedPlans.run(
              OrderByNestedPlans.topK(
                  new Source(WIDE_CHUNKS, batches.subList(0, totals[i])), 0, 10, Key.asc(0, 0)),
              // Pins the default capacity: the reductions follow its five-vector threshold.
              ExecutionOptions.withThreads(1).withVectorCapacity(Limits.DEFAULT_VECTOR_CAPACITY),
              governor);
      peak[i] = outcome.profile().get(QueryProfile.Metric.ORDER_BY_STATE_BYTES, 1);
      reductions[i] = outcome.profile().get(QueryProfile.Metric.TOP_K_REDUCTIONS, 1);
      assertEquals(10, outcome.tuples().size());
    }
    assertTrue(reductions[1] > reductions[0], "reductions " + reductions[0] + ", " + reductions[1]);
    // Five times the input reduces several times more, and the state never holds more than one
    // threshold run of children: the discarded runs' child stores were released.
    assertTrue(
        peak[1] <= peak[0] + peak[0] / 4,
        "peak state bytes " + peak[1] + " for 40 batches, " + peak[0] + " for 8");
    assertEquals(0, governor.outstandingBytes());
  }

  /**
   * One batch chunk of {@code n} rows: an INT64 key {@code keys[i]} and the {@code type} values.
   */
  private static DataChunk input(
      long[] keys,
      LogicalType type,
      List<Object> values,
      MemoryGovernor governor,
      MemoryScope scope) {
    DataChunk chunk = DataChunk.create(keys.length, governor, scope);
    ValueVector key =
        ValueVector.allocate(
            VectorLayout.fixedWidth(8, true), keys.length, chunk.state(), governor, scope);
    chunk.setVector(0, key);
    chunk.setVector(1, NestedTestValues.vector(type, values, chunk.state(), governor, scope));
    VectorView out = key.openWriteView(0, keys.length);
    for (int i = 0; i < keys.length; i++) {
      out.setValid(i);
      out.setLong(i, keys[i]);
    }
    key.setBaseAndCount(0, keys.length);
    chunk.selectAll(keys.length);
    return chunk;
  }

  private static void append(SortRun run, OrderKeys keys, DataChunk chunk) {
    int count = chunk.capacity();
    int[] positions = new int[count];
    for (int i = 0; i < count; i++) {
      positions[i] = i;
    }
    VectorView[] views = {chunk.vector(0).view(), chunk.vector(1).view()};
    MemorySegment records = run.reserve(count);
    keys.encode(0, views[0], positions, count, records, run.rows());
    run.payloads.append(views, new int[] {0, 0}, new int[][] {positions}, count);
    run.commit(count, 1);
  }

  @Test
  void compactingANestedRunKeepsTheRetainedChildrenAndClosingTheOldRunReleasesTheRest() {
    MemoryGovernor governor = new MemoryGovernor(1L << 32, new MemoryMetrics());
    MemoryScope scope = MemoryScope.create("nested-compact", ScopeRole.QUERY);
    try {
      OrderKeys keys = new OrderKeys(List.of(ValueForm.FIXED_8), List.of(true), new int[] {0});
      List<VectorLayout> layouts =
          List.of(VectorLayout.fixedWidth(8, true), NestedVectors.layoutOf(WIDE));
      int rows = 512;
      long[] keyValues = new long[rows];
      List<Object> values = new ArrayList<>();
      for (int i = 0; i < rows; i++) {
        keyValues[i] = (i * 7919L) % rows;
        values.add(wideValue(keyValues[i], 1 + (int) (keyValues[i] % 5)));
      }
      try (DataChunk chunk = input(keyValues, WIDE, values, governor, scope)) {
        long base = governor.outstandingBytes();
        SortRun run =
            new SortRun(
                keys,
                layouts,
                List.of(),
                governor,
                scope.createChild("old", ScopeRole.SINK),
                Limits.DEFAULT_VECTOR_CAPACITY);
        SortRun fresh = null;
        try {
          for (int b = 0; b < 8; b++) {
            append(run, keys, chunk);
          }
          run.sort(() -> {});
          long full = governor.outstandingBytes() - base;
          fresh = run.compact(3, scope.createChild("fresh", ScopeRole.SINK), new long[2048]);
          assertEquals(3, fresh.rows());
          long both = governor.outstandingBytes() - base;
          run.close();
          long kept = governor.outstandingBytes() - base;
          assertEquals(both - full, kept, "closing the discarded run released all its bytes");
          assertTrue(kept < full / 4, "kept " + kept + " of " + full + " bytes");
          // Descending keys: eight copies of key 511; their payloads stay whole.
          VectorView store = fresh.payloads.nestedStore(1).storeView();
          assertEquals(3, store.count());
          for (int r = 0; r < 3; r++) {
            assertEquals(wideValue(rows - 1, 1 + (rows - 1) % 5), NestedTestValues.read(store, r));
          }
        } finally {
          run.close();
          if (fresh != null) {
            fresh.close();
          }
        }
        assertEquals(base, governor.outstandingBytes(), "bytes after closing the fresh run");
      }
    } finally {
      scope.close();
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Memory denial during child-store growth.

  @Test
  void childStoreGrowthOverTheLimitFailsWithTheMemoryLimitAndReleasesTheRun() {
    MemoryGovernor governor = new MemoryGovernor(24L << 20, new MemoryMetrics());
    MemoryScope scope = MemoryScope.create("nested-denial", ScopeRole.QUERY);
    try {
      OrderKeys keys = new OrderKeys(List.of(ValueForm.FIXED_8), List.of(false), new int[] {0});
      List<VectorLayout> layouts =
          List.of(VectorLayout.fixedWidth(8, true), NestedVectors.layoutOf(WIDE));
      int rows = 256;
      long[] keyValues = new long[rows];
      List<Object> values = new ArrayList<>();
      for (int i = 0; i < rows; i++) {
        keyValues[i] = i;
        values.add(wideValue(i * 17L + 1, 24));
      }
      try (DataChunk chunk = input(keyValues, WIDE, values, governor, scope)) {
        long base = governor.outstandingBytes();
        MemoryLimitExceededException denied;
        try (SortRun run =
            new SortRun(
                keys,
                layouts,
                List.of(),
                governor,
                scope.createChild("run", ScopeRole.SINK),
                Limits.DEFAULT_VECTOR_CAPACITY)) {
          denied =
              assertThrows(
                  MemoryLimitExceededException.class,
                  () -> {
                    for (int b = 0; b < 10_000; b++) {
                      append(run, keys, chunk);
                    }
                  });
          // Every record, weight and parent column stays tiny next to the list children here.
          assertTrue(
              run.payloads.nestedStore(1).allocatedTreeBytes() > (8L << 20),
              "the child store held most of the run");
        }
        boolean childGrowth = false;
        for (StackTraceElement frame : denied.getStackTrace()) {
          childGrowth |= frame.getClassName().endsWith("NestedValues");
        }
        assertTrue(childGrowth, "denied while growing nested children: " + denied);
        assertEquals(base, governor.outstandingBytes(), "bytes after closing the denied run");
      }
    } finally {
      scope.close();
    }
    assertEquals(0, governor.outstandingBytes());
  }

  @Test
  void nestedSortAndTopKOverTheLimitFailWithTheMemoryLimitDiagnostic() {
    for (boolean topK : new boolean[] {false, true}) {
      MemoryGovernor limited = new MemoryGovernor(16L << 20, new MemoryMetrics());
      PhysicalPlan plan =
          topK
              ? OrderByNestedPlans.topK(
                  new Source(WIDE_CHUNKS, wide(1, 2048, 24), 30), 0, 5, Key.desc(0, 0))
              : OrderByNestedPlans.sort(
                  new Source(WIDE_CHUNKS, wide(4, 2048, 8), 40), Key.asc(0, 0));
      QueryExecutionException failure =
          fail(plan, ExecutionOptions.withThreads(topK ? 1 : 2), limited);
      assertEquals(QueryExecutionException.MEMORY_LIMIT, failure.diagnosticId(), "top-k " + topK);
      assertTrue(causedBy(failure, MemoryLimitExceededException.class), failure.toString());
      assertEquals(0, limited.outstandingBytes());
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Cancellation.

  private static PhysicalPlan cancelled(
      List<ChunkSpec> chunks, List<Batch> batches, boolean beforeSink, int after) {
    return OrderByNestedPlans.plan(
        new Source(chunks, batches),
        List.of(Key.asc(0, 0)),
        0,
        -1,
        false,
        true,
        beforeSink ? child -> OrderByNestedPlans.cancelling(4, child, after) : null,
        beforeSink ? null : child -> OrderByNestedPlans.cancelling(4, child, after));
  }

  @Test
  void cancellationWhileAppendingSortingAndMergingNestedRunsReleasesEveryByte() {
    MemoryGovernor governor = new MemoryGovernor(1L << 32, new MemoryMetrics());
    List<Batch> batches = wide(20, 2048, 2);
    QueryExecutionException appending =
        fail(cancelled(WIDE_CHUNKS, batches, true, 3), ExecutionOptions.withThreads(3), governor);
    assertEquals(QueryExecutionException.CANCELLED, appending.diagnosticId());
    assertEquals(0, appending.pipelineId());
    // Cancelled at the end of its input, the one worker's combine radix-sorts a 40 960-row run.
    QueryExecutionException sorting =
        fail(cancelled(WIDE_CHUNKS, batches, true, 0), ExecutionOptions.withThreads(1), governor);
    assertEquals(QueryExecutionException.CANCELLED, sorting.diagnosticId());
    assertEquals(OrderByNestedPlans.SINK, sorting.operatorId());
    QueryExecutionException merging =
        fail(cancelled(WIDE_CHUNKS, batches, false, 2), ExecutionOptions.withThreads(3), governor);
    assertEquals(QueryExecutionException.CANCELLED, merging.diagnosticId());
    assertEquals(1, merging.pipelineId());
    // A factorized nested group cancelled while merging.
    List<ChunkSpec> factorized = List.of(ChunkSpec.flat(INT64), ChunkSpec.unflat(WIDE, UNION_I_S));
    List<Batch> groups = new ArrayList<>();
    for (int b = 0; b < 40; b++) {
      Object[][] tuples = new Object[4][];
      for (int i = 0; i < tuples.length; i++) {
        tuples[i] =
            row(
                wideValue(b * 4L + i, 3),
                NestedTestValues.union(i % 2, i % 2 == 0 ? (long) b : "s"));
      }
      groups.add(Batch.of(new Object[][] {row((long) (b * 13 % 40))}, tuples).times(2));
    }
    QueryExecutionException factorizedMerge =
        fail(cancelled(factorized, groups, false, 5), ExecutionOptions.withThreads(2), governor);
    assertEquals(QueryExecutionException.CANCELLED, factorizedMerge.diagnosticId());
    assertEquals(0, governor.outstandingBytes());
  }

  // ---------------------------------------------------------------------------------------------
  // Steady-state allocation.

  private QueryProfile runAll(PhysicalPlan plan, TaskScheduler scheduler, MemoryGovernor governor) {
    try (MemoryScope scope = MemoryScope.create("nested-budget", ScopeRole.QUERY)) {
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
   * The worker heap bytes per extra batch of {@code operator} between {@code few} and {@code many}.
   */
  private long perBatch(
      PhysicalPlan few, PhysicalPlan many, int operator, MemoryGovernor governor) {
    try (TaskScheduler scheduler = TaskScheduler.create(1)) {
      for (int i = 0; i < 3; i++) {
        runAll(few, scheduler, governor);
        runAll(many, scheduler, governor);
      }
      long before = scheduler.workerAllocatedBytes();
      long fewBatches = runAll(few, scheduler, governor).get(QueryProfile.Metric.BATCHES, operator);
      long small = scheduler.workerAllocatedBytes() - before;
      before = scheduler.workerAllocatedBytes();
      long manyBatches =
          runAll(many, scheduler, governor).get(QueryProfile.Metric.BATCHES, operator);
      long large = scheduler.workerAllocatedBytes() - before;
      long batches = manyBatches - fewBatches;
      assertTrue(batches >= 100, "batches " + batches);
      return Math.max(0, (large - small) / batches);
    }
  }

  private static PhysicalPlan counted(
      List<ChunkSpec> chunks, List<Batch> batches, int total, long limit, boolean topK) {
    return OrderByNestedPlans.plan(
        new Source(chunks, batches, total),
        List.of(Key.asc(0, 0)),
        0,
        limit,
        topK,
        false,
        null,
        null);
  }

  /**
   * The measured per-batch allowance of one nested schema node across the source, sink and scan of
   * these plans: its view shells and the shared nested operations' per-call traversal shells (about
   * 0.3 KiB and 0.9 to 1.2 KiB per column call, independent of rows and child values). The scalar
   * shell budget comes on top.
   */
  private static final long NESTED_NODE_ALLOWANCE_BYTES = 1024;

  /** Schema nodes of the nested payloads: list, struct, two leaves; union and two members. */
  private static final int NESTED_NODES = 4 + 3;

  private static final List<ChunkSpec> BUDGET_CHUNKS =
      List.of(ChunkSpec.unflat(INT64, WIDE, UNION_I_S));

  /** One batch of {@code rows} rows whose lists hold up to {@code elements} elements. */
  private static List<Batch> budgetBatch(int rows, int elements) {
    Object[][] data = new Object[rows][];
    for (int i = 0; i < rows; i++) {
      long n = (i * 7919L) % rows;
      data[i] =
          row(
              n,
              wideValue(n, 1 + (int) (n % elements)),
              NestedTestValues.union((int) (n % 2), n % 2 == 0 ? n : "u" + n));
    }
    return List.of(Batch.of(data));
  }

  /** Per input batch of the sink: the full sort, then the top-k with its boundary filter. */
  private long[] sinkBytes(List<Batch> batch, MemoryGovernor governor) {
    long sort =
        perBatch(
            counted(BUDGET_CHUNKS, batch, 4, -1, false),
            counted(BUDGET_CHUNKS, batch, 124, -1, false),
            OrderByNestedPlans.SINK,
            governor);
    long topK =
        perBatch(
            counted(BUDGET_CHUNKS, batch, 12, 10, true),
            counted(BUDGET_CHUNKS, batch, 132, 10, true),
            OrderByNestedPlans.SINK,
            governor);
    return new long[] {sort, topK};
  }

  private long scanBytes(List<Batch> batch, MemoryGovernor governor) {
    return perBatch(
        counted(BUDGET_CHUNKS, batch, 4, -1, false),
        counted(BUDGET_CHUNKS, batch, 124, -1, false),
        OrderByNestedPlans.SCAN,
        governor);
  }

  @Test
  @Tag("allocation")
  void nestedSinkTopKAndScanBatchesStayWithinTheShellAndSchemaNodeBudget() {
    MemoryGovernor governor = new MemoryGovernor(1L << 34, new MemoryMetrics());
    long budget =
        2 * OperatorLocalState.BATCH_SHELL_BUDGET_BYTES
            + NESTED_NODE_ALLOWANCE_BYTES * NESTED_NODES;
    long[] full = sinkBytes(budgetBatch(2048, 3), governor);
    long[] small = sinkBytes(budgetBatch(256, 3), governor);
    assertTrue(full[0] <= budget, "sink: " + full[0] + " bytes per batch, budget " + budget);
    assertTrue(full[1] <= budget, "top-k: " + full[1] + " bytes per batch, budget " + budget);
    // Nothing scales with the parent count: 2 048-row and 256-row batches allocate alike, up to
    // the shells of the three extra doublings of the larger run's columns, amortized over the
    // batches (about 0.4 KiB here).
    long doublings = OperatorLocalState.BATCH_SHELL_BUDGET_BYTES;
    assertTrue(Math.abs(full[0] - small[0]) <= doublings, "sink " + full[0] + " vs " + small[0]);
    assertTrue(Math.abs(full[1] - small[1]) <= doublings, "top-k " + full[1] + " vs " + small[1]);
    // Each extra output batch also stands for one extra input batch of the source and the sink.
    long scanBudget =
        3 * OperatorLocalState.BATCH_SHELL_BUDGET_BYTES
            + 2 * NESTED_NODE_ALLOWANCE_BYTES * NESTED_NODES;
    long shortLists = scanBytes(budgetBatch(2048, 1), governor);
    long longLists = scanBytes(budgetBatch(2048, 6), governor);
    assertTrue(
        longLists <= scanBudget, "scan: " + longLists + " bytes per batch, budget " + scanBudget);
    // Nor with the child lengths.
    assertTrue(Math.abs(longLists - shortLists) <= 256, "scan " + longLists + " vs " + shortLists);
    assertEquals(0, governor.outstandingBytes());
  }
}
