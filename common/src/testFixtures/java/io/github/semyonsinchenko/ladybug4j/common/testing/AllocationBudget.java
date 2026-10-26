package io.github.semyonsinchenko.ladybug4j.common.testing;

import java.lang.management.ManagementFactory;

/**
 * Steady-state heap allocation measurement for hot-path budget tests. Measures the bytes the
 * current thread allocates through {@code com.sun.management.ThreadMXBean} around a body that runs
 * one batch (or one morsel) per call: warmup calls first let the JIT settle, then several measured
 * rounds run and the smallest per-call average is reported. Taking the minimum round filters
 * one-off allocation from JIT deoptimization, class loading, or TLAB refill bookkeeping; a body
 * that allocates on every call allocates in every round and still fails.
 *
 * <p>Because the minimum over rounds is reported, allocation that happens less often than once per
 * round is deliberately not counted as steady state: geometric buffer growth, a pool filling up, or
 * any other amortized event can hide in rounds that skip it. Such allocation must be bounded by a
 * separate assertion (for example a {@code MemoryMetrics} resize or pool-allocation count), not by
 * this budget.
 *
 * <p>Per-thread counters exclude other threads' allocation, so concurrently running tests do not
 * disturb a measurement. Native allocation and arena creation are not heap bytes: tests assert them
 * through {@code MemoryMetrics} deltas instead.
 */
public final class AllocationBudget {

  /** Default warmup calls before measurement starts. */
  public static final int DEFAULT_WARMUP = 20_000;

  /** Default calls per measured round. */
  public static final int DEFAULT_ITERATIONS = 2_000;

  private static final int ROUNDS = 5;

  private static final com.sun.management.ThreadMXBean THREADS = threadBean();

  private AllocationBudget() {}

  /**
   * Runs {@code body} {@code warmup} times, then {@code ROUNDS} rounds of {@code iterations} calls,
   * and returns the smallest per-call average of allocated heap bytes, rounded up.
   */
  public static long bytesPerIteration(int warmup, int iterations, Runnable body) {
    if (warmup < 0 || iterations < 1) {
      throw new IllegalArgumentException(
          "warmup " + warmup + " and iterations " + iterations + " must be non-negative/positive");
    }
    for (int i = 0; i < warmup; i++) {
      body.run();
    }
    long overhead = measurementOverhead();
    long best = Long.MAX_VALUE;
    for (int round = 0; round < ROUNDS; round++) {
      long before = THREADS.getCurrentThreadAllocatedBytes();
      for (int i = 0; i < iterations; i++) {
        body.run();
      }
      long allocated = THREADS.getCurrentThreadAllocatedBytes() - before - overhead;
      long perIteration = Math.max(0, (allocated + iterations - 1) / iterations);
      best = Math.min(best, perIteration);
    }
    return best;
  }

  /** {@link #bytesPerIteration(int, int, Runnable)} with the default warmup and iterations. */
  public static long bytesPerIteration(Runnable body) {
    return bytesPerIteration(DEFAULT_WARMUP, DEFAULT_ITERATIONS, body);
  }

  /**
   * Asserts that {@code body} allocates at most {@code maxBytesPerIteration} heap bytes per call in
   * steady state and returns the measured value.
   *
   * @throws AssertionError naming {@code what}, the bound, and the measurement on violation
   */
  public static long assertAtMost(String what, long maxBytesPerIteration, Runnable body) {
    long measured = bytesPerIteration(body);
    if (measured > maxBytesPerIteration) {
      throw new AssertionError(
          what
              + " allocated "
              + measured
              + " heap bytes per iteration; budget is "
              + maxBytesPerIteration);
    }
    return measured;
  }

  /**
   * Asserts that two measurements of the same loop at different row counts differ by at most {@code
   * toleranceBytes}: per-batch allocation must not grow with rows.
   *
   * @throws AssertionError naming {@code what} and both measurements on violation
   */
  public static void assertRowCountIndependent(
      String what, long smallRowsBytes, long largeRowsBytes, long toleranceBytes) {
    if (Math.abs(largeRowsBytes - smallRowsBytes) > toleranceBytes) {
      throw new AssertionError(
          what
              + " allocation depends on row count: "
              + smallRowsBytes
              + " bytes per iteration for few rows, "
              + largeRowsBytes
              + " for many rows (tolerance "
              + toleranceBytes
              + ")");
    }
  }

  /** Bytes allocated by an empty measurement bracket on this thread; usually zero. */
  private static long measurementOverhead() {
    long best = Long.MAX_VALUE;
    for (int i = 0; i < ROUNDS; i++) {
      long before = THREADS.getCurrentThreadAllocatedBytes();
      long after = THREADS.getCurrentThreadAllocatedBytes();
      best = Math.min(best, after - before);
    }
    return best;
  }

  private static com.sun.management.ThreadMXBean threadBean() {
    if (!(ManagementFactory.getThreadMXBean() instanceof com.sun.management.ThreadMXBean bean)) {
      throw new IllegalStateException("this JVM does not expose per-thread allocated bytes");
    }
    if (!bean.isThreadAllocatedMemorySupported()) {
      throw new IllegalStateException("this JVM does not support per-thread allocated bytes");
    }
    if (!bean.isThreadAllocatedMemoryEnabled()) {
      bean.setThreadAllocatedMemoryEnabled(true);
    }
    return bean;
  }
}
