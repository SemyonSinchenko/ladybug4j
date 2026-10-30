package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.function.hash.VectorHashFunctions;
import java.time.Duration;

/**
 * Execution limits: the worker count of every task, the finite timeouts every wait uses, and the
 * hash-table and hash-join constants.
 *
 * <p>Native counterpart: the {@code threads} and {@code timeout} client settings. Every {@code
 * Future.get}, termination wait, and queue poll uses {@code queryTimeout} or {@code joinTimeout};
 * there is no unbounded wait. The join constants are not user settings: tests and measurements set
 * them to force a table variant, a chunk size, or a partition count.
 *
 * @param maxThreads the number of workers per task, and the native {@code maxNumThreads} morsel
 *     planning input
 * @param queryTimeout the deadline of one execution, measured from its start
 * @param joinTimeout how long a worker may take to stop after cancellation before the execution
 *     fails with {@link ExecutionTimeoutException}
 * @param joinChunkShift a hash-table entry reference is {@code chunkIndex << joinChunkShift |
 *     localRow}, so a partition holds at most {@code 2^(48 - joinChunkShift)} chunks; a chunk holds
 *     at most {@code min(2^joinChunkShift, 2^20)} rows
 * @param joinPartitionBits a hash table has {@code 2^joinPartitionBits} partitions, chosen by hash
 *     bits 52 and up
 * @param directJoinDensity the direct-address join table is chosen when its offset range is at most
 *     this many times the build row count
 * @param directJoinEnabled whether a hash join may choose the direct-address table at all
 * @param vectorIdHash whether hash joins take the vector internal-ID hash path; the default is
 *     {@link VectorHashFunctions#VECTOR_ID_HASH_DEFAULT}, the measured policy
 */
public record ExecutionOptions(
    int maxThreads,
    Duration queryTimeout,
    Duration joinTimeout,
    int joinChunkShift,
    int joinPartitionBits,
    int directJoinDensity,
    boolean directJoinEnabled,
    boolean vectorIdHash) {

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

  /** Sixteen partitions per hash table (design D3). */
  public static final int DEFAULT_JOIN_PARTITION_BITS = 4;

  /** At most 256 partitions: the partition field is hash bits 52-59. */
  public static final int MAX_JOIN_PARTITION_BITS = 8;

  /** The direct-address table may cover at most four offsets per build row (design D2). */
  public static final int DEFAULT_DIRECT_JOIN_DENSITY = 4;

  public ExecutionOptions {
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
    if (joinPartitionBits < 0 || joinPartitionBits > MAX_JOIN_PARTITION_BITS) {
      throw new IllegalArgumentException(
          "joinPartitionBits outside [0, " + MAX_JOIN_PARTITION_BITS + "]: " + joinPartitionBits);
    }
    if (directJoinDensity < 1) {
      throw new IllegalArgumentException(
          "directJoinDensity must be positive: " + directJoinDensity);
    }
  }

  /** The given limits with the default join constants. */
  public ExecutionOptions(int maxThreads, Duration queryTimeout, Duration joinTimeout) {
    this(
        maxThreads,
        queryTimeout,
        joinTimeout,
        DEFAULT_JOIN_CHUNK_SHIFT,
        DEFAULT_JOIN_PARTITION_BITS,
        DEFAULT_DIRECT_JOIN_DENSITY,
        true,
        VectorHashFunctions.VECTOR_ID_HASH_DEFAULT);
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
        joinPartitionBits,
        directJoinDensity,
        enabled,
        vectorIdHash);
  }

  /** These options with hash-table entry references of {@code chunkIndex << shift | localRow}. */
  public ExecutionOptions withJoinChunkShift(int shift) {
    return new ExecutionOptions(
        maxThreads,
        queryTimeout,
        joinTimeout,
        shift,
        joinPartitionBits,
        directJoinDensity,
        directJoinEnabled,
        vectorIdHash);
  }

  /** These options with {@code 2^bits} hash-table partitions. */
  public ExecutionOptions withJoinPartitionBits(int bits) {
    return new ExecutionOptions(
        maxThreads,
        queryTimeout,
        joinTimeout,
        joinChunkShift,
        bits,
        directJoinDensity,
        directJoinEnabled,
        vectorIdHash);
  }

  /** These options with the vector internal-ID hash path on or off. */
  public ExecutionOptions withVectorIdHash(boolean enabled) {
    return new ExecutionOptions(
        maxThreads,
        queryTimeout,
        joinTimeout,
        joinChunkShift,
        joinPartitionBits,
        directJoinDensity,
        directJoinEnabled,
        enabled);
  }
}
