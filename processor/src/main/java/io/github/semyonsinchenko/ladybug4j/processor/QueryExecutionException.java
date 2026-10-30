package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryLimitExceededException;
import io.github.semyonsinchenko.ladybug4j.storage.CheckpointFingerprint.DatabaseChangedException;
import java.util.concurrent.CancellationException;

/**
 * The deterministic failure of one execution: the first worker failure, wrapped with the failing
 * operator's and pipeline's IDs, or the stable cancellation diagnostic. No partial result is
 * returned with it.
 *
 * <p>Native counterpart: the first exception a {@code Task} keeps and the waiter rethrows ({@code
 * src/common/task_system/task_scheduler.cpp}), and the {@code InterruptException} of an interrupted
 * query.
 *
 * <p>Lifetime: an immutable diagnostic value.
 */
public class QueryExecutionException extends RuntimeException {

  /** The stable diagnostic of a worker failure; the cause is the original exception. */
  public static final String FAILED = "LBJ-processor-execution-failed";

  /**
   * The stable diagnostic of a worker failure caused by the query memory limit; the cause chain
   * holds the governor's {@link MemoryLimitExceededException}.
   */
  public static final String MEMORY_LIMIT = "LBJ-processor-memory-limit";

  /** The stable diagnostic of an external cancellation or interrupt. */
  public static final String CANCELLED = "LBJ-processor-execution-cancelled";

  /** The stable diagnostic of a hash-join build above the int32 row-ID limit. */
  public static final String JOIN_ROW_LIMIT = "LBJ-processor-hash-join-row-limit";

  /**
   * The stable diagnostic of a duplicate build key in a join whose unflat probe key requires a
   * unique build side.
   */
  public static final String JOIN_DUPLICATE_KEY = "LBJ-processor-hash-join-duplicate-key";

  /** The operator ID of a failure raised outside an operator. */
  public static final int NO_OPERATOR = -1;

  private final String diagnosticId;
  private final int operatorId;
  private final int pipelineId;

  QueryExecutionException(
      String diagnosticId, String message, int operatorId, int pipelineId, Throwable cause) {
    super(message, cause);
    this.diagnosticId = diagnosticId;
    this.operatorId = operatorId;
    this.pipelineId = pipelineId;
  }

  /**
   * Wraps a worker failure: the cancellation diagnostic when a cancelled wait, such as a memory
   * wait ended by {@code MemoryGovernor.cancelWaits()}, is in its cause chain; {@link
   * #MEMORY_LIMIT} when the governor or the database budget denied an allocation; {@code
   * LBJ-storage-database-changed} when a checkpoint fingerprint validation found the database file
   * changed or stale; {@link #FAILED} otherwise. A region stage reports the failure of the covered
   * operator whose step failed, exactly as that operator would.
   */
  public static QueryExecutionException failed(Throwable cause, int operatorId, int pipelineId) {
    if (causedBy(cause, CancellationException.class)) {
      return cancelled(operatorId, pipelineId);
    }
    String diagnosticId;
    if (causedBy(cause, DatabaseChangedException.class)) {
      diagnosticId = DatabaseChangedException.DIAGNOSTIC;
    } else if (causedBy(cause, MemoryLimitExceededException.class)) {
      diagnosticId = MEMORY_LIMIT;
    } else {
      diagnosticId = FAILED;
    }
    return new QueryExecutionException(
        diagnosticId,
        diagnosticId
            + ": operator "
            + operatorId
            + " of pipeline "
            + pipelineId
            + " failed: "
            + cause,
        operatorId,
        pipelineId,
        cause);
  }

  private static boolean causedBy(Throwable failure, Class<? extends Throwable> type) {
    // Bounded: a cyclic cause chain is cut after a fixed depth.
    Throwable cause = failure;
    for (int depth = 0; cause != null && depth < 32; depth++) {
      if (type.isInstance(cause)) {
        return true;
      }
      cause = cause.getCause();
    }
    return false;
  }

  static QueryExecutionException cancelled(int operatorId, int pipelineId) {
    return new QueryExecutionException(
        CANCELLED,
        CANCELLED + ": the execution was cancelled (pipeline " + pipelineId + ")",
        operatorId,
        pipelineId,
        null);
  }

  /** A deterministic rejection with its own stable diagnostic; {@code detail} names the cause. */
  static QueryExecutionException rejected(
      String diagnosticId, String detail, int operatorId, int pipelineId) {
    return new QueryExecutionException(
        diagnosticId,
        diagnosticId + ": operator " + operatorId + " of pipeline " + pipelineId + ": " + detail,
        operatorId,
        pipelineId,
        null);
  }

  /** The stable diagnostic ID. */
  public String diagnosticId() {
    return diagnosticId;
  }

  /** The failing operator's ID, or {@link #NO_OPERATOR}. */
  public int operatorId() {
    return operatorId;
  }

  /** The failing pipeline's ID, or -1 before any pipeline started. */
  public int pipelineId() {
    return pipelineId;
  }
}
