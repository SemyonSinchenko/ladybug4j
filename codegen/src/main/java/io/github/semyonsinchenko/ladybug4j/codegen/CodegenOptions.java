package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import java.time.Duration;

/**
 * The code generation settings of one database.
 *
 * <p>Lifetime: immutable configuration.
 *
 * @param mode when regions are compiled
 * @param tieredThreshold scalar executions of a statement before tiered mode compiles it
 * @param cacheCapacity the bound of the database's stage cache, in compiled classes
 * @param maxMethodBytes the bytecode budget: the most bytes of code one method of a generated class
 *     may have
 * @param compileTimeout how long a statement waits for a concurrent compilation of its stage
 * @param verify whether every batch also runs on the scalar evaluators and is compared
 * @param fault test and debug fault injection; {@link Fault#NONE} in normal operation
 * @param adaptiveTimeBudget the interpreted time an adaptive region spends evaluating its own
 *     operators, summed over the executions of its prepared statement, before it requests
 *     compilation; zero requests it after the first flushed batch
 * @param compileThreads the background compile workers of adaptive mode
 * @param compileQueueCapacity the bound of the background compile queue of adaptive mode
 * @param warmUp how a region spends its warm-up share: {@link WarmUp#SHARE} by default, which
 *     measured 0.91-0.92 of {@link WarmUp#RUNS} on cold 20-run totals (temporal and compute suites,
 *     AWS c7i, 1 worker) and neutral on cold LDBC
 * @param stageSeed whether adaptive mode treats the stage keys of the shipped seed (the keys a
 *     committed training workload prepares) as having reached the budget, so they compile at their
 *     first flush; off by default until measured
 */
public record CodegenOptions(
    Mode mode,
    int tieredThreshold,
    int cacheCapacity,
    int maxMethodBytes,
    Duration compileTimeout,
    boolean verify,
    Fault fault,
    Duration adaptiveTimeBudget,
    int compileThreads,
    int compileQueueCapacity,
    WarmUp warmUp,
    boolean stageSeed) {

  /**
   * The default bytecode budget: C2's {@code HugeMethodLimit}, above which it does not compile a
   * method.
   */
  public static final int HUGE_METHOD_LIMIT = 8000;

  /** Nodes per generated method; a longer run is split into the next method. */
  static final int MAX_NODES_PER_RUN = 64;

  /**
   * The method size a stage class is split to: a class with a larger method is partitioned again
   * with fewer nodes per run ({@link StageCompiler#NODES_PER_RUN}) while that makes its largest
   * method smaller. Above about 5,000 bytes of code a generated method's C2-compiled form slowed
   * per fused term by an order of magnitude, and above about 6,200 bytes its C2 compile took
   * seconds instead of hundreds of milliseconds (AWS c7i, JDK 25, one fused aggregate update
   * growing one term per step); another JDK or host re-opens the value.
   */
  static final int SPLIT_METHOD_BYTES = 5000;

  /** When regions are compiled. */
  public enum Mode {
    /** Never compile; every region runs on its scalar evaluators. */
    INTERPRETED,
    /** Compile every eligible region when the statement is prepared. */
    EAGER,
    /** Run scalar for {@code tieredThreshold} executions, then compile before the next one. */
    TIERED,
    /**
     * Start scalar and compile in the background once a region's interpreted time reaches its
     * budget.
     */
    ADAPTIVE
  }

  /** Injected failures and forced forms for tests of the fallback, verification and flavors. */
  public enum Fault {
    NONE,
    /** Every compilation fails as if the class had been rejected at definition. */
    COMPILE_FAILURE,
    /** Generated stages drop the first surviving row of every refined batch. */
    WRONG_RESULT,
    /**
     * Generated operator stages give a wrong result: a key hash stage flips the first tuple's hash,
     * a top-k stage one byte of the first record, an aggregate update weighs its first counting or
     * summing aggregate once more.
     */
    WRONG_OPERATOR_RESULT,
    /**
     * Compiled stages use their scalar loops only, without Vector API flavors: the forced-flavor
     * mode differential tests and benchmarks compare against.
     */
    SCALAR_FLAVORS
  }

  /**
   * How a region spends the warm-up of a newly defined class. A class is warm after at least {@code
   * StageDemand.WARM_RUNS} warm-up evaluations, C2's thresholds passed, the compile time after them
   * and a settled time per row (or a bounded number of quanta).
   */
  public enum WarmUp {
    /** One warm-up quantum per region boundary; the measurement control. */
    RUNS,
    /**
     * A region's boundary runs quanta until the class is warm, a quantum fails, or the key's
     * warm-up share is spent, so interpreted time of earlier executions buys warm-up now.
     */
    SHARE;

    /** Whether a region's boundary spends the whole remaining warm-up share. */
    public boolean spendsShare() {
      return switch (this) {
        case RUNS -> false;
        case SHARE -> true;
      };
    }
  }

  public CodegenOptions {
    if (mode == null
        || compileTimeout == null
        || fault == null
        || adaptiveTimeBudget == null
        || warmUp == null) {
      throw new IllegalArgumentException(
          "mode, compile timeout, fault, adaptive time budget, and warm-up are required");
    }
    if (tieredThreshold < 0 || cacheCapacity < 1 || maxMethodBytes < 1) {
      throw new IllegalArgumentException(
          "invalid threshold, capacity, or bytecode budget: "
              + tieredThreshold
              + ", "
              + cacheCapacity
              + ", "
              + maxMethodBytes);
    }
    if (compileTimeout.isNegative() || compileTimeout.isZero()) {
      throw new IllegalArgumentException("the compile timeout must be positive: " + compileTimeout);
    }
    if (adaptiveTimeBudget.isNegative()) {
      throw new IllegalArgumentException(
          "the adaptive time budget must not be negative: " + adaptiveTimeBudget);
    }
    if (compileThreads < 1) {
      throw new IllegalArgumentException(
          "the compile thread count must be at least 1: " + compileThreads);
    }
    if (compileQueueCapacity < 1) {
      throw new IllegalArgumentException(
          "the compile queue capacity must be at least 1: " + compileQueueCapacity);
    }
  }

  /**
   * Adaptive execution (interpreted until a region's measured time pays for a compile, then the
   * faster of the two paths per morsel), threshold 2, 256 cached classes, the {@link
   * #HUGE_METHOD_LIMIT} bytecode budget, verification off. Interpreted, eager, tiered, and verified
   * compilation are chosen through {@link #withMode} and {@link #withVerify}.
   */
  public static CodegenOptions defaults() {
    return new CodegenOptions(
        Mode.ADAPTIVE,
        2,
        256,
        HUGE_METHOD_LIMIT,
        Duration.ofMillis(Limits.CODEGEN_COMPILE_TIMEOUT_MILLIS),
        false,
        Fault.NONE,
        DEFAULT_ADAPTIVE_TIME_BUDGET,
        DEFAULT_COMPILE_THREADS,
        DEFAULT_COMPILE_QUEUE_CAPACITY,
        WarmUp.SHARE,
        false);
  }

  /**
   * The adaptive trigger: a region compiles once it spent 200 ms interpreted, the budget that
   * measured best against the former 10 000-batch constant.
   */
  public static final Duration DEFAULT_ADAPTIVE_TIME_BUDGET = Duration.ofMillis(200);

  /** One background compile worker; the compile pool is separate from the query workers. */
  public static final int DEFAULT_COMPILE_THREADS = 1;

  /** Sixteen queued compile requests; more requests fall back with {@code QUEUE_FULL}. */
  public static final int DEFAULT_COMPILE_QUEUE_CAPACITY = 16;

  /** These options in {@code mode}. */
  public CodegenOptions withMode(Mode mode) {
    return new CodegenOptions(
        mode,
        tieredThreshold,
        cacheCapacity,
        maxMethodBytes,
        compileTimeout,
        verify,
        fault,
        adaptiveTimeBudget,
        compileThreads,
        compileQueueCapacity,
        warmUp,
        stageSeed);
  }

  /** These options with verification on or off. */
  public CodegenOptions withVerify(boolean verify) {
    return new CodegenOptions(
        mode,
        tieredThreshold,
        cacheCapacity,
        maxMethodBytes,
        compileTimeout,
        verify,
        fault,
        adaptiveTimeBudget,
        compileThreads,
        compileQueueCapacity,
        warmUp,
        stageSeed);
  }

  /** These options with {@code fault} injected. */
  public CodegenOptions withFault(Fault fault) {
    return new CodegenOptions(
        mode,
        tieredThreshold,
        cacheCapacity,
        maxMethodBytes,
        compileTimeout,
        verify,
        fault,
        adaptiveTimeBudget,
        compileThreads,
        compileQueueCapacity,
        warmUp,
        stageSeed);
  }

  /** These options with the adaptive time budget {@code adaptiveTimeBudget}. */
  public CodegenOptions withAdaptiveTimeBudget(Duration adaptiveTimeBudget) {
    return new CodegenOptions(
        mode,
        tieredThreshold,
        cacheCapacity,
        maxMethodBytes,
        compileTimeout,
        verify,
        fault,
        adaptiveTimeBudget,
        compileThreads,
        compileQueueCapacity,
        warmUp,
        stageSeed);
  }

  /** These options with {@code compileThreads} background compile workers. */
  public CodegenOptions withCompileThreads(int compileThreads) {
    return new CodegenOptions(
        mode,
        tieredThreshold,
        cacheCapacity,
        maxMethodBytes,
        compileTimeout,
        verify,
        fault,
        adaptiveTimeBudget,
        compileThreads,
        compileQueueCapacity,
        warmUp,
        stageSeed);
  }

  /** These options with a bounded compile queue of {@code compileQueueCapacity} requests. */
  public CodegenOptions withCompileQueueCapacity(int compileQueueCapacity) {
    return new CodegenOptions(
        mode,
        tieredThreshold,
        cacheCapacity,
        maxMethodBytes,
        compileTimeout,
        verify,
        fault,
        adaptiveTimeBudget,
        compileThreads,
        compileQueueCapacity,
        warmUp,
        stageSeed);
  }

  /** These options with the warm rule {@code warmUp}. */
  public CodegenOptions withWarmUp(WarmUp warmUp) {
    return new CodegenOptions(
        mode,
        tieredThreshold,
        cacheCapacity,
        maxMethodBytes,
        compileTimeout,
        verify,
        fault,
        adaptiveTimeBudget,
        compileThreads,
        compileQueueCapacity,
        warmUp,
        stageSeed);
  }

  /** These options with the shipped stage seed read or ignored. */
  public CodegenOptions withStageSeed(boolean stageSeed) {
    return new CodegenOptions(
        mode,
        tieredThreshold,
        cacheCapacity,
        maxMethodBytes,
        compileTimeout,
        verify,
        fault,
        adaptiveTimeBudget,
        compileThreads,
        compileQueueCapacity,
        warmUp,
        stageSeed);
  }
}
