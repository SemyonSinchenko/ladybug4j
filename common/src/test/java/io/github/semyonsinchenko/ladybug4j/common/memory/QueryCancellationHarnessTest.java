package io.github.semyonsinchenko.ladybug4j.common.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.apache.arrow.memory.RootAllocator;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Query-shaped cancellation: the first failure wins, siblings stop and join within a finite
 * timeout, untransferred input/output/scratch/result retains close exactly once, local sink state
 * is discarded, and native bytes plus outstanding non-result leases return to the pre-query
 * baseline. Native-endian {@link ValueLayout#JAVA_LONG} access matches the little-endian x86-64
 * target.
 */
class QueryCancellationHarnessTest {

  private static final int INPUT_ROWS = 8;

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  @Timeout(60)
  void failingResultHolderPublishesNoResultAndReturnsToBaseline(SegmentLifetimeMode mode) {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      long baseline = allocator.getAllocatedMemory();
      MemoryMetrics metrics = new MemoryMetrics();
      QueryCancellationHarness harness =
          new QueryCancellationHarness(allocator, metrics, "query", 4, INPUT_ROWS, mode);
      Throwable injected = new IllegalStateException("result holder failed");

      QueryCancellationHarness.Worker holder = harness.addWorker();
      for (int i = 0; i < 3; i++) {
        QueryCancellationHarness.Worker sibling = harness.addWorker();
        harness.submit(loopingWorker(harness, sibling));
      }
      // The designated result holder fills its output and then fails at its transfer barrier, so
      // neither the transfer nor a publication can happen.
      harness.submit(failingResultHolder(harness, holder, injected));

      assertTrue(spinUntil(harness::failed, 10), "the holder's failure must be recorded");
      assertTrue(harness.cancelJoinAndCleanup(injected), "siblings must join within the timeout");
      assertFailedQueryIsClean(harness, allocator, metrics, baseline, injected);
    }
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  @Timeout(300)
  void cancellationRacingAnInFlightTransferRollsBackAndReturnsToBaseline(SegmentLifetimeMode mode) {
    int rounds = 30;
    int rolledBackRounds = 0;
    for (int round = 0; round < rounds; round++) {
      try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
        long baseline = allocator.getAllocatedMemory();
        MemoryMetrics metrics = new MemoryMetrics();
        QueryCancellationHarness harness =
            new QueryCancellationHarness(allocator, metrics, "query-" + round, 2, INPUT_ROWS, mode);
        Throwable injected = new IllegalStateException("sibling failed");
        // Several query buffers widen the transfer loop; the kill targets the last one, so the
        // window between the first retain and the killed lease spans the whole loop.
        List<MemoryOwner> intermediates = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
          intermediates.add(harness.addQueryBuffer(64));
        }
        harness.addWorker();
        harness.addWorker();

        harness.submit(
            () -> {
              harness.recordFailure(injected);
              return null;
            });
        harness.submit(
            () -> {
              try {
                // The transfer proceeds while the query is already failing, so cancellation can
                // race it mid-flight.
                spinUntil(harness::failed, 10);
                List<BufferLease> retains =
                    harness.queryScope().transferToResult(harness.resultScope());
                harness.publishResult(retains);
              } catch (Throwable failure) {
                // The rollback path: the sibling failure already holds the first-failure slot.
                harness.recordFailure(failure);
              }
              return null;
            });

        // One retain registered means the transfer is in flight between its two owners; closing
        // the untransferred buffer now makes the second retain fail and forces the rollback. If
        // the window is missed, the kill lands before or after the transfer instead - every
        // interleaving must keep the invariants.
        spinUntil(() -> harness.resultRegisteredLeases() >= 1, 1);
        intermediates.get(intermediates.size() - 1).close();
        assertTrue(harness.cancelJoinAndCleanup(injected), "siblings must join within the timeout");
        assertFailedQueryIsClean(harness, allocator, metrics, baseline, injected);
        boolean rolledBack = !harness.secondaryFailures().isEmpty();
        if (rolledBack) {
          assertEquals(1, harness.secondaryFailures().size());
          assertTrue(
              harness.secondaryFailures().get(0) instanceof IllegalStateException,
              "the rollback must stem from the killed buffer's owner");
        }
        rolledBackRounds += rolledBack ? 1 : 0;
      }
    }
    assertTrue(rolledBackRounds >= 1, "the in-flight transfer rollback path must be exercised");
  }

  private static void assertFailedQueryIsClean(
      QueryCancellationHarness harness,
      RootAllocator allocator,
      MemoryMetrics metrics,
      long baseline,
      Throwable injected) {
    assertSame(injected, harness.firstFailure(), "the first failure must win");
    assertEquals(
        0, harness.firstFailure().getSuppressed().length, "cleanup must raise no leak report");
    assertNull(harness.resultRetains(), "no partial result may escape");
    MemoryMetrics.Snapshot snapshot = metrics.snapshot();
    assertEquals(snapshot.ownersAllocated(), snapshot.ownersReleased());
    assertEquals(0, snapshot.ownersOutstanding());
    assertEquals(snapshot.leasesRetained(), snapshot.leasesReleased());
    assertEquals(0, snapshot.leasesOutstanding());
    assertEquals(snapshot.arenasCreated(), snapshot.arenasClosed());
    assertEquals(0, snapshot.arenasOutstanding());
    assertEquals(0, snapshot.currentBytes());
    assertEquals(0, snapshot.reservedBytes());
    assertEquals(0, snapshot.creditBytes(), "worker credit must return to the governor");
    assertEquals(0, harness.governor().outstandingBytes());
    assertEquals(baseline, allocator.getAllocatedMemory(), "native bytes must return to baseline");
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  @Timeout(60)
  void normalRunReturnsCreditAndBytesToBaseline(SegmentLifetimeMode mode) {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      long baseline = allocator.getAllocatedMemory();
      MemoryMetrics metrics = new MemoryMetrics();
      QueryCancellationHarness harness =
          new QueryCancellationHarness(allocator, metrics, "query", 2, INPUT_ROWS, mode);
      QueryCancellationHarness.Worker first = harness.addWorker();
      harness.addWorker();
      assertTrue(first.credit.availableBytes() > 0, "the worker drew a credit chunk");
      assertTrue(metrics.creditBytes() > 0);
      MemoryOwner intermediate = harness.addQueryBuffer(64);
      intermediate.lease().close();
      harness.publishResult(harness.queryScope().transferToResult(harness.resultScope()));
      assertTrue(harness.cancelJoinAndCleanup(null), "the executor must shut down");
      assertNull(harness.firstFailure());
      MemoryMetrics.Snapshot snapshot = metrics.snapshot();
      assertEquals(0, snapshot.currentBytes());
      assertEquals(0, snapshot.reservedBytes());
      assertEquals(0, snapshot.creditBytes());
      assertEquals(0, snapshot.leasesOutstanding());
      assertEquals(0, snapshot.arenasOutstanding());
      assertEquals(0, harness.governor().outstandingBytes());
      assertEquals(baseline, allocator.getAllocatedMemory());
    }
  }

  private static Callable<Void> loopingWorker(
      QueryCancellationHarness harness, QueryCancellationHarness.Worker worker) {
    return () -> {
      var input = worker.input.segment();
      var output = worker.outputLease.segment();
      var scratch = worker.scratchLease.segment();
      for (int i = 0; !harness.isCancelled() && !Thread.currentThread().isInterrupted(); i++) {
        int row = i % INPUT_ROWS;
        long value = input.getAtIndex(ValueLayout.JAVA_LONG, row);
        output.setAtIndex(ValueLayout.JAVA_LONG, row, value + 1);
        scratch.setAtIndex(ValueLayout.JAVA_LONG, row, i);
      }
      return null;
    };
  }

  private static Callable<Void> failingResultHolder(
      QueryCancellationHarness harness, QueryCancellationHarness.Worker worker, Throwable failure) {
    return () -> {
      var input = worker.input.segment();
      var output = worker.outputLease.segment();
      for (int row = 0; row < INPUT_ROWS; row++) {
        long value = input.getAtIndex(ValueLayout.JAVA_LONG, row);
        output.setAtIndex(ValueLayout.JAVA_LONG, row, value + 1);
      }
      harness.recordFailure(failure);
      return null;
    };
  }

  private static boolean spinUntil(BooleanSupplier condition, long timeoutSeconds) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        return false;
      }
      Thread.yield();
    }
    return true;
  }
}
