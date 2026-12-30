package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.ExecutionRegion;
import io.github.semyonsinchenko.ladybug4j.function.hash.VectorHashFunctions;
import java.time.Duration;

/**
 * Execution limits: the worker count of every task, the finite timeouts every wait uses, and the
 * hash-table, hash-join, and aggregate constants.
 *
 * <p>Native counterpart: the {@code threads} and {@code timeout} client settings. Every {@code
 * Future.get}, termination wait, and queue poll uses {@code queryTimeout} or {@code joinTimeout};
 * there is no unbounded wait. The hash-table constants are not user settings: tests and
 * measurements set them to force a table variant, a chunk size, a partition count, or worker
 * directory resets.
 *
 * @param maxThreads the number of workers per task, and the native {@code maxNumThreads} morsel
 *     planning input
 * @param queryTimeout the deadline of one execution, measured from its start
 * @param joinTimeout how long a worker may take to stop after cancellation before the execution
 *     fails with {@link ExecutionTimeoutException}
 * @param joinChunkShift a hash-table entry reference is {@code chunkIndex << joinChunkShift |
 *     localRow}, so a partition holds at most {@code 2^(48 - joinChunkShift)} chunks; a chunk holds
 *     at most {@code min(2^joinChunkShift, 2^20)} rows
 * @param hashPartitionBits a hash table, of a join or an aggregate, has {@code 2^hashPartitionBits}
 *     partitions, chosen by hash bits 52 and up
 * @param directJoinDensity the direct-address join table is chosen when its offset range is at most
 *     this many times the build row count
 * @param directJoinEnabled whether a hash join may choose the direct-address table at all
 * @param vectorIdHash whether hash joins take the vector internal-ID hash path; the default is
 *     {@link VectorHashFunctions#VECTOR_ID_HASH_DEFAULT}, the measured policy
 * @param aggregateDirectorySlots the maximum slot count, a power of two, of each worker's aggregate
 *     pre-aggregation directory; the directory starts smaller and doubles when half full, and at
 *     this maximum the worker resets it after inserting half as many entries
 * @param singleWorkerPipelines whether every pipeline runs one worker whatever {@code maxThreads}
 *     and its source's parallelism; a measurement seam, not a user setting: the scheduler, the
 *     morsel planning, and the memory floor still follow {@code maxThreads}
 * @param executionRegion whether execution governors use the {@code EXECUTION_REGION} segment
 *     lifetime mode, one shared arena per execution (the default); {@code false} gives every owner
 *     its own arena, a measurement seam, not a user setting
 * @param regionSettings the region sizes, or {@code null} for {@code
 *     ExecutionRegion.Settings.defaults} of the query's effective memory limit
 * @param rowsPerWorker a pipeline whose source reports its exact work, the rows its morsels cover,
 *     runs {@code min(maxThreads, ceil(work / rowsPerWorker))} workers, at least one
 * @param splitEveryNodeTable whether a node-table scan with more than one thread splits every table
 *     into row ranges aiming at {@code NodeScanMorsels.MORSELS_PER_THREAD_TARGET} morsels per
 *     thread, not only a table with fewer node groups than {@code maxThreads} (native's rule, kept
 *     with {@code false} and always with one thread); the default {@link
 *     #DEFAULT_SPLIT_EVERY_NODE_TABLE}; a measurement seam, not a user setting
 * @param vectorCapacity the row capacity of every execution vector and data chunk, a power of two
 *     in [{@value #MIN_VECTOR_CAPACITY}, {@value #MAX_VECTOR_CAPACITY}]; every operator, storage
 *     scan, and recursive runtime of the execution sizes its batches and per-batch scratch from it.
 *     Not a user setting: benchmarks set it; the default is {@link #DEFAULT_VECTOR_CAPACITY}
 * @param timeRespecting the time-respecting search mechanisms; not user settings: measurements and
 *     differential tests switch them, the defaults run every kept mechanism
 * @param parallelWalkSources whether a plain recursive walk with many sources and more than one
 *     worker runs its sources on every worker, each with its own runtime; the default {@link
 *     #DEFAULT_PARALLEL_WALK_SOURCES}; a measurement seam, not a user setting
 */
public record ExecutionOptions(
    int maxThreads,
    Duration queryTimeout,
    Duration joinTimeout,
    int joinChunkShift,
    int hashPartitionBits,
    int directJoinDensity,
    boolean directJoinEnabled,
    boolean vectorIdHash,
    int aggregateDirectorySlots,
    boolean singleWorkerPipelines,
    boolean executionRegion,
    ExecutionRegion.Settings regionSettings,
    int rowsPerWorker,
    boolean splitEveryNodeTable,
    int vectorCapacity,
    TimeRespectingSettings timeRespecting,
    boolean parallelWalkSources) {

  /** Ten minutes: the default execution deadline. */
  public static final Duration DEFAULT_QUERY_TIMEOUT =
      Duration.ofMillis(Limits.QUERY_TIMEOUT_MILLIS);

  /** Thirty seconds: the default stop deadline after cancellation. */
  public static final Duration DEFAULT_JOIN_TIMEOUT =
      Duration.ofMillis(Limits.WORKER_STOP_TIMEOUT_MILLIS);

  /**
   * 16384 rows per full hash-table chunk: a chunk amortizes its governor calls over many rows, and
   * a partition may hold {@code 2^34} chunks.
   */
  public static final int DEFAULT_JOIN_CHUNK_SHIFT = 14;

  /** The smallest chunk shift: the first chunk of a partition holds 256 rows. */
  public static final int MIN_JOIN_CHUNK_SHIFT = 8;

  /** The largest chunk shift: a partition then holds at most four chunks. */
  public static final int MAX_JOIN_CHUNK_SHIFT = 46;

  /** Sixteen partitions per hash table. */
  public static final int DEFAULT_HASH_PARTITION_BITS = 4;

  /** At most 256 partitions: the partition field is hash bits 52-59. */
  public static final int MAX_HASH_PARTITION_BITS = 8;

  /** 65536 slots, 512 KiB, per worker aggregate directory. */
  public static final int DEFAULT_AGGREGATE_DIRECTORY_SLOTS = 1 << 16;

  /** The smallest worker aggregate directory; tests use it to force many resets. */
  public static final int MIN_AGGREGATE_DIRECTORY_SLOTS = 16;

  /** The largest worker aggregate directory: 32 MiB. */
  public static final int MAX_AGGREGATE_DIRECTORY_SLOTS = 1 << 22;

  /** The direct-address table may cover at most four offsets per build row. */
  public static final int DEFAULT_DIRECT_JOIN_DENSITY = 4;

  /** The measured rows per worker: 16 k beat 64 k in the worker-count gate. */
  public static final int DEFAULT_ROWS_PER_WORKER = 1 << 14;

  /**
   * Node scans split every table when they run more than one thread: no measured suite lost at 4 or
   * 8 workers, and short queries lost at one worker, which keeps native's rule.
   */
  public static final boolean DEFAULT_SPLIT_EVERY_NODE_TABLE = true;

  /**
   * Plain recursive walks with many sources run them on every worker: 3.2x on the temporal walk
   * controls at 8 workers on the AWS gate host, and no other measured query changed.
   */
  public static final boolean DEFAULT_PARALLEL_WALK_SOURCES = true;

  /** The largest rows per worker a measurement may set: 128 node groups. */
  public static final int MAX_ROWS_PER_WORKER = 1 << 24;

  /**
   * The system property that replaces {@link Limits#DEFAULT_VECTOR_CAPACITY} as the default vector
   * capacity of one JVM. Only the {@code capacityTest} Gradle task sets it, to run whole test
   * suites at a non-default capacity; it is not a user setting.
   */
  public static final String VECTOR_CAPACITY_PROPERTY = "ladybug4j.vectorCapacity";

  /** The smallest vector capacity: half the native default, the smallest the spike measures. */
  public static final int MIN_VECTOR_CAPACITY = 1 << 10;

  /** The largest vector capacity: four times the largest the spike measures. */
  public static final int MAX_VECTOR_CAPACITY = 1 << 16;

  /**
   * The default vector capacity: {@link Limits#DEFAULT_VECTOR_CAPACITY}, native's {@code
   * DEFAULT_VECTOR_CAPACITY}, unless {@link #VECTOR_CAPACITY_PROPERTY} is set. The only place main
   * code reads the contract constant; an architecture test enforces that.
   */
  public static final int DEFAULT_VECTOR_CAPACITY = defaultVectorCapacity();

  public ExecutionOptions {
    checkVectorCapacity(vectorCapacity);
    if (timeRespecting == null) {
      throw new IllegalArgumentException("timeRespecting is required");
    }
    if (rowsPerWorker < 1 || rowsPerWorker > MAX_ROWS_PER_WORKER) {
      throw new IllegalArgumentException(
          "rowsPerWorker outside [1, " + MAX_ROWS_PER_WORKER + "]: " + rowsPerWorker);
    }
    if (maxThreads < 1) {
      throw new IllegalArgumentException("maxThreads must be positive: " + maxThreads);
    }
    if (queryTimeout == null || queryTimeout.isNegative() || queryTimeout.isZero()) {
      throw new IllegalArgumentException("queryTimeout must be positive: " + queryTimeout);
    }
    if (joinTimeout == null || joinTimeout.isNegative() || joinTimeout.isZero()) {
      throw new IllegalArgumentException("joinTimeout must be positive: " + joinTimeout);
    }
    if (joinChunkShift < MIN_JOIN_CHUNK_SHIFT || joinChunkShift > MAX_JOIN_CHUNK_SHIFT) {
      throw new IllegalArgumentException(
          "joinChunkShift outside ["
              + MIN_JOIN_CHUNK_SHIFT
              + ", "
              + MAX_JOIN_CHUNK_SHIFT
              + "]: "
              + joinChunkShift);
    }
    if (hashPartitionBits < 0 || hashPartitionBits > MAX_HASH_PARTITION_BITS) {
      throw new IllegalArgumentException(
          "hashPartitionBits outside [0, " + MAX_HASH_PARTITION_BITS + "]: " + hashPartitionBits);
    }
    if (directJoinDensity < 1) {
      throw new IllegalArgumentException(
          "directJoinDensity must be positive: " + directJoinDensity);
    }
    if (aggregateDirectorySlots < MIN_AGGREGATE_DIRECTORY_SLOTS
        || aggregateDirectorySlots > MAX_AGGREGATE_DIRECTORY_SLOTS
        || Integer.bitCount(aggregateDirectorySlots) != 1) {
      throw new IllegalArgumentException(
          "aggregateDirectorySlots is not a power of two in ["
              + MIN_AGGREGATE_DIRECTORY_SLOTS
              + ", "
              + MAX_AGGREGATE_DIRECTORY_SLOTS
              + "]: "
              + aggregateDirectorySlots);
    }
  }

  /**
   * Rejects a vector capacity that is not a power of two in [{@value #MIN_VECTOR_CAPACITY}, {@value
   * #MAX_VECTOR_CAPACITY}].
   */
  public static int checkVectorCapacity(int capacity) {
    if (capacity < MIN_VECTOR_CAPACITY
        || capacity > MAX_VECTOR_CAPACITY
        || Integer.bitCount(capacity) != 1) {
      throw new IllegalArgumentException(
          "vectorCapacity is not a power of two in ["
              + MIN_VECTOR_CAPACITY
              + ", "
              + MAX_VECTOR_CAPACITY
              + "]: "
              + capacity);
    }
    return capacity;
  }

  private static int defaultVectorCapacity() {
    String value = System.getProperty(VECTOR_CAPACITY_PROPERTY);
    if (value == null || value.isBlank()) {
      return Limits.DEFAULT_VECTOR_CAPACITY;
    }
    try {
      return checkVectorCapacity(Integer.parseInt(value.strip()));
    } catch (NumberFormatException malformed) {
      throw new IllegalArgumentException(
          VECTOR_CAPACITY_PROPERTY + " is not an integer: " + value, malformed);
    }
  }

  /** The given limits with the default hash-table constants. */
  public ExecutionOptions(int maxThreads, Duration queryTimeout, Duration joinTimeout) {
    this(
        maxThreads,
        queryTimeout,
        joinTimeout,
        DEFAULT_JOIN_CHUNK_SHIFT,
        DEFAULT_HASH_PARTITION_BITS,
        DEFAULT_DIRECT_JOIN_DENSITY,
        true,
        VectorHashFunctions.VECTOR_ID_HASH_DEFAULT,
        DEFAULT_AGGREGATE_DIRECTORY_SLOTS,
        false,
        true,
        null,
        DEFAULT_ROWS_PER_WORKER,
        DEFAULT_SPLIT_EVERY_NODE_TABLE,
        DEFAULT_VECTOR_CAPACITY,
        TimeRespectingSettings.DEFAULTS,
        DEFAULT_PARALLEL_WALK_SOURCES);
  }

  /** The defaults: available processors, ten minutes, and thirty seconds. */
  public static ExecutionOptions defaults() {
    return withThreads(Runtime.getRuntime().availableProcessors());
  }

  /** The default timeouts with {@code maxThreads} workers. */
  public static ExecutionOptions withThreads(int maxThreads) {
    return new ExecutionOptions(maxThreads, DEFAULT_QUERY_TIMEOUT, DEFAULT_JOIN_TIMEOUT);
  }

  /** These options with the direct-address join table allowed or disabled. */
  public ExecutionOptions withDirectJoin(boolean enabled) {
    return new ExecutionOptions(
        maxThreads,
        queryTimeout,
        joinTimeout,
        joinChunkShift,
        hashPartitionBits,
        directJoinDensity,
        enabled,
        vectorIdHash,
        aggregateDirectorySlots,
        singleWorkerPipelines,
        executionRegion,
        regionSettings,
        rowsPerWorker,
        splitEveryNodeTable,
        vectorCapacity,
        timeRespecting,
        parallelWalkSources);
  }

  /** These options with hash-table entry references of {@code chunkIndex << shift | localRow}. */
  public ExecutionOptions withJoinChunkShift(int shift) {
    return new ExecutionOptions(
        maxThreads,
        queryTimeout,
        joinTimeout,
        shift,
        hashPartitionBits,
        directJoinDensity,
        directJoinEnabled,
        vectorIdHash,
        aggregateDirectorySlots,
        singleWorkerPipelines,
        executionRegion,
        regionSettings,
        rowsPerWorker,
        splitEveryNodeTable,
        vectorCapacity,
        timeRespecting,
        parallelWalkSources);
  }

  /** These options with {@code 2^bits} hash-table partitions. */
  public ExecutionOptions withHashPartitionBits(int bits) {
    return new ExecutionOptions(
        maxThreads,
        queryTimeout,
        joinTimeout,
        joinChunkShift,
        bits,
        directJoinDensity,
        directJoinEnabled,
        vectorIdHash,
        aggregateDirectorySlots,
        singleWorkerPipelines,
        executionRegion,
        regionSettings,
        rowsPerWorker,
        splitEveryNodeTable,
        vectorCapacity,
        timeRespecting,
        parallelWalkSources);
  }

  /** These options with the vector internal-ID hash path on or off. */
  public ExecutionOptions withVectorIdHash(boolean enabled) {
    return new ExecutionOptions(
        maxThreads,
        queryTimeout,
        joinTimeout,
        joinChunkShift,
        hashPartitionBits,
        directJoinDensity,
        directJoinEnabled,
        enabled,
        aggregateDirectorySlots,
        singleWorkerPipelines,
        executionRegion,
        regionSettings,
        rowsPerWorker,
        splitEveryNodeTable,
        vectorCapacity,
        timeRespecting,
        parallelWalkSources);
  }

  /** These options with worker aggregate directories of {@code slots} slots. */
  public ExecutionOptions withAggregateDirectorySlots(int slots) {
    return new ExecutionOptions(
        maxThreads,
        queryTimeout,
        joinTimeout,
        joinChunkShift,
        hashPartitionBits,
        directJoinDensity,
        directJoinEnabled,
        vectorIdHash,
        slots,
        singleWorkerPipelines,
        executionRegion,
        regionSettings,
        rowsPerWorker,
        splitEveryNodeTable,
        vectorCapacity,
        timeRespecting,
        parallelWalkSources);
  }

  /** These options with every pipeline capped at one worker, or uncapped. */
  public ExecutionOptions withSingleWorkerPipelines(boolean enabled) {
    return new ExecutionOptions(
        maxThreads,
        queryTimeout,
        joinTimeout,
        joinChunkShift,
        hashPartitionBits,
        directJoinDensity,
        directJoinEnabled,
        vectorIdHash,
        aggregateDirectorySlots,
        enabled,
        executionRegion,
        regionSettings,
        rowsPerWorker,
        splitEveryNodeTable,
        vectorCapacity,
        timeRespecting,
        parallelWalkSources);
  }

  /** These options with one region per execution, or one arena per owner. */
  public ExecutionOptions withExecutionRegion(boolean enabled) {
    return new ExecutionOptions(
        maxThreads,
        queryTimeout,
        joinTimeout,
        joinChunkShift,
        hashPartitionBits,
        directJoinDensity,
        directJoinEnabled,
        vectorIdHash,
        aggregateDirectorySlots,
        singleWorkerPipelines,
        enabled,
        regionSettings,
        rowsPerWorker,
        splitEveryNodeTable,
        vectorCapacity,
        timeRespecting,
        parallelWalkSources);
  }

  /**
   * These options with execution regions of {@code settings}, or of the defaults for the query's
   * effective memory limit when {@code settings} is {@code null}.
   */
  public ExecutionOptions withRegionSettings(ExecutionRegion.Settings settings) {
    return new ExecutionOptions(
        maxThreads,
        queryTimeout,
        joinTimeout,
        joinChunkShift,
        hashPartitionBits,
        directJoinDensity,
        directJoinEnabled,
        vectorIdHash,
        aggregateDirectorySlots,
        singleWorkerPipelines,
        executionRegion,
        settings,
        rowsPerWorker,
        splitEveryNodeTable,
        vectorCapacity,
        timeRespecting,
        parallelWalkSources);
  }

  /** These options with {@code rows} rows per worker of a source that reports its work. */
  public ExecutionOptions withRowsPerWorker(int rows) {
    return new ExecutionOptions(
        maxThreads,
        queryTimeout,
        joinTimeout,
        joinChunkShift,
        hashPartitionBits,
        directJoinDensity,
        directJoinEnabled,
        vectorIdHash,
        aggregateDirectorySlots,
        singleWorkerPipelines,
        executionRegion,
        regionSettings,
        rows,
        splitEveryNodeTable,
        vectorCapacity,
        timeRespecting,
        parallelWalkSources);
  }

  /** These options with every node table split into morsels per thread, or native's rule. */
  public ExecutionOptions withSplitEveryNodeTable(boolean enabled) {
    return new ExecutionOptions(
        maxThreads,
        queryTimeout,
        joinTimeout,
        joinChunkShift,
        hashPartitionBits,
        directJoinDensity,
        directJoinEnabled,
        vectorIdHash,
        aggregateDirectorySlots,
        singleWorkerPipelines,
        executionRegion,
        regionSettings,
        rowsPerWorker,
        enabled,
        vectorCapacity,
        timeRespecting,
        parallelWalkSources);
  }

  /** These options with execution vectors and chunks of {@code capacity} rows. */
  public ExecutionOptions withVectorCapacity(int capacity) {
    return new ExecutionOptions(
        maxThreads,
        queryTimeout,
        joinTimeout,
        joinChunkShift,
        hashPartitionBits,
        directJoinDensity,
        directJoinEnabled,
        vectorIdHash,
        aggregateDirectorySlots,
        singleWorkerPipelines,
        executionRegion,
        regionSettings,
        rowsPerWorker,
        splitEveryNodeTable,
        capacity,
        timeRespecting,
        parallelWalkSources);
  }

  /** These options with source-parallel plain walks on or off. */
  public ExecutionOptions withParallelWalkSources(boolean enabled) {
    return new ExecutionOptions(
        maxThreads,
        queryTimeout,
        joinTimeout,
        joinChunkShift,
        hashPartitionBits,
        directJoinDensity,
        directJoinEnabled,
        vectorIdHash,
        aggregateDirectorySlots,
        singleWorkerPipelines,
        executionRegion,
        regionSettings,
        rowsPerWorker,
        splitEveryNodeTable,
        vectorCapacity,
        timeRespecting,
        enabled);
  }

  /** These options with the time-respecting search mechanisms {@code settings}. */
  public ExecutionOptions withTimeRespecting(TimeRespectingSettings settings) {
    return new ExecutionOptions(
        maxThreads,
        queryTimeout,
        joinTimeout,
        joinChunkShift,
        hashPartitionBits,
        directJoinDensity,
        directJoinEnabled,
        vectorIdHash,
        aggregateDirectorySlots,
        singleWorkerPipelines,
        executionRegion,
        regionSettings,
        rowsPerWorker,
        splitEveryNodeTable,
        vectorCapacity,
        settings,
        parallelWalkSources);
  }

  /**
   * The mechanisms of the time-respecting search, each switchable so one build can run the ablation
   * gate and the differential tests.
   *
   * @param sourceBatch the most sources one search batch holds; {@code 0} means the execution's
   *     vector capacity, {@code 1} is the original one search per source
   * @param resultForms whether an extend marked with a distinct result form emits one row per
   *     passing entry (and stops a distinct source at its first) instead of one per walk
   * @param dominance whether a marked extend drops dominated entries; needs {@code resultForms}
   */
  public record TimeRespectingSettings(int sourceBatch, boolean resultForms, boolean dominance) {

    /**
     * Batches of the vector capacity, result forms and dominance. Ordered steps are not an
     * execution setting: the opt-in optimizer rule {@code TimeRespectingOrderedSteps} marks the
     * extends that use them.
     */
    public static final TimeRespectingSettings DEFAULTS = new TimeRespectingSettings(0, true, true);

    /** The original search: one source per batch, one row per walk. */
    public static final TimeRespectingSettings SINGLE_SOURCE_PER_WALK =
        new TimeRespectingSettings(1, false, false);

    public TimeRespectingSettings {
      if (sourceBatch < 0 || sourceBatch > MAX_VECTOR_CAPACITY) {
        throw new IllegalArgumentException(
            "sourceBatch outside [0, " + MAX_VECTOR_CAPACITY + "]: " + sourceBatch);
      }
      if (dominance && !resultForms) {
        throw new IllegalArgumentException("dominance needs resultForms");
      }
    }

    public TimeRespectingSettings withSourceBatch(int sources) {
      return new TimeRespectingSettings(sources, resultForms, dominance);
    }

    public TimeRespectingSettings withResultForms(boolean enabled) {
      return new TimeRespectingSettings(sourceBatch, enabled, dominance && enabled);
    }

    public TimeRespectingSettings withDominance(boolean enabled) {
      return new TimeRespectingSettings(sourceBatch, resultForms, enabled);
    }
  }
}
