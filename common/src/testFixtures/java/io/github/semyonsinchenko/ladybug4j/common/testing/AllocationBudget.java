package io.github.semyonsinchenko.ladybug4j.common.testing;

import java.lang.management.ManagementFactory;
import java.util.function.LongSupplier;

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
 * <p>A budget assertion keeps measuring rounds, up to {@link #MAX_ROUNDS} or {@link #MAX_NANOS},
 * until one round meets the budget: allocation that only lasts until the JIT has compiled the body,
 * which under machine load can outlast any fixed warmup, is not steady state. A body that allocates
 * on every call never meets the budget and still fails, and the failure lists every round so a
 * falling warmup ramp is told apart from flat allocation. Budgets are never raised to absorb
 * warmup.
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

  /** The most rounds a budget assertion measures before it fails. */
  static final int MAX_ROUNDS = 50;

  /** The longest a budget assertion keeps measuring rounds before it fails. */
  static final long MAX_NANOS = 10_000_000_000L;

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
   * steady state and returns the measured value: after the default warmup, rounds of the default
   * iterations on the current thread run until one meets the budget.
   *
   * @throws AssertionError naming {@code what}, the bound, and every round on violation
   */
  public static long assertAtMost(String what, long maxBytesPerIteration, Runnable body) {
    for (int i = 0; i < DEFAULT_WARMUP; i++) {
      body.run();
    }
    long overhead = measurementOverhead();
    return assertSteadyState(
        what,
        maxBytesPerIteration,
        0,
        () -> {
          long before = THREADS.getCurrentThreadAllocatedBytes();
          for (int i = 0; i < DEFAULT_ITERATIONS; i++) {
            body.run();
          }
          long allocated = THREADS.getCurrentThreadAllocatedBytes() - before - overhead;
          return Math.max(0, (allocated + DEFAULT_ITERATIONS - 1) / DEFAULT_ITERATIONS);
        });
  }

  /**
   * Asserts that {@code round}, which runs one measured round and returns its allocated heap bytes
   * per unit (call, batch, morsel), stays within {@code maxBytesPerUnit} in steady state, and
   * returns the smallest round. Runs {@code warmupRounds} unmeasured rounds first, then measures
   * rounds until one meets the budget, at most {@link #MAX_ROUNDS} rounds or {@link #MAX_NANOS}.
   * The round chooses its own counter, for example the scheduler's worker threads, and may
   * difference two runs of different sizes.
   *
   * @throws AssertionError naming {@code what}, the bound, and every round on violation
   */
  public static long assertSteadyState(
      String what, long maxBytesPerUnit, int warmupRounds, LongSupplier round) {
    for (int i = 0; i < warmupRounds; i++) {
      round.getAsLong();
    }
    long[] measured = new long[MAX_ROUNDS];
    int rounds = 0;
    long best = Long.MAX_VALUE;
    long deadline = System.nanoTime() + MAX_NANOS;
    while (rounds < MAX_ROUNDS) {
      long perUnit = round.getAsLong();
      measured[rounds++] = perUnit;
      best = Math.min(best, perUnit);
      if (best <= maxBytesPerUnit || System.nanoTime() - deadline > 0) {
        break;
      }
    }
    if (best > maxBytesPerUnit) {
      StringBuilder series = new StringBuilder();
      for (int i = 0; i < rounds; i++) {
        series.append(i == 0 ? "" : ", ").append(measured[i]);
      }
      throw new AssertionError(
          what
              + " allocated "
              + best
              + " heap bytes per iteration; budget is "
              + maxBytesPerUnit
              + "; rounds: ["
              + series
              + "]");
    }
    return best;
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
