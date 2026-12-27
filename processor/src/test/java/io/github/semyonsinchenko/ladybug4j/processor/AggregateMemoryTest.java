package io.github.semyonsinchenko.ladybug4j.processor;

import static io.github.semyonsinchenko.ladybug4j.processor.AggregateTestPlans.row;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryLimitExceededException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.memory.accounting.MemoryLeakException;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateKind;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyEquality;
import io.github.semyonsinchenko.ladybug4j.processor.AggregateTestPlans.Agg;
import io.github.semyonsinchenko.ladybug4j.processor.AggregateTestPlans.Batch;
import io.github.semyonsinchenko.ladybug4j.processor.AggregateTestPlans.ChunkSpec;
import io.github.semyonsinchenko.ladybug4j.processor.AggregateTestPlans.Source;
import io.github.semyonsinchenko.ladybug4j.processor.join.HashTable;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The aggregate's memory and failure contract: the memory-limit diagnostic, cleanup after a {@code
 * SUM} overflow, a failing worker, and cancellation in the sink and in the scan, each with native
 * bytes, owners, and leases back at their baselines, and live heap objects of the aggregate state
 * that grow with chunks, not groups.
 */
@Timeout(300)
class AggregateMemoryTest {

  private static final DataPos KEY = new DataPos(0, 0);

  private static Source groups(int batches, int rows, int groups) {
    List<Batch> list = new ArrayList<>();
    for (int b = 0; b < batches; b++) {
      Object[][] data = new Object[rows][];
      for (int i = 0; i < rows; i++) {
        long n = (long) b * rows + i;
        data[i] = row(n % groups, n);
      }
      list.add(Batch.of(data));
    }
    return new Source(0, List.of(ChunkSpec.unflat(LogicalTypeId.INT64, LogicalTypeId.INT64)), list);
  }

  private static final List<Agg> COUNT_AND_SUM =
      List.of(Agg.countStar(), Agg.of(AggregateKind.SUM, 0, 1, LogicalTypeId.INT64));

  /**
   * Runs a plan that must fail and returns its failure: no suppressed leak report, every child
   * scope of the query closed with no owner or lease, and native bytes, owners, and leases back at
   * the governor's baseline.
   */
  private static QueryExecutionException failWithoutLeak(
      PhysicalPlan plan, ExecutionOptions options, MemoryGovernor governor) {
    long bytes = governor.outstandingBytes();
    MemoryScope scope = MemoryScope.create("failing-aggregate", ScopeRole.QUERY);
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
  void aGovernorLimitBelowTheAggregateStateFailsWithTheMemoryLimitDiagnostic() {
    MemoryGovernor limited = new MemoryGovernor(2L << 20, new MemoryMetrics());
    PhysicalPlan plan =
        AggregateTestPlans.plan(groups(100, 2000, 200_000), List.of(KEY), COUNT_AND_SUM);
    QueryExecutionException failure =
        failWithoutLeak(plan, ExecutionOptions.withThreads(2), limited);
    assertEquals(QueryExecutionException.MEMORY_LIMIT, failure.diagnosticId());
    assertTrue(causedBy(failure, MemoryLimitExceededException.class), failure.toString());
    assertEquals(0, limited.outstandingBytes());
  }

  /** "Sum overflow": a running sum driven past {@code 2^127 - 1} by multiplicity. */
  @Test
  void aSumOverflowFailsWithTheNativeMessageAndReleasesEveryWorkersState() {
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    List<Batch> batches = new ArrayList<>();
    // Each batch adds (2^63 - 1)^2, about 2^126: a third batch in one worker leaves the INT128
    // range, and with 16 batches over 4 workers some worker sees at least four.
    for (int b = 0; b < 16; b++) {
      batches.add(
          Batch.of(new Object[][] {row(1L, Long.MAX_VALUE), row(2L, 5L)}).times(Long.MAX_VALUE));
    }
    Source source =
        new Source(0, List.of(ChunkSpec.unflat(LogicalTypeId.INT64, LogicalTypeId.INT64)), batches);
    for (List<DataPos> keys : List.of(List.of(KEY), List.<DataPos>of())) {
      QueryExecutionException failure =
          failWithoutLeak(
              AggregateTestPlans.plan(source, keys, COUNT_AND_SUM.subList(1, 2)),
              ExecutionOptions.withThreads(4),
              governor);
      assertEquals(QueryExecutionException.AGGREGATE_OVERFLOW, failure.diagnosticId());
      assertTrue(
          failure.getMessage().endsWith("Overflow exception: INT128 is out of range: cannot add."),
          failure.getMessage());
      assertEquals(0, failure.pipelineId(), "the sink pipeline failed");
    }
  }

  @Test
  void aFailureInOneOfSeveralWorkersReleasesEveryWorkersState() {
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    for (List<DataPos> keys : List.of(List.of(KEY), List.<DataPos>of())) {
      PhysicalPlan plan =
          AggregateTestPlans.plan(
              groups(40, 2000, 50_000),
              child -> new TestPlans.FailingOperator(1, child, 17),
              keys,
              List.of(
                  Agg.countStar(), Agg.distinct(AggregateKind.COUNT, 0, 1, LogicalTypeId.INT64)),
              null);
      QueryExecutionException failure =
          failWithoutLeak(plan, ExecutionOptions.withThreads(4), governor);
      assertEquals(QueryExecutionException.FAILED, failure.diagnosticId());
      assertTrue(causedBy(failure, IllegalStateException.class), failure.toString());
    }
  }

  /** A pass-through operator that cancels the execution after {@code after} batches. */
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

  @Test
  void cancellationInTheSinkAndInTheScanReleasesEveryPartialBuffer() {
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    List<Agg> aggregates =
        List.of(
            Agg.countStar(),
            Agg.of(AggregateKind.MAX, 0, 1, LogicalTypeId.INT64),
            Agg.distinct(AggregateKind.SUM, 0, 1, LogicalTypeId.INT64));
    PhysicalPlan inSink =
        AggregateTestPlans.plan(
            groups(30, 2000, 40_000),
            child -> cancelling(1, child, 3),
            List.of(KEY),
            aggregates,
            null);
    QueryExecutionException sink =
        failWithoutLeak(inSink, ExecutionOptions.withThreads(4), governor);
    assertEquals(QueryExecutionException.CANCELLED, sink.diagnosticId());
    assertEquals(0, sink.pipelineId());
    PhysicalPlan inScan =
        AggregateTestPlans.plan(
            groups(30, 2000, 40_000),
            List.of(KEY),
            aggregates,
            (child, id, types, outputs, descriptor) ->
                JoinTestPlans.collector()
                    .create(cancelling(id, child, 2), id + 1, types, outputs, descriptor));
    QueryExecutionException scan =
        failWithoutLeak(inScan, ExecutionOptions.withThreads(4), governor);
    assertEquals(QueryExecutionException.CANCELLED, scan.diagnosticId());
    assertEquals(1, scan.pipelineId());
  }

  // ---------------------------------------------------------------------------------------------
  // "Heap independent of group count".

  private static HashTableFixture aggregateFixture(MemoryGovernor governor) {
    return new HashTableFixture(
        governor,
        ExecutionOptions.withThreads(1).withHashPartitionBits(0),
        List.of(PhysicalTypeId.INT64),
        KeyEquality.GROUPING,
        17,
        HashTable.NO_ROW_LIMIT,
        false);
  }

  /**
   * The objects reachable from a one-partition aggregate table of {@code groups} groups built
   * through the worker directory and published as runs, and its chunk count.
   */
  private long[] aggregateTableObjects(int groups) {
    MemoryGovernor governor = new MemoryGovernor(1L << 32, new MemoryMetrics());
    try (HashTableFixture fixture = aggregateFixture(governor)) {
      HashTable.WorkerPartitions worker =
          fixture.table.openPartitions(governor, 0, 0, TestPlans.capacity());
      worker.openDirectory(1 << 18);
      Object[][] rows = new Object[groups][];
      for (int i = 0; i < groups; i++) {
        rows[i] = new Object[] {(long) i};
      }
      fixture.findOrAppend(worker, rows, 0);
      worker.closeDirectory();
      fixture.table.publish(0, worker);
      fixture.table.finalizeRuns();
      return new long[] {
        HashTableMemoryTest.reachableObjects(fixture.table), fixture.table.chunkCount(0)
      };
    }
  }

  @Test
  void liveHeapObjectsOfTheAggregateStateDifferOnlyByTheChunkCount() {
    // Chunks of up to 2^14 rows, growing geometrically.
    int threeChunks;
    int fourChunks;
    int manyChunks;
    try (HashTableFixture probe =
        aggregateFixture(new MemoryGovernor(1L << 32, new MemoryMetrics()))) {
      threeChunks = probe.rowsOpeningChunk(3);
      fourChunks = probe.rowsOpeningChunk(4);
      manyChunks = probe.chunksHolding(100_000);
    }
    long[] three = aggregateTableObjects(threeChunks);
    long[] four = aggregateTableObjects(fourChunks);
    long[] many = aggregateTableObjects(100_000);
    assertEquals(3, three[1]);
    assertEquals(4, four[1]);
    assertEquals(manyChunks, many[1]);
    assertTrue(manyChunks >= 8, "chunks of 100 000 groups: " + manyChunks);
    long perChunk = four[0] - three[0];
    assertTrue(perChunk > 0 && perChunk <= 32, "objects per chunk: " + perChunk);
    assertEquals(
        (manyChunks - 3) * perChunk, many[0] - three[0], "linear in chunks, not in groups");
  }
}
