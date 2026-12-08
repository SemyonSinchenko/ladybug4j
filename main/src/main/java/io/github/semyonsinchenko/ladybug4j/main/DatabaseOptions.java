package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemorySizes;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillOptions;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerRules;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import java.lang.management.ManagementFactory;
import java.time.Duration;

/**
 * The options of an opened read-only database: the execution limits every query uses, the database
 * memory budget and the per-query limit within it, the bounded memory wait, and the code generation
 * settings.
 *
 * <p>Native counterpart: the {@code SystemConfig} of {@code src/include/main/db_config.h} ({@code
 * maxNumThreads}, {@code bufferPoolSize}).
 *
 * @param execution worker count and finite query and join timeouts
 * @param queryMemoryLimitBytes the hard limit of each query's memory governor; the effective limit
 *     is the smaller of this and the budget. The default is unlimited ({@link Long#MAX_VALUE}), so
 *     by default a query may use the whole budget, as in native
 * @param memoryBudgetBytes the database memory budget every pool draws from; positive
 * @param memoryWaitTimeout how long a reservation that does not fit the budget waits; positive
 * @param codegen when and how expression-stage regions are compiled
 * @param exclusiveReads whether queries hold a shared lock on the data file while they run, so no
 *     native writer can checkpoint it underneath them and each query validates the file once
 *     instead of before every result batch (change 131.1). Off by default: while a query holds the
 *     lock, a native read-write process cannot open the database
 * @param temporalAdjacency whether temporal adjacencies are built (change 149): {@code AUTO} by
 *     default
 * @param optimizerRules the opt-in and user optimizer rules added to the default pass sequence
 *     (change 161), none by default; validated when the database opens
 * @param spill the spill directory and quota (change 137): spilling is off by default; a configured
 *     directory is checked, and created when missing, when the database opens
 */
public record DatabaseOptions(
    ExecutionOptions execution,
    long queryMemoryLimitBytes,
    long memoryBudgetBytes,
    Duration memoryWaitTimeout,
    CodegenOptions codegen,
    boolean exclusiveReads,
    TemporalAdjacencyOptions temporalAdjacency,
    OptimizerRules optimizerRules,
    SpillOptions spill) {

  /** The default per-query native memory limit: unlimited, so the effective limit is the budget. */
  public static final long DEFAULT_QUERY_MEMORY_LIMIT = Limits.DEFAULT_QUERY_MEMORY_BYTES;

  /** The default bounded wait of a memory reservation. */
  public static final Duration DEFAULT_MEMORY_WAIT_TIMEOUT =
      Duration.ofMillis(Limits.MEMORY_WAIT_TIMEOUT_MILLIS);

  public DatabaseOptions {
    if (execution == null
        || codegen == null
        || memoryWaitTimeout == null
        || temporalAdjacency == null
        || optimizerRules == null
        || spill == null) {
      throw new IllegalArgumentException(
          "execution, memory wait timeout, codegen, temporal adjacency, optimizer rule, and spill"
              + " options are required");
    }
    if (queryMemoryLimitBytes <= 0) {
      throw new IllegalArgumentException(
          "queryMemoryLimitBytes must be positive: " + queryMemoryLimitBytes);
    }
    if (memoryBudgetBytes <= 0) {
      throw new IllegalArgumentException(
          "memoryBudgetBytes must be positive: " + memoryBudgetBytes);
    }
    if (memoryWaitTimeout.isNegative() || memoryWaitTimeout.isZero()) {
      throw new IllegalArgumentException(
          "memoryWaitTimeout must be positive: " + memoryWaitTimeout);
    }
  }

  /**
   * Options without exclusive reads or optimizer rules, and with temporal adjacency {@code AUTO}.
   */
  public DatabaseOptions(
      ExecutionOptions execution,
      long queryMemoryLimitBytes,
      long memoryBudgetBytes,
      Duration memoryWaitTimeout,
      CodegenOptions codegen) {
    this(
        execution,
        queryMemoryLimitBytes,
        memoryBudgetBytes,
        memoryWaitTimeout,
        codegen,
        false,
        TemporalAdjacencyOptions.auto(),
        OptimizerRules.none(),
        SpillOptions.OFF);
  }

  /**
   * The default execution options, per-query limit, memory budget, memory wait, and interpreted
   * execution (no code generation).
   */
  public static DatabaseOptions defaults() {
    return new DatabaseOptions(
        ExecutionOptions.defaults(),
        DEFAULT_QUERY_MEMORY_LIMIT,
        defaultMemoryBudgetBytes(),
        DEFAULT_MEMORY_WAIT_TIMEOUT,
        CodegenOptions.defaults());
  }

  /**
   * The default budget: {@link Limits#DEFAULT_BUFFER_POOL_PERCENT_OF_PHYSICAL} percent of the
   * physical memory the JDK reports for this process, which is container-aware.
   */
  public static long defaultMemoryBudgetBytes() {
    long physical =
        ((com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean())
            .getTotalMemorySize();
    if (physical <= 0) {
      throw new IllegalStateException("the JDK reports no physical memory size: " + physical);
    }
    return MemorySizes.checkedMultiply(
            physical / 100, Limits.DEFAULT_BUFFER_POOL_PERCENT_OF_PHYSICAL)
        + physical % 100 * Limits.DEFAULT_BUFFER_POOL_PERCENT_OF_PHYSICAL / 100;
  }

  /** The smaller of the per-query limit and the budget. */
  public long effectiveQueryMemoryLimitBytes() {
    return Math.min(queryMemoryLimitBytes, memoryBudgetBytes);
  }

  /** These options with {@code execution}. */
  public DatabaseOptions withExecution(ExecutionOptions execution) {
    return new DatabaseOptions(
        execution,
        queryMemoryLimitBytes,
        memoryBudgetBytes,
        memoryWaitTimeout,
        codegen,
        exclusiveReads,
        temporalAdjacency,
        optimizerRules,
        spill);
  }

  /** These options with the per-query limit {@code queryMemoryLimitBytes}. */
  public DatabaseOptions withQueryMemoryLimitBytes(long queryMemoryLimitBytes) {
    return new DatabaseOptions(
        execution,
        queryMemoryLimitBytes,
        memoryBudgetBytes,
        memoryWaitTimeout,
        codegen,
        exclusiveReads,
        temporalAdjacency,
        optimizerRules,
        spill);
  }

  /** These options with the memory budget {@code memoryBudgetBytes}. */
  public DatabaseOptions withMemoryBudgetBytes(long memoryBudgetBytes) {
    return new DatabaseOptions(
        execution,
        queryMemoryLimitBytes,
        memoryBudgetBytes,
        memoryWaitTimeout,
        codegen,
        exclusiveReads,
        temporalAdjacency,
        optimizerRules,
        spill);
  }

  /** These options with the memory wait {@code memoryWaitTimeout}. */
  public DatabaseOptions withMemoryWaitTimeout(Duration memoryWaitTimeout) {
    return new DatabaseOptions(
        execution,
        queryMemoryLimitBytes,
        memoryBudgetBytes,
        memoryWaitTimeout,
        codegen,
        exclusiveReads,
        temporalAdjacency,
        optimizerRules,
        spill);
  }

  /** These options with {@code codegen}. */
  public DatabaseOptions withCodegen(CodegenOptions codegen) {
    return new DatabaseOptions(
        execution,
        queryMemoryLimitBytes,
        memoryBudgetBytes,
        memoryWaitTimeout,
        codegen,
        exclusiveReads,
        temporalAdjacency,
        optimizerRules,
        spill);
  }

  /** These options with exclusive reads on or off; see {@code exclusiveReads}. */
  public DatabaseOptions withExclusiveReads(boolean exclusiveReads) {
    return new DatabaseOptions(
        execution,
        queryMemoryLimitBytes,
        memoryBudgetBytes,
        memoryWaitTimeout,
        codegen,
        exclusiveReads,
        temporalAdjacency,
        optimizerRules,
        spill);
  }

  /** These options with {@code temporalAdjacency}; see {@link TemporalAdjacencyOptions}. */
  public DatabaseOptions withTemporalAdjacency(TemporalAdjacencyOptions temporalAdjacency) {
    return new DatabaseOptions(
        execution,
        queryMemoryLimitBytes,
        memoryBudgetBytes,
        memoryWaitTimeout,
        codegen,
        exclusiveReads,
        temporalAdjacency,
        optimizerRules,
        spill);
  }

  /** These options with {@code optimizerRules}; see {@link OptimizerRules}. */
  public DatabaseOptions withOptimizerRules(OptimizerRules optimizerRules) {
    return new DatabaseOptions(
        execution,
        queryMemoryLimitBytes,
        memoryBudgetBytes,
        memoryWaitTimeout,
        codegen,
        exclusiveReads,
        temporalAdjacency,
        optimizerRules,
        spill);
  }

  /** These options with {@code spill}. */
  public DatabaseOptions withSpill(SpillOptions spill) {
    return new DatabaseOptions(
        execution,
        queryMemoryLimitBytes,
        memoryBudgetBytes,
        memoryWaitTimeout,
        codegen,
        exclusiveReads,
        temporalAdjacency,
        optimizerRules,
        spill);
  }
}
