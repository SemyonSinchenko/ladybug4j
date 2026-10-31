package io.github.semyonsinchenko.ladybug4j.common.testing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.management.ManagementFactory;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class AllocationBudgetTest {

  // Escaping sink so the JIT cannot scalar-replace the allocating loop's arrays.
  static volatile Object sink;

  private final long[] values = new long[2048];
  private long total;

  @Test
  void primitiveLoopAllocatesNothing() {
    for (int i = 0; i < values.length; i++) {
      values[i] = i;
    }
    long measured =
        AllocationBudget.assertAtMost(
            "primitive sum",
            0,
            () -> {
              long sum = 0;
              for (int i = 0; i < values.length; i++) {
                sum += values[i];
              }
              total += sum;
            });
    assertEquals(0, measured);
  }

  @Test
  void allocatingLoopFailsTheBudget() {
    AssertionError failure =
        assertThrows(
            AssertionError.class,
            () -> AllocationBudget.assertAtMost("array per call", 0, () -> sink = new long[16]));
    assertTrue(failure.getMessage().contains("array per call"), failure.getMessage());
  }

  @Test
  void measurementTracksBytesPerCall() {
    long measured = AllocationBudget.bytesPerIteration(() -> sink = new long[16]);
    // 16 longs plus an array header: at least the payload, well under a kilobyte.
    assertTrue(measured >= 128 && measured < 1024, "measured " + measured);
  }

  @Test
  void allocationThatEndsAfterTheFixedWarmupIsNotSteadyState() {
    // Allocates on its first 30,000 calls, past the default warmup and the first five rounds,
    // like code the JIT compiles late under load; nothing afterwards.
    int[] calls = {0};
    long measured =
        AllocationBudget.assertAtMost(
            "late warmup",
            0,
            () -> {
              if (calls[0]++ < 30_000) {
                sink = new long[4];
              }
            });
    assertEquals(0, measured);
  }

  @Test
  void steadyAllocationFailsAndListsEveryRound() {
    AssertionError failure =
        assertThrows(
            AssertionError.class,
            () -> AllocationBudget.assertAtMost("object per call", 0, () -> sink = new Object()));
    String message = failure.getMessage();
    assertTrue(message.contains("object per call allocated"), message);
    String rounds = message.substring(message.indexOf("rounds: [") + "rounds: [".length());
    assertTrue(rounds.split(", ").length > 1, message);
  }

  @Test
  void workerThreadAllocationUsesTheSameRounds() throws Exception {
    com.sun.management.ThreadMXBean threads =
        (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    ExecutorService worker = Executors.newSingleThreadExecutor();
    try {
      long workerId = worker.submit(() -> Thread.currentThread().threadId()).get();
      int batches = 1_000;
      // Each round runs a batch loop on the worker thread and counts that thread's bytes.
      java.util.function.LongSupplier round =
          () -> {
            long before = threads.getThreadAllocatedBytes(workerId);
            try {
              worker
                  .submit(
                      () -> {
                        for (int i = 0; i < batches; i++) {
                          sink = new long[16];
                        }
                      })
                  .get();
            } catch (Exception failure) {
              throw new IllegalStateException(failure);
            }
            return (threads.getThreadAllocatedBytes(workerId) - before) / batches;
          };
      long measured = AllocationBudget.assertSteadyState("worker batches", 1_024, 5, round);
      assertTrue(measured >= 128, "the worker's bytes are counted: " + measured);
      assertThrows(
          AssertionError.class, () -> AllocationBudget.assertSteadyState("worker", 0, 5, round));
    } finally {
      worker.shutdownNow();
      assertTrue(worker.awaitTermination(10, TimeUnit.SECONDS));
    }
  }

  @Test
  void rowCountDependenceIsReported() {
    AllocationBudget.assertRowCountIndependent("shells", 96, 104, 16);
    assertThrows(
        AssertionError.class,
        () -> AllocationBudget.assertRowCountIndependent("per row", 96, 96 + 2048 * 16, 16));
  }
}
