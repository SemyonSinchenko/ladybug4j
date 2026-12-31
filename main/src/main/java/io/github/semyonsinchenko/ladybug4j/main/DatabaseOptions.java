package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.SharedMemoryBudget;
import io.github.semyonsinchenko.ladybug4j.common.memory.accounting.MemorySizes;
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
 * @param codegen when and how expression-stage regions are compiled; {@code null} for no code
 *     generation, the only choice when the optional {@code codegen} module is absent
 * @param exclusiveReads whether queries hold a shared lock on the data file while they run, so no
 *     native writer can checkpoint it underneath them and each query validates the file once
 *     instead of before every result batch. Off by default: while a query holds the lock, a native
 *     read-write process cannot open the database
 * @param temporalAdjacency whether temporal adjacencies are built: {@code AUTO} by default
 * @param optimizerRules the built-in and user optimizer rules added to the default pass sequence:
 *     by default the built-in rules on by default; validated when the database opens
 * @param work the work directory, spill quota and stage-profile opt-in: none by default (spilling
 *     off, no stage profile on disk); a configured directory is checked, and created when missing,
 *     when the database opens
 * @param resultFormats the result formats connections may select: the built-in Arrow format first
 * @param storageProviders the storage providers and the one the database opens with: the built-in
 *     native provider first and selected by default
 * @param byteSources the byte sources that serve locations by scheme: the built-in local files
 *     first
 * @param functionLibraries the plugin function libraries registered after the built-in functions;
 *     checked when the database opens
 * @param maxRunningQueries how many executions of all connections may produce results at once;
 *     later ones wait in arrival order for at most {@code memoryWaitTimeout}. {@code 0}, the
 *     default, admits every execution at once
 * @param maxQueuedQueries how many executions may wait for a running slot at once; one more fails
 *     at once with {@code LBJ-processor-admission-rejected}. {@code 0}, the default, bounds no
 *     queue
 * @param sharedBudget the process-level budget the database budget also draws from, or {@code
 *     null}, the default, for a budget of its own; with one, the database budget is the smaller of
 *     {@code memoryBudgetBytes} and the shared budget
 * @param planCacheEntries how many query texts the database keeps plans for, shared by its
 *     connections, the least recently used evicted: {@value #DEFAULT_PLAN_CACHE_ENTRIES} by
 *     default; {@code 0} caches no plan
 * @param adaptivePlans whether an execution may re-plan the rest of its query once a one-row result
 *     is known ({@code AdaptivePlans}): on by default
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
    WorkDirectory work,
    ResultFormats resultFormats,
    StorageProviders storageProviders,
    ByteSources byteSources,
    FunctionLibraries functionLibraries,
    int maxRunningQueries,
    int maxQueuedQueries,
    SharedMemoryBudget sharedBudget,
    int planCacheEntries,
    boolean adaptivePlans) {

  /** The default per-query native memory limit: unlimited, so the effective limit is the budget. */
  public static final long DEFAULT_QUERY_MEMORY_LIMIT = Limits.DEFAULT_QUERY_MEMORY_BYTES;

  /** The default number of query texts whose plans the database keeps. */
  public static final int DEFAULT_PLAN_CACHE_ENTRIES = 256;

  /** The default bounded wait of a memory reservation. */
  public static final Duration DEFAULT_MEMORY_WAIT_TIMEOUT =
      Duration.ofMillis(Limits.MEMORY_WAIT_TIMEOUT_MILLIS);

  public DatabaseOptions {
    if (execution == null
        || memoryWaitTimeout == null
        || temporalAdjacency == null
        || optimizerRules == null
        || work == null
        || resultFormats == null
        || storageProviders == null
        || byteSources == null
        || functionLibraries == null) {
      throw new IllegalArgumentException(
          "execution, memory wait timeout, temporal adjacency, optimizer rule, work directory,"
              + " result format, storage provider, byte source, and function library options are"
              + " required");
    }
    if (queryMemoryLimitBytes <= 0) {
      throw new IllegalArgumentException(
          "queryMemoryLimitBytes must be positive: " + queryMemoryLimitBytes);
    }
    if (memoryBudgetBytes <= 0) {
      throw new IllegalArgumentException(
          "memoryBudgetBytes must be positive: " + memoryBudgetBytes);
    }
    if (maxQueuedQueries < 0) {
      throw new IllegalArgumentException(
          "maxQueuedQueries must not be negative: " + maxQueuedQueries);
    }
    if (planCacheEntries < 0) {
      throw new IllegalArgumentException(
          "planCacheEntries must not be negative: " + planCacheEntries);
    }
    if (maxRunningQueries < 0) {
      throw new IllegalArgumentException(
          "maxRunningQueries must not be negative: " + maxRunningQueries);
    }
    if (memoryWaitTimeout.isNegative() || memoryWaitTimeout.isZero()) {
      throw new IllegalArgumentException(
          "memoryWaitTimeout must be positive: " + memoryWaitTimeout);
    }
  }

  /**
   * Options without exclusive reads, with the default optimizer rules, and with temporal adjacency
   * {@code AUTO}.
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
        WorkDirectory.NONE,
        ResultFormats.builtIn(),
        StorageProviders.builtIn(),
        ByteSources.builtIn(),
        FunctionLibraries.builtIn(),
        0,
        0,
        null,
        DEFAULT_PLAN_CACHE_ENTRIES,
        true);
  }

  /**
   * The default execution options, per-query limit, memory budget, memory wait, and the default
   * code generation options, or none without the {@code codegen} module.
   */
  /**
   * Whether the optional {@code codegen} module is present; without it {@link #codegen()} is {@code
   * null} by default and the database runs interpreted.
   */
  public static boolean codegenAvailable() {
    return CodegenSupport.AVAILABLE;
  }

  public static DatabaseOptions defaults() {
    return new DatabaseOptions(
        ExecutionOptions.defaults(),
        DEFAULT_QUERY_MEMORY_LIMIT,
        defaultMemoryBudgetBytes(),
        DEFAULT_MEMORY_WAIT_TIMEOUT,
        CodegenSupport.defaultOptions());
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
        work,
        resultFormats,
        storageProviders,
        byteSources,
        functionLibraries,
        maxRunningQueries,
        maxQueuedQueries,
        sharedBudget,
        planCacheEntries,
        adaptivePlans);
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
        work,
        resultFormats,
        storageProviders,
        byteSources,
        functionLibraries,
        maxRunningQueries,
        maxQueuedQueries,
        sharedBudget,
        planCacheEntries,
        adaptivePlans);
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
        work,
        resultFormats,
        storageProviders,
        byteSources,
        functionLibraries,
        maxRunningQueries,
        maxQueuedQueries,
        sharedBudget,
        planCacheEntries,
        adaptivePlans);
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
        work,
        resultFormats,
        storageProviders,
        byteSources,
        functionLibraries,
        maxRunningQueries,
        maxQueuedQueries,
        sharedBudget,
        planCacheEntries,
        adaptivePlans);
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
        work,
        resultFormats,
        storageProviders,
        byteSources,
        functionLibraries,
        maxRunningQueries,
        maxQueuedQueries,
        sharedBudget,
        planCacheEntries,
        adaptivePlans);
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
        work,
        resultFormats,
        storageProviders,
        byteSources,
        functionLibraries,
        maxRunningQueries,
        maxQueuedQueries,
        sharedBudget,
        planCacheEntries,
        adaptivePlans);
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
        work,
        resultFormats,
        storageProviders,
        byteSources,
        functionLibraries,
        maxRunningQueries,
        maxQueuedQueries,
        sharedBudget,
        planCacheEntries,
        adaptivePlans);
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
        work,
        resultFormats,
        storageProviders,
        byteSources,
        functionLibraries,
        maxRunningQueries,
        maxQueuedQueries,
        sharedBudget,
        planCacheEntries,
        adaptivePlans);
  }

  /** These options with {@code resultFormats}; see {@link ResultFormats}. */
  public DatabaseOptions withResultFormats(ResultFormats resultFormats) {
    return new DatabaseOptions(
        execution,
        queryMemoryLimitBytes,
        memoryBudgetBytes,
        memoryWaitTimeout,
        codegen,
        exclusiveReads,
        temporalAdjacency,
        optimizerRules,
        work,
        resultFormats,
        storageProviders,
        byteSources,
        functionLibraries,
        maxRunningQueries,
        maxQueuedQueries,
        sharedBudget,
        planCacheEntries,
        adaptivePlans);
  }

  /** These options with {@code storageProviders}; see {@link StorageProviders}. */
  public DatabaseOptions withStorageProviders(StorageProviders storageProviders) {
    return new DatabaseOptions(
        execution,
        queryMemoryLimitBytes,
        memoryBudgetBytes,
        memoryWaitTimeout,
        codegen,
        exclusiveReads,
        temporalAdjacency,
        optimizerRules,
        work,
        resultFormats,
        storageProviders,
        byteSources,
        functionLibraries,
        maxRunningQueries,
        maxQueuedQueries,
        sharedBudget,
        planCacheEntries,
        adaptivePlans);
  }

  /** The spill directory and quota under the work directory; spilling off without one. */
  public SpillOptions spill() {
    return work.spill();
  }

  /** These options with {@code work}. */
  public DatabaseOptions withWork(WorkDirectory work) {
    return new DatabaseOptions(
        execution,
        queryMemoryLimitBytes,
        memoryBudgetBytes,
        memoryWaitTimeout,
        codegen,
        exclusiveReads,
        temporalAdjacency,
        optimizerRules,
        work,
        resultFormats,
        storageProviders,
        byteSources,
        functionLibraries,
        maxRunningQueries,
        maxQueuedQueries,
        sharedBudget,
        planCacheEntries,
        adaptivePlans);
  }

  /** These options with {@code byteSources}; see {@link ByteSources}. */
  public DatabaseOptions withByteSources(ByteSources byteSources) {
    return new DatabaseOptions(
        execution,
        queryMemoryLimitBytes,
        memoryBudgetBytes,
        memoryWaitTimeout,
        codegen,
        exclusiveReads,
        temporalAdjacency,
        optimizerRules,
        work,
        resultFormats,
        storageProviders,
        byteSources,
        functionLibraries,
        maxRunningQueries,
        maxQueuedQueries,
        sharedBudget,
        planCacheEntries,
        adaptivePlans);
  }

  /** These options with {@code functionLibraries}; see {@link FunctionLibraries}. */
  public DatabaseOptions withFunctionLibraries(FunctionLibraries functionLibraries) {
    return new DatabaseOptions(
        execution,
        queryMemoryLimitBytes,
        memoryBudgetBytes,
        memoryWaitTimeout,
        codegen,
        exclusiveReads,
        temporalAdjacency,
        optimizerRules,
        work,
        resultFormats,
        storageProviders,
        byteSources,
        functionLibraries,
        maxRunningQueries,
        maxQueuedQueries,
        sharedBudget,
        planCacheEntries,
        adaptivePlans);
  }

  /** These options with at most {@code maxRunningQueries} executions running at once. */
  public DatabaseOptions withMaxRunningQueries(int maxRunningQueries) {
    return new DatabaseOptions(
        execution,
        queryMemoryLimitBytes,
        memoryBudgetBytes,
        memoryWaitTimeout,
        codegen,
        exclusiveReads,
        temporalAdjacency,
        optimizerRules,
        work,
        resultFormats,
        storageProviders,
        byteSources,
        functionLibraries,
        maxRunningQueries,
        maxQueuedQueries,
        sharedBudget,
        planCacheEntries,
        adaptivePlans);
  }

  /** These options with at most {@code maxQueuedQueries} executions waiting for a slot. */
  public DatabaseOptions withMaxQueuedQueries(int maxQueuedQueries) {
    return new DatabaseOptions(
        execution,
        queryMemoryLimitBytes,
        memoryBudgetBytes,
        memoryWaitTimeout,
        codegen,
        exclusiveReads,
        temporalAdjacency,
        optimizerRules,
        work,
        resultFormats,
        storageProviders,
        byteSources,
        functionLibraries,
        maxRunningQueries,
        maxQueuedQueries,
        sharedBudget,
        planCacheEntries,
        adaptivePlans);
  }

  /**
   * These options drawing the database budget also from {@code sharedBudget}; {@code null} for a
   * budget of its own.
   */
  public DatabaseOptions withSharedBudget(SharedMemoryBudget sharedBudget) {
    return new DatabaseOptions(
        execution,
        queryMemoryLimitBytes,
        memoryBudgetBytes,
        memoryWaitTimeout,
        codegen,
        exclusiveReads,
        temporalAdjacency,
        optimizerRules,
        work,
        resultFormats,
        storageProviders,
        byteSources,
        functionLibraries,
        maxRunningQueries,
        maxQueuedQueries,
        sharedBudget,
        planCacheEntries,
        adaptivePlans);
  }

  /** These options keeping plans for at most {@code planCacheEntries} query texts; 0 for none. */
  public DatabaseOptions withPlanCacheEntries(int planCacheEntries) {
    return new DatabaseOptions(
        execution,
        queryMemoryLimitBytes,
        memoryBudgetBytes,
        memoryWaitTimeout,
        codegen,
        exclusiveReads,
        temporalAdjacency,
        optimizerRules,
        work,
        resultFormats,
        storageProviders,
        byteSources,
        functionLibraries,
        maxRunningQueries,
        maxQueuedQueries,
        sharedBudget,
        planCacheEntries,
        adaptivePlans);
  }

  /** These options with adaptive re-planning on or off; see {@code adaptivePlans}. */
  public DatabaseOptions withAdaptivePlans(boolean adaptivePlans) {
    return new DatabaseOptions(
        execution,
        queryMemoryLimitBytes,
        memoryBudgetBytes,
        memoryWaitTimeout,
        codegen,
        exclusiveReads,
        temporalAdjacency,
        optimizerRules,
        work,
        resultFormats,
        storageProviders,
        byteSources,
        functionLibraries,
        maxRunningQueries,
        maxQueuedQueries,
        sharedBudget,
        planCacheEntries,
        adaptivePlans);
  }
}
