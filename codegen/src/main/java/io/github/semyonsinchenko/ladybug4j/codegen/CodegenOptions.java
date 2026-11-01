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
 * @param maxSourceChars the source budget of one generated class
 * @param compileTimeout how long a statement waits for a concurrent compilation of its stage
 * @param denseThreshold the selected fraction of a bitmask at or above which a batch takes the
 *     dense vector path; sparser bitmasks and indexed selections take the scalar selected path
 * @param verify whether every batch also runs on the scalar evaluators and is compared
 * @param fault test and debug fault injection; {@link Fault#NONE} in normal operation
 */
public record CodegenOptions(
    Mode mode,
    int tieredThreshold,
    int cacheCapacity,
    int maxSourceChars,
    Duration compileTimeout,
    double denseThreshold,
    boolean verify,
    Fault fault) {

  /** Nodes per generated method; a longer run is split into the next method. */
  static final int MAX_NODES_PER_RUN = 64;

  /** The initial dense-path threshold, before a measurement sets it (design D14). */
  public static final double DEFAULT_DENSE_THRESHOLD = 0.25;

  /** When regions are compiled. */
  public enum Mode {
    /** Never compile; every region runs on its scalar evaluators. */
    INTERPRETED,
    /** Compile every eligible region when the statement is prepared. */
    EAGER,
    /** Run scalar for {@code tieredThreshold} executions, then compile before the next one. */
    TIERED
  }

  /** Injected failures for tests of the fallback and verification paths. */
  public enum Fault {
    NONE,
    /** Every compilation fails as if Janino had rejected the source. */
    COMPILE_FAILURE,
    /** Generated stages drop the first surviving row of every refined batch. */
    WRONG_RESULT
  }

  public CodegenOptions {
    if (mode == null || compileTimeout == null || fault == null) {
      throw new IllegalArgumentException("mode, compile timeout, and fault are required");
    }
    if (tieredThreshold < 0 || cacheCapacity < 1 || maxSourceChars < 1) {
      throw new IllegalArgumentException(
          "invalid threshold, capacity, or source budget: "
              + tieredThreshold
              + ", "
              + cacheCapacity
              + ", "
              + maxSourceChars);
    }
    if (compileTimeout.isNegative() || compileTimeout.isZero()) {
      throw new IllegalArgumentException("the compile timeout must be positive: " + compileTimeout);
    }
    if (!(denseThreshold >= 0 && denseThreshold <= 1)) {
      throw new IllegalArgumentException("dense threshold outside [0, 1]: " + denseThreshold);
    }
  }

  /**
   * Interpreted execution (no compilation), threshold 2, 256 cached classes, verification off.
   * Eager, tiered, and verified compilation are opt-in through {@link #withMode} and {@link
   * #withVerify}.
   */
  public static CodegenOptions defaults() {
    return new CodegenOptions(
        Mode.INTERPRETED,
        2,
        256,
        200_000,
        Duration.ofMillis(Limits.CODEGEN_COMPILE_TIMEOUT_MILLIS),
        DEFAULT_DENSE_THRESHOLD,
        false,
        Fault.NONE);
  }

  /** These options in {@code mode}. */
  public CodegenOptions withMode(Mode mode) {
    return new CodegenOptions(
        mode,
        tieredThreshold,
        cacheCapacity,
        maxSourceChars,
        compileTimeout,
        denseThreshold,
        verify,
        fault);
  }

  /** These options with verification on or off. */
  public CodegenOptions withVerify(boolean verify) {
    return new CodegenOptions(
        mode,
        tieredThreshold,
        cacheCapacity,
        maxSourceChars,
        compileTimeout,
        denseThreshold,
        verify,
        fault);
  }

  /** These options with {@code fault} injected. */
  public CodegenOptions withFault(Fault fault) {
    return new CodegenOptions(
        mode,
        tieredThreshold,
        cacheCapacity,
        maxSourceChars,
        compileTimeout,
        denseThreshold,
        verify,
        fault);
  }
}
