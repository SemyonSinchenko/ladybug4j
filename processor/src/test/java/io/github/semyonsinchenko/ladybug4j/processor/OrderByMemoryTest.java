package io.github.semyonsinchenko.ladybug4j.processor;

import static io.github.semyonsinchenko.ladybug4j.processor.AggregateTestPlans.row;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryLimitExceededException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.memory.accounting.MemoryLeakException;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.function.row.ValueForm;
import io.github.semyonsinchenko.ladybug4j.processor.AggregateTestPlans.Batch;
import io.github.semyonsinchenko.ladybug4j.processor.AggregateTestPlans.ChunkSpec;
import io.github.semyonsinchenko.ladybug4j.processor.AggregateTestPlans.Source;
import io.github.semyonsinchenko.ladybug4j.processor.OrderByTestPlans.Key;
import io.github.semyonsinchenko.ladybug4j.processor.sort.OrderByScan;
import io.github.semyonsinchenko.ladybug4j.processor.sort.OrderBySink;
import io.github.semyonsinchenko.ladybug4j.processor.sort.OrderKeys;
import io.github.semyonsinchenko.ladybug4j.processor.sort.SortRun;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The order-by's memory and failure contract: the memory-limit diagnostic for a full sort and a
 * top-k, cancellation while appending, while radix-sorting, and while merging, each with native
 * bytes, owners, and leases back at their baselines and no leak report, and live heap objects of a
 * run that do not grow with its rows.
 */
@Timeout(300)
class OrderByMemoryTest {

  /** {@code batches} batches of {@code rows} rows: a pseudo-random key and a padded string. */
  private static Source wide(int batches, int rows) {
    List<Batch> list = new ArrayList<>();
    String padding = "x".repeat(64);
    for (int b = 0; b < batches; b++) {
      Object[][] data = new Object[rows][];
      for (int i = 0; i < rows; i++) {
        long n = (long) b * rows + i;
        data[i] = row((n * 2_654_435_761L) % 1_000_003, padding + n);
      }
      list.add(Batch.of(data));
    }
    return new Source(
        0, List.of(ChunkSpec.unflat(LogicalTypeId.INT64, LogicalTypeId.STRING)), list);
  }

  /**
   * Runs a plan that must fail and returns its failure: no leak report, every child scope of the
   * query closed, and native bytes, owners, and leases back at the governor's baseline.
   */
  private static QueryExecutionException failWithoutLeak(
      PhysicalPlan plan, ExecutionOptions options, MemoryGovernor governor) {
    long bytes = governor.outstandingBytes();
    MemoryScope scope = MemoryScope.create("failing-order-by", ScopeRole.QUERY);
    ExecutionContext context = TestPlans.context(governor, scope, options);
    QueryExecutionException failure;
    try (TaskScheduler scheduler = TaskScheduler.create(options.maxThreads())) {
      failure =
          assertThrows(
              QueryExecutionException.class,
              () -> ResultBatches.execute(scheduler, plan, context).close());
      assertNoLeakReport(failure);
      JoinTestPlans.assertScopesReleased(scope);
    } finally {
      scope.close();
    }
    assertEquals(bytes, governor.outstandingBytes(), "native bytes at the baseline");
    MemoryMetrics.Snapshot metrics = governor.metrics().snapshot();
    assertEquals(metrics.ownersAllocated(), metrics.ownersReleased(), "owners at the baseline");
    assertEquals(metrics.leasesRetained(), metrics.leasesReleased(), "leases at the baseline");
    return failure;
  }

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

  @Test
  void aFullSortOverTheLimitFailsWithTheMemoryLimitDiagnostic() {
    MemoryGovernor limited = new MemoryGovernor(4L << 20, new MemoryMetrics());
    QueryExecutionException failure =
        failWithoutLeak(
            OrderByTestPlans.sort(wide(60, 2000), Key.asc(0, 0)),
            ExecutionOptions.withThreads(2),
            limited);
    assertEquals(QueryExecutionException.MEMORY_LIMIT, failure.diagnosticId());
    assertTrue(causedBy(failure, MemoryLimitExceededException.class), failure.toString());
    assertEquals(0, limited.outstandingBytes());
  }

  @Test
  void aTopKWhoseThresholdStateExceedsTheLimitFailsWithTheMemoryLimitDiagnostic() {
    // Limit 5 keeps up to 10 240 rows plus a batch before each reduction: about 1.5 MiB here.
    MemoryGovernor limited = new MemoryGovernor(1L << 20, new MemoryMetrics());
    QueryExecutionException failure =
        failWithoutLeak(
            OrderByTestPlans.topK(wide(20, 2000), 0, 5, Key.desc(0, 0)),
            ExecutionOptions.withThreads(1),
            limited);
    assertEquals(QueryExecutionException.MEMORY_LIMIT, failure.diagnosticId());
    assertTrue(causedBy(failure, MemoryLimitExceededException.class), failure.toString());
  }

  /**
   * A pass-through operator that cancels the execution after {@code after} batches, or, with {@code
   * after} 0, when its input is exhausted, so the sink's combine sorts a cancelled run.
   */
  private static PhysicalOperator cancelling(int id, PhysicalOperator child, int after) {
    return new PhysicalOperator() {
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
          private int batches;

          @Override
          public boolean next() {
            if (!input.getNextTuple()) {
              if (after == 0) {
                worker.execution().cancel();
              }
              return false;
            }
            if (++batches == after) {
              worker.execution().cancel();
            }
            return true;
          }
        };
      }

      @Override
      public String describe() {
        return "cancels after " + after;
      }
    };
  }

  /** {@link OrderByTestPlans#sort} with {@code middle} between the source and the sink. */
  private static PhysicalPlan sortWith(Source source, UnaryOperator<PhysicalOperator> middle) {
    PhysicalPlan plan = OrderByTestPlans.sort(source, Key.asc(0, 0));
    // Rebuild the sink pipeline with the middle operator: the sink reads the source's chunks.
    Pipeline sinkPipeline = plan.pipelines().getFirst();
    OrderBySink sink = (OrderBySink) sinkPipeline.sink();
    PhysicalOperator inserted = middle.apply(source);
    OrderBySink rewired =
        new OrderBySink(
            sink.id(),
            sink.type(),
            inserted,
            "keys",
            "payloads",
            sink.keys(),
            List.of(new DataPos(0, 0)),
            sink.columns(),
            new int[] {0},
            0,
            -1,
            false);
    Pipeline scanPipeline = plan.pipelines().getLast();
    OrderByScan scan = (OrderByScan) scanPipeline.source();
    OrderByScan rescan =
        new OrderByScan(
            scan.id(), scan.type(), rewired, 0, new int[0], 0, Long.MAX_VALUE, new int[] {0});
    PhysicalOperator collector =
        JoinTestPlans.collector()
            .create(
                rescan,
                3,
                List.of(LogicalTypeId.INT64, LogicalTypeId.STRING),
                List.of(new DataPos(0, 0), new DataPos(0, 1)),
                scanPipeline.descriptor());
    List<PhysicalOperator> chain = new ArrayList<>(List.of(source));
    if (inserted != source) {
      chain.add(inserted);
    }
    chain.add(rewired);
    return JoinTestPlans.twoPipelines(
        chain, source.descriptor(), List.of(rescan, collector), scanPipeline.descriptor());
  }

  @Test
  void cancellationWhileAppendingReleasesEveryRun() {
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    QueryExecutionException appending =
        failWithoutLeak(
            sortWith(wide(30, 2000), child -> cancelling(4, child, 3)),
            ExecutionOptions.withThreads(4),
            governor);
    assertEquals(QueryExecutionException.CANCELLED, appending.diagnosticId());
    assertEquals(0, appending.pipelineId());
  }

  @Test
  void cancellationWhileRadixSortingReleasesTheRun() {
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    // One worker appends every batch; cancelled at the end of its input, its combine radix-sorts
    // the 60 000-row run and stops at the first pass's check.
    QueryExecutionException sorting =
        failWithoutLeak(
            sortWith(wide(30, 2000), child -> cancelling(4, child, 0)),
            ExecutionOptions.withThreads(1),
            governor);
    assertEquals(QueryExecutionException.CANCELLED, sorting.diagnosticId());
    assertEquals(0, sorting.pipelineId());
    assertEquals(OrderByTestPlans.SINK, sorting.operatorId());
  }

  @Test
  void cancellationWhileMergingReleasesEveryRun() {
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    PhysicalPlan merging =
        OrderByTestPlans.plan(wide(30, 2000), List.of(Key.asc(0, 0)), 0, -1, false);
    Pipeline scanPipeline = merging.pipelines().getLast();
    OrderByScan scan = (OrderByScan) scanPipeline.source();
    PhysicalOperator collector =
        JoinTestPlans.collector()
            .create(
                cancelling(3, scan, 2),
                4,
                List.of(LogicalTypeId.INT64, LogicalTypeId.STRING),
                List.of(new DataPos(0, 0), new DataPos(0, 1)),
                scanPipeline.descriptor());
    PhysicalPlan cancelledScan =
        JoinTestPlans.twoPipelines(
            merging.pipelines().getFirst().operators(),
            merging.pipelines().getFirst().descriptor(),
            List.of(scan, collector.children().getFirst(), collector),
            scanPipeline.descriptor());
    QueryExecutionException scanning =
        failWithoutLeak(cancelledScan, ExecutionOptions.withThreads(4), governor);
    assertEquals(QueryExecutionException.CANCELLED, scanning.diagnosticId());
    assertEquals(1, scanning.pipelineId());
  }

  // ---------------------------------------------------------------------------------------------
  // "Heap independent of row count".

  /** The objects reachable from a sorted run of {@code rows} rows of an INT64 key and a string. */
  private static long runObjects(int rows) {
    MemoryGovernor governor = new MemoryGovernor(1L << 32, new MemoryMetrics());
    MemoryScope scope = MemoryScope.create("run-objects", ScopeRole.QUERY);
    try {
      OrderKeys keys = new OrderKeys(List.of(ValueForm.FIXED_8), List.of(false), new int[] {0});
      List<VectorLayout> layouts =
          List.of(VectorLayout.fixedWidth(8, true), VectorLayout.utf8(true));
      int batch = 2048;
      try (DataChunk chunk = DataChunk.create(batch, governor, scope);
          SortRun run =
              new SortRun(
                  keys,
                  layouts,
                  List.of(),
                  governor,
                  scope.createChild("run", ScopeRole.SINK),
                  Limits.DEFAULT_VECTOR_CAPACITY)) {
        ValueVector numbers =
            ValueVector.allocate(layouts.get(0), batch, chunk.state(), governor, scope);
        chunk.setVector(0, numbers);
        ValueVector strings =
            ValueVector.allocate(layouts.get(1), batch, chunk.state(), governor, scope);
        chunk.setVector(1, strings);
        int[] positions = new int[batch];
        for (int i = 0; i < batch; i++) {
          positions[i] = i;
        }
        byte[] text = "a string payload".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        for (int first = 0; first < rows; first += batch) {
          int count = Math.min(batch, rows - first);
          chunk.reset(count);
          VectorView out = numbers.openWriteView(0, count);
          for (int i = 0; i < count; i++) {
            out.setLong(i, (first + i) * 7919L % 10_007);
            strings.appendUtf8(i, text);
          }
          chunk.selectAll(count);
          MemorySegment records = run.reserve(count);
          keys.encode(0, numbers.view(), positions, count, records, run.rows());
          run.payloads.append(
              new VectorView[] {numbers.view(), strings.view()},
              new int[] {0, 0},
              new int[][] {positions},
              count);
          run.commit(count, 1);
        }
        run.sort(() -> {});
        run.releaseScratch();
        return HashTableMemoryTest.reachableObjects(run);
      }
    } finally {
      scope.close();
    }
  }

  @Test
  void liveHeapObjectsOfARunDoNotGrowWithItsRows() {
    // Every column is one buffer that doubles, so a run has no chunk list: the object graph has
    // the same size for ten thousand and for one hundred thousand rows. Both runs grew past the
    // first allocation; a run that never grows keeps its first buffers in one group, a smaller
    // graph of a different shape.
    long small = runObjects(10_000);
    long large = runObjects(100_000);
    assertEquals(small, large, "objects of a 10 000-row and a 100 000-row run");
  }
}
