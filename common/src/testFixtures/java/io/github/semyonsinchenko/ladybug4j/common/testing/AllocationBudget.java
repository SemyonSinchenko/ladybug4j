package io.github.semyonsinchenko.ladybug4j.common.testing;

import java.lang.management.ManagementFactory;
import java.util.function.LongSupplier;

/**
 * Steady-state heap allocation measurement for hot-path budget tests (project/test-policy
 * "Steady-state allocation measurement"). Measures the bytes the current thread allocates through
 * {@code com.sun.management.ThreadMXBean} around a body that runs one unit (a batch, a row, a
 * morsel, a bound node) per call.
 *
 * <p>A measured round runs the body {@code n} times and then {@code 2n} times and takes the growth
 * between the two runs: the bytes of {@code n} extra units. Allocation that does not depend on the
 * number of units, such as the measurement bracket itself or a one-off lambda capture, cancels out.
 * The growth is then reduced by a tolerance of {@link #TOLERANCE_OBJECTS} small objects of {@link
 * #OBJECT_BYTES} bytes each, so a stray object from JIT deoptimization, class loading or TLAB
 * bookkeeping does not fail a zero budget, and divided by {@code n}, rounded up. A body that
 * allocates even one byte on every call allocates {@code n} bytes more than the tolerance and still
 * fails.
 *
 * <p>Warm-up is a fixed number of calls, and an assertion measures at most {@link #MAX_ROUNDS}
 * rounds, stopping at the first that meets the budget; there is no wall-time cap, so the outcome
 * does not depend on how fast the machine is. Allocation that only lasts until the JIT has compiled
 * the body is not steady state and stops failing in a later round; a failure lists every round so a
 * falling warm-up ramp is told apart from flat allocation. Budgets are never raised to absorb
 * warm-up.
 *
 * <p>Allocation that happens less often than once per round, such as geometric buffer growth or a
 * pool filling up, can hide in a round that skips it; such allocation must be bounded by a separate
 * assertion (for example a {@code MemoryMetrics} resize or pool-allocation count).
 *
 * <p>Per-thread counters exclude other threads' allocation. The tests that use this helper are
 * tagged {@value #TAG} and run in the serial {@code allocationTest} task after the module tests, so
 * no other test JVM competes for the CPU while the JIT settles. Native allocation and arena
 * creation are not heap bytes: tests assert them through {@code MemoryMetrics} deltas instead.
 */
public final class AllocationBudget {

  /** The JUnit tag of every allocation-budget test; the {@code test} task excludes it. */
  public static final String TAG = "allocation";

  /** Default warmup calls before measurement starts. */
  public static final int DEFAULT_WARMUP = 20_000;

  /** Default calls of the shorter run of a round; the longer run makes twice as many. */
  public static final int DEFAULT_ITERATIONS = 2_000;

  /** The stray objects a round's growth may hold without counting as steady allocation. */
  public static final int TOLERANCE_OBJECTS = 4;

  /** The size counted for one tolerated object: a header and a few fields. */
  public static final int OBJECT_BYTES = 64;

  /** Rounds {@link #bytesPerIteration} measures, reporting the smallest. */
  static final int ROUNDS = 5;

  /** The most rounds a budget assertion measures before it fails. */
  static final int MAX_ROUNDS = 20;

  private static final long TOLERANCE_BYTES = (long) TOLERANCE_OBJECTS * OBJECT_BYTES;

  private static final com.sun.management.ThreadMXBean THREADS = threadBean();

  private AllocationBudget() {}

  /**
   * Runs {@code body} {@code warmup} times, then {@link #ROUNDS} rounds of {@code iterations} and
   * {@code 2 * iterations} calls, and returns the smallest growth per extra call beyond the object
   * tolerance, in heap bytes, rounded up.
   */
  public static long bytesPerIteration(int warmup, int iterations, Runnable body) {
    if (warmup < 0 || iterations < 1) {
      throw new IllegalArgumentException(
          "warmup " + warmup + " and iterations " + iterations + " must be non-negative/positive");
    }
    for (int i = 0; i < warmup; i++) {
      body.run();
    }
    long best = Long.MAX_VALUE;
    for (int round = 0; round < ROUNDS; round++) {
      best = Math.min(best, growthPerCall(iterations, body));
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
   * iterations on the current thread run until one meets the budget, at most {@link #MAX_ROUNDS}.
   *
   * @throws AssertionError naming {@code what}, the bound, and every round on violation
   */
  public static long assertAtMost(String what, long maxBytesPerIteration, Runnable body) {
    for (int i = 0; i < DEFAULT_WARMUP; i++) {
      body.run();
    }
    return assertSteadyState(
        what, maxBytesPerIteration, 0, () -> growthPerCall(DEFAULT_ITERATIONS, body));
  }

  /**
   * Asserts that {@code round}, which runs one measured round and returns its allocated heap bytes
   * per unit (call, batch, morsel), stays within {@code maxBytesPerUnit} in steady state, and
   * returns the smallest round. Runs {@code warmupRounds} unmeasured rounds first, then measures
   * rounds until one meets the budget, at most {@link #MAX_ROUNDS}. The round chooses its own
   * counter, for example the scheduler's worker threads, and should difference two runs of
   * different sizes so that fixed costs cancel.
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
    while (rounds < MAX_ROUNDS) {
      long perUnit = round.getAsLong();
      measured[rounds++] = perUnit;
      best = Math.min(best, perUnit);
      if (best <= maxBytesPerUnit) {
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

  /**
   * One round: the bytes of {@code n} extra calls, the growth from {@code n} to {@code 2n} calls,
   * beyond the object tolerance, per extra call, rounded up.
   */
  private static long growthPerCall(int n, Runnable body) {
    long shorter = allocatedBy(n, body);
    long longer = allocatedBy(2 * n, body);
    long growth = longer - shorter - TOLERANCE_BYTES;
    return Math.max(0, (growth + n - 1) / n);
  }

  private static long allocatedBy(int calls, Runnable body) {
    long before = THREADS.getCurrentThreadAllocatedBytes();
    for (int i = 0; i < calls; i++) {
      body.run();
    }
    return THREADS.getCurrentThreadAllocatedBytes() - before;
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
