package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.processor.accumulate.FactorizedTableScan;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultCollector;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A correlated optional leg's accumulate table has two readers, the accumulate's own scan and the
 * leg's expressions scan. The collector's shared state owns the table until the execution closes,
 * and neither reader leases anything more, so either reader can finish and close first while the
 * other still reads every row; native bytes, owners and leases return to their baseline only when
 * the execution closes, without a leak report. A cancellation of the build pipeline before the
 * accumulate's scan starts leaves the same baseline.
 */
@Timeout(60)
class AccumulateTableReadersTest {

  private static final int BATCHES = 24;
  private static final int ROWS = 100;

  /** Source {@code 0} into accumulate {@code 1}; its table has columns {@code v} and {@code w}. */
  private static ResultCollector accumulate(TestPlans.NumberSource source) {
    return new ResultCollector(
        1,
        source,
        false,
        List.of("v", "w"),
        List.of(LogicalTypeId.INT64, LogicalTypeId.INT64),
        List.of(new DataPos(0, 0), new DataPos(0, 0)),
        new int[] {0},
        TestPlans.descriptor(1));
  }

  /** The expressions-scan form: column {@code w} only, as {@code PhysicalMapper} maps it. */
  private static FactorizedTableScan expressionsScan(int id, ResultCollector accumulate) {
    return new FactorizedTableScan(
        id, accumulate, new int[] {0}, new int[0], new int[] {0}, new int[] {1}, false, null);
  }

  /** The accumulate's own scan: every column, one row of nulls when empty (optional). */
  private static FactorizedTableScan accumulateScan(int id, ResultCollector accumulate) {
    return new FactorizedTableScan(
        id, accumulate, new int[] {0, 0}, new int[0], new int[] {0}, new int[] {0, 1}, true, null);
  }

  private static void assertBalanced(MemoryGovernor governor, String label) {
    assertEquals(0, governor.outstandingBytes(), label + ": native bytes at baseline");
    MemoryMetrics.Snapshot snapshot = governor.metrics().snapshot();
    assertEquals(0, snapshot.ownersOutstanding(), label + ": owners released");
    assertEquals(0, snapshot.leasesOutstanding(), label + ": leases released");
  }

  @Test
  void eitherReaderClosesFirstAndTheOtherStillReadsTheTable() {
    for (boolean expressionsScanFirst : new boolean[] {true, false}) {
      for (int threads : new int[] {1, 3}) {
        readInOrder(expressionsScanFirst, threads);
      }
    }
  }

  private static void readInOrder(boolean expressionsScanFirst, int threads) {
    String label =
        (expressionsScanFirst ? "expressions scan" : "accumulate scan")
            + " first, "
            + threads
            + " workers";
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    TestPlans.NumberSource source = TestPlans.NumberSource.of(0, BATCHES, ROWS, SelectionForm.ALL);
    ResultCollector accumulate = accumulate(source);
    FactorizedTableScan expressions = expressionsScan(2, accumulate);
    TestPlans.CountingSink expressionsSink =
        new TestPlans.CountingSink(3, expressions, new int[] {0}, true, null);
    FactorizedTableScan scan = accumulateScan(4, accumulate);
    TestPlans.CountingSink scanSink =
        new TestPlans.CountingSink(5, scan, new int[] {0}, true, null);
    Pipeline collect =
        new Pipeline(0, List.of(source, accumulate), List.of(), TestPlans.descriptor(1), List.of());
    Pipeline build =
        new Pipeline(
            1,
            List.of(expressions, expressionsSink),
            List.of(collect),
            TestPlans.descriptor(1),
            List.of());
    Pipeline probe =
        new Pipeline(
            2, List.of(scan, scanSink), List.of(collect), TestPlans.descriptor(2), List.of());
    List<Pipeline> order =
        expressionsScanFirst ? List.of(collect, build, probe) : List.of(collect, probe, build);
    PhysicalPlan plan =
        new PhysicalPlan(
            order.getLast().sink(),
            order,
            List.of(source, accumulate, expressions, expressionsSink, scan, scanSink),
            List.of("v", "w"));
    try (TaskScheduler scheduler = TaskScheduler.create(threads)) {
      MemoryScope scope = MemoryScope.create("accumulate readers", ScopeRole.QUERY);
      ExecutionContext context =
          TestPlans.context(governor, scope, ExecutionOptions.withThreads(threads));
      context.start(plan, null);
      long tableBytes = -1;
      long tableLeases = -1;
      long tableOwners = -1;
      try {
        for (Pipeline pipeline : order) {
          new Task(plan, pipeline, context).run(scheduler);
          MemoryMetrics.Snapshot snapshot = governor.metrics().snapshot();
          if (pipeline == collect) {
            tableBytes = governor.outstandingBytes();
            tableLeases = snapshot.leasesOutstanding();
            tableOwners = snapshot.ownersOutstanding();
            assertTrue(tableBytes > 0, label + ": the collected table holds native bytes");
          } else {
            // A reader that finished and closed its worker states took or released nothing of
            // the table: the collector's shared state still owns exactly what it collected.
            assertEquals(tableBytes, governor.outstandingBytes(), label + ": bytes after reader");
            assertEquals(
                tableLeases, snapshot.leasesOutstanding(), label + ": leases after reader");
            assertEquals(
                tableOwners, snapshot.ownersOutstanding(), label + ": owners after reader");
          }
        }
        assertValues(
            (TestPlans.CountingSink.Shared) context.sharedStates()[3], label + ", expressions");
        assertValues((TestPlans.CountingSink.Shared) context.sharedStates()[5], label + ", scan");
      } finally {
        for (OperatorSharedState state : context.sharedStates()) {
          if (state != null) {
            state.close();
          }
        }
      }
      // Closing the query scope throws MemoryLeakException on any outstanding non-result lease.
      scope.close();
    }
    assertBalanced(governor, label);
    governor.close();
  }

  private static void assertValues(TestPlans.CountingSink.Shared shared, String label) {
    assertEquals((long) BATCHES * ROWS, shared.tuples.get(), label + ": every tuple once");
    List<Long> values = new ArrayList<>(shared.values);
    values.sort(null);
    assertEquals(BATCHES * ROWS, values.size(), label);
    for (int i = 0; i < values.size(); i++) {
      assertEquals(i, values.get(i), label + " at " + i);
    }
  }

  /**
   * The build pipeline (the expressions scan into a join-build stand-in) is cancelled from inside
   * after its first batch, so the probe pipeline holding the accumulate's scan never starts.
   */
  @Test
  void cancellingTheBuildPipelineBeforeTheAccumulateScanStartsLeavesTheBaseline() {
    for (int threads : new int[] {1, 3}) {
      String label = threads + " workers";
      MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
      TestPlans.NumberSource source =
          TestPlans.NumberSource.of(0, BATCHES, ROWS, SelectionForm.ALL);
      ResultCollector accumulate = accumulate(source);
      FactorizedTableScan expressions = expressionsScan(2, accumulate);
      Hook cancelling = Hook.cancellingOnFirstPull(3, expressions);
      TestPlans.CountingSink buildSink =
          new TestPlans.CountingSink(4, cancelling, new int[] {0}, false, null);
      FactorizedTableScan scan = accumulateScan(5, accumulate);
      Hook started = Hook.recordingStart(6, scan);
      ResultCollector root =
          new ResultCollector(
              7,
              started,
              true,
              List.of("v", "w"),
              List.of(LogicalTypeId.INT64, LogicalTypeId.INT64),
              List.of(new DataPos(0, 0), new DataPos(0, 1)),
              new int[] {0},
              TestPlans.descriptor(2));
      Pipeline collect =
          new Pipeline(
              0, List.of(source, accumulate), List.of(), TestPlans.descriptor(1), List.of());
      Pipeline build =
          new Pipeline(
              1,
              List.of(expressions, cancelling, buildSink),
              List.of(collect),
              TestPlans.descriptor(1),
              List.of());
      Pipeline probe =
          new Pipeline(
              2,
              List.of(scan, started, root),
              List.of(collect, build),
              TestPlans.descriptor(2),
              List.of());
      PhysicalPlan plan =
          new PhysicalPlan(
              root,
              List.of(collect, build, probe),
              List.of(source, accumulate, expressions, cancelling, buildSink, scan, started, root),
              List.of("v", "w"));
      try (TaskScheduler scheduler = TaskScheduler.create(threads)) {
        MemoryScope scope = MemoryScope.create("cancelled build", ScopeRole.QUERY);
        ExecutionContext context =
            TestPlans.context(governor, scope, ExecutionOptions.withThreads(threads));
        QueryExecutionException failure =
            assertThrows(
                QueryExecutionException.class,
                () -> ResultBatches.execute(scheduler, plan, context).close());
        scope.close();
        assertEquals(QueryExecutionException.CANCELLED, failure.diagnosticId(), label);
        assertTrue(cancelling.fired.get(), label + ": cancelled inside the build pipeline");
        assertFalse(started.fired.get(), label + ": the accumulate's scan never started");
        assertNull(context.sharedStates()[5], label + ": no scan state was created");
      }
      assertBalanced(governor, label);
      governor.close();
    }
  }

  /**
   * A pass-through operator with one test hook: it cancels the execution on its first pull, or
   * records that its pipeline started (its shared state was created).
   */
  private static final class Hook implements PhysicalOperator {
    private final int id;
    private final PhysicalOperator child;
    private final boolean cancel;
    final AtomicBoolean fired = new AtomicBoolean();

    private Hook(int id, PhysicalOperator child, boolean cancel) {
      this.id = id;
      this.child = child;
      this.cancel = cancel;
    }

    static Hook cancellingOnFirstPull(int id, PhysicalOperator child) {
      return new Hook(id, child, true);
    }

    static Hook recordingStart(int id, PhysicalOperator child) {
      return new Hook(id, child, false);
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
    public OperatorSharedState createSharedState(ExecutionContext context) {
      if (!cancel) {
        fired.set(true);
      }
      return OperatorSharedState.NONE;
    }

    @Override
    public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState input) {
      return new OperatorLocalState() {
        @Override
        public boolean getNextTuple() {
          boolean more = input.getNextTuple();
          if (cancel && more && fired.compareAndSet(false, true)) {
            worker.execution().cancel();
          }
          return more;
        }

        @Override
        public void close() {}
      };
    }

    @Override
    public String describe() {
      return cancel ? "cancels on first pull" : "records its start";
    }
  }
}
