package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import java.time.Duration;

/**
 * The code generation settings of one database (design D10).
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
 * @param adaptiveBatchThreshold batches an adaptive region evaluates, summed over the executions of
 *     its prepared statement, before it requests compilation
 * @param compileThreads the background compile workers of adaptive mode
 * @param compileQueueCapacity the bound of the background compile queue of adaptive mode
 */
public record CodegenOptions(
    Mode mode,
    int tieredThreshold,
    int cacheCapacity,
    int maxMethodBytes,
    Duration compileTimeout,
    boolean verify,
    Fault fault,
    int adaptiveBatchThreshold,
    int compileThreads,
    int compileQueueCapacity) {

  /**
   * The default bytecode budget: C2's {@code HugeMethodLimit}, above which it does not compile a
   * method.
   */
  public static final int HUGE_METHOD_LIMIT = 8000;

  /** Nodes per generated method; a longer run is split into the next method. */
  static final int MAX_NODES_PER_RUN = 64;

  /** When regions are compiled. */
  public enum Mode {
    /** Never compile; every region runs on its scalar evaluators. */
    INTERPRETED,
    /** Compile every eligible region when the statement is prepared. */
    EAGER,
    /** Run scalar for {@code tieredThreshold} executions, then compile before the next one. */
    TIERED,
    /**
     * Start scalar and compile in the background once a region's batch count reaches its threshold.
     */
    ADAPTIVE
  }

  /** Injected failures for tests of the fallback and verification paths. */
  public enum Fault {
    NONE,
    /** Every compilation fails as if the class had been rejected at definition. */
    COMPILE_FAILURE,
    /** Generated stages drop the first surviving row of every refined batch. */
    WRONG_RESULT
  }

  public CodegenOptions {
    if (mode == null || compileTimeout == null || fault == null) {
      throw new IllegalArgumentException("mode, compile timeout, and fault are required");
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
    if (adaptiveBatchThreshold < 1) {
      throw new IllegalArgumentException(
          "the adaptive batch threshold must be at least 1: " + adaptiveBatchThreshold);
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
   * Interpreted execution (no compilation), threshold 2, 256 cached classes, the {@link
   * #HUGE_METHOD_LIMIT} bytecode budget, verification off. Eager, tiered, and verified compilation
   * are opt-in through {@link #withMode} and {@link #withVerify}.
   */
  public static CodegenOptions defaults() {
    return new CodegenOptions(
        Mode.INTERPRETED,
        2,
        256,
        HUGE_METHOD_LIMIT,
        Duration.ofMillis(Limits.CODEGEN_COMPILE_TIMEOUT_MILLIS),
        false,
        Fault.NONE,
        DEFAULT_ADAPTIVE_BATCH_THRESHOLD,
        DEFAULT_COMPILE_THREADS,
        DEFAULT_COMPILE_QUEUE_CAPACITY);
  }

  /** The change 104 tiering policy: no region is compiled before it processed 10 000 batches. */
  public static final int DEFAULT_ADAPTIVE_BATCH_THRESHOLD = 10_000;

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
        adaptiveBatchThreshold,
        compileThreads,
        compileQueueCapacity);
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
        adaptiveBatchThreshold,
        compileThreads,
        compileQueueCapacity);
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
        adaptiveBatchThreshold,
        compileThreads,
        compileQueueCapacity);
  }

  /** These options with adaptive batch threshold {@code adaptiveBatchThreshold}. */
  public CodegenOptions withAdaptiveBatchThreshold(int adaptiveBatchThreshold) {
    return new CodegenOptions(
        mode,
        tieredThreshold,
        cacheCapacity,
        maxMethodBytes,
        compileTimeout,
        verify,
        fault,
        adaptiveBatchThreshold,
        compileThreads,
        compileQueueCapacity);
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
        adaptiveBatchThreshold,
        compileThreads,
        compileQueueCapacity);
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
        adaptiveBatchThreshold,
        compileThreads,
        compileQueueCapacity);
  }
}
