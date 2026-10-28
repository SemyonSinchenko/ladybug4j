package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.function.hash.VectorHashFunctions;
import java.time.Duration;

/**
 * Execution limits: the worker count of every task, the finite timeouts every wait uses, and the
 * hash-join table constants.
 *
 * <p>Native counterpart: the {@code threads} and {@code timeout} client settings. Every {@code
 * Future.get}, termination wait, and queue poll uses {@code queryTimeout} or {@code joinTimeout};
 * there is no unbounded wait. The join constants are not user settings: tests and measurements set
 * them to force a table variant or a chunk size.
 *
 * @param maxThreads the number of workers per task, and the native {@code maxNumThreads} morsel
 *     planning input
 * @param queryTimeout the deadline of one execution, measured from its start
 * @param joinTimeout how long a worker may take to stop after cancellation before the execution
 *     fails with {@link ExecutionTimeoutException}
 * @param joinChunkShift a hash-join build chunk holds {@code 2^joinChunkShift} rows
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
   * 16384 rows per build chunk: an 8-byte chunk column is 128 KiB, below every G1 humongous
   * threshold, and a chunk amortizes its governor calls over many rows.
   */
  public static final int DEFAULT_JOIN_CHUNK_SHIFT = 14;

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
    if (joinChunkShift < 1 || joinChunkShift > 20) {
      throw new IllegalArgumentException("joinChunkShift outside [1, 20]: " + joinChunkShift);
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
        directJoinDensity,
        enabled,
        vectorIdHash);
  }

  /** These options with {@code 2^shift}-row hash-join build chunks. */
  public ExecutionOptions withJoinChunkShift(int shift) {
    return new ExecutionOptions(
        maxThreads,
        queryTimeout,
        joinTimeout,
        shift,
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
        directJoinDensity,
        directJoinEnabled,
        enabled);
  }
}
