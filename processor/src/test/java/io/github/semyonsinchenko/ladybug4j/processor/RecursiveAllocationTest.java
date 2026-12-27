package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkPool;
import io.github.semyonsinchenko.ladybug4j.storage.GovernedMemory;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.spi.RelTableScan;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Full prepared-plan executions: setup allowance plus jobs and borrowed neighbour batches. */
class RecursiveAllocationTest {
  // The existing Connection execution allowance, repeated here to preserve module direction.
  private static final long EXECUTION_BYTES_PER_OPERATOR = 16 * 1024;

  private static final class Trial implements Runnable, AutoCloseable {
    final InMemoryTables tables;
    final TaskScheduler scheduler;
    final PhysicalPlan plan;
    final int sources, workers;
    long batches, jobs;
    volatile RelTableScan openedScan;

    long scanOpenBytes() {
      var source = tables.relTable("E");
      var columns = List.of(0, 2);
      var governor = new MemoryGovernor(1L << 28, new MemoryMetrics());
      try (var transaction = TestPlans.noStorage();
          var scope = MemoryScope.create("scan-open-allocation", ScopeRole.WORKER)) {
        var snapshot = transaction.snapshot().storage();
        Runnable openClose =
            () -> {
              try (var scan =
                  source.scan(
                      snapshot,
                      RelDirection.FWD,
                      columns,
                      null,
                      null,
                      new GovernedMemory(governor, scope))) {
                // Publish the closed scan to keep its scratch arrays observable to escape analysis.
                openedScan = scan;
              }
            };
        long measured = AllocationBudget.bytesPerIteration(2000, 100, openClose);
        openedScan = null;
        assertEquals(0, governor.outstandingBytes());
        return measured;
      } finally {
        governor.close();
      }
    }

    Trial(int edges, int sources, int threshold, int workers) {
      var builder = IterativePipelineTest.graph(2);
      for (int i = 0; i < edges; i++) builder.edge("E", 0, 1, 1L);
      tables = builder.build();
      scheduler = TaskScheduler.create(workers);
      this.sources = sources;
      this.workers = workers;
      var operator =
          new RecursiveTestOperator(
              IterativePipelineTest.topology(tables, 2),
              IterativePipelineTest.policy(1, threshold),
              new long[sources],
              Long.MAX_VALUE,
              null,
              null,
              null);
      operator.capture = false;
      plan = IterativePipelineTest.plan(operator);
    }

    @Override
    public void run() {
      MemoryGovernor governor = new MemoryGovernor(1L << 28, new MemoryMetrics());
      try (MemoryScope scope = MemoryScope.create("recursive-allocation", ScopeRole.QUERY)) {
        var context = TestPlans.context(governor, scope, ExecutionOptions.withThreads(workers));
        try (var result = ResultBatches.execute(scheduler, plan, context)) {
          assertEquals(sources * 2L, result.rowCount());
        }
        // The state closed with production; its counters stay readable.
        var runtime = ((RecursiveTestOperator.Rows) context.sharedStates()[0]).runtime;
        batches = runtime.neighbourBatches();
        jobs = runtime.inlineLevels() + 2 * workers * runtime.dispatchedLevels() + 1;
      }
      assertEquals(0, governor.outstandingBytes());
      governor.close();
    }

    long workerBytes() {
      long best = Long.MAX_VALUE;
      for (int round = 0; round < 5; round++) {
        long before = scheduler.workerAllocatedBytes();
        for (int i = 0; i < 20; i++) run();
        best = Math.min(best, (scheduler.workerAllocatedBytes() - before + 19) / 20);
      }
      return best;
    }

    @Override
    public void close() {
      scheduler.close();
      tables.close();
    }
  }

  @Tag("allocation")
  @ParameterizedTest
  @CsvSource({"0,1", "0,2", "1000,1", "1000,2"})
  void queryAllocationFitsSetupJobAndBatchBounds(int threshold, int slots) {
    long[] adjusted = new long[2], neighbourBatches = new long[2];
    List<Executable> bounds = new ArrayList<>();
    for (int size = 0; size < 2; size++) {
      int edges = size == 0 ? 10000 : 100000;
      try (Trial trial = new Trial(edges, 1, threshold, slots)) {
        // This topology has one forward scan per slot.
        long scanSetup = slots * trial.scanOpenBytes();
        long coordinator = AllocationBudget.bytesPerIteration(1000, 50, trial);
        long workers = trial.workerBytes();
        long total = coordinator + workers;
        long budget =
            EXECUTION_BYTES_PER_OPERATOR * (trial.plan.operatorCount() + slots)
                + scanSetup
                + trial.jobs * 1024
                + trial.batches * DataChunkPool.borrowShellBudgetBytes(2);
        bounds.add(
            () ->
                assertTrue(
                    total <= budget,
                    "edges="
                        + edges
                        + " slots="
                        + slots
                        + " coordinator="
                        + coordinator
                        + " worker="
                        + workers
                        + " scanSetup="
                        + scanSetup
                        + " budget="
                        + budget));
        adjusted[size] = total - scanSetup;
        neighbourBatches[size] = trial.batches;
      }
    }
    long growthBound =
        (neighbourBatches[1] - neighbourBatches[0]) * DataChunkPool.borrowShellBudgetBytes(2) + 64;
    bounds.add(
        () ->
            assertTrue(
                Math.abs(adjusted[1] - adjusted[0]) <= growthBound,
                "adjusted allocation: "
                    + adjusted[0]
                    + " and "
                    + adjusted[1]
                    + "; growth bound="
                    + growthBound));
    assertAll(bounds);
  }

  @Tag("allocation")
  @Test
  void perBatchSlopeIsIndependentOfEdgesPerBatch() {
    for (int threshold : new int[] {0, 1000}) {
      long[] coordinator = new long[2], workers = new long[2];
      for (int full = 0; full < 2; full++) {
        long[] c = new long[2], w = new long[2], batches = new long[2];
        for (int many = 0; many < 2; many++) {
          try (Trial trial = new Trial(full == 0 ? 1 : 2048, many == 0 ? 16 : 80, threshold, 2)) {
            c[many] = AllocationBudget.bytesPerIteration(1000, 50, trial);
            w[many] = trial.workerBytes();
            batches[many] = trial.batches;
            assertEquals(many == 0 ? 16 : 80, trial.batches);
          }
        }
        // Differencing removes each execution's fixed setup and geometric initial growth.
        coordinator[full] = (c[1] - c[0]) / (batches[1] - batches[0]);
        workers[full] = (w[1] - w[0]) / (batches[1] - batches[0]);
      }
      AllocationBudget.assertRowCountIndependent(
          "recursive coordinator bytes per batch", coordinator[0], coordinator[1], 64);
      AllocationBudget.assertRowCountIndependent(
          "recursive worker bytes per batch", workers[0], workers[1], 64);
    }
  }
}
