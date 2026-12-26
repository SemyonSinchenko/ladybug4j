package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryLimitExceededException;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillException;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateOverflowException;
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

  /**
   * The stable diagnostic of a failed spill: the spill quota or the disk is exhausted, a spill file
   * failed a validation check, or the file system failed; the cause chain holds the {@link
   * SpillException}. It is never a memory denial.
   */
  public static final String SPILL_FAILED = "LBJ-processor-spill-failed";

  /**
   * The stable diagnostic of an execution that waited in the database's admission queue for the
   * memory wait timeout without getting a slot among the running executions.
   */
  public static final String ADMISSION_TIMEOUT = "LBJ-processor-admission-timeout";

  /** The stable diagnostic of an execution refused because the admission queue was full. */
  public static final String ADMISSION_REJECTED = "LBJ-processor-admission-rejected";

  /** The stable diagnostic of an external cancellation or interrupt. */
  public static final String CANCELLED = "LBJ-processor-execution-cancelled";

  /** The stable diagnostic of a hash-join build above the int32 row-ID limit. */
  public static final String JOIN_ROW_LIMIT = "LBJ-processor-hash-join-row-limit";

  /**
   * The stable diagnostic of a duplicate build key in a join whose unflat probe key requires a
   * unique build side.
   */
  public static final String JOIN_DUPLICATE_KEY = "LBJ-processor-hash-join-duplicate-key";

  /**
   * The stable diagnostic of an aggregate result outside its range: a sum outside {@code INT128},
   * with native's message, or a count outside the signed 64-bit range.
   */
  public static final String AGGREGATE_OVERFLOW = "LBJ-processor-aggregate-overflow";

  /** The operator ID of a failure raised outside an operator. */
  public static final int NO_OPERATOR = -1;

  /** The pipeline ID of a failure raised outside any pipeline, such as an external cancellation. */
  public static final int NO_PIPELINE = -1;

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
   * #MEMORY_LIMIT} when the governor or the database budget denied an allocation; {@link
   * #SPILL_FAILED} when a spill failed; {@code LBJ-storage-database-changed} when a checkpoint
   * fingerprint validation found the database file changed or stale; {@link #AGGREGATE_OVERFLOW},
   * with the overflow's own message, when an aggregate result left its range; {@link #FAILED}
   * otherwise. A region stage reports the failure of the covered operator whose step failed,
   * exactly as that operator would.
   */
  public static QueryExecutionException failed(Throwable cause, int operatorId, int pipelineId) {
    if (causedBy(cause, CancellationException.class)) {
      return cancelled(operatorId, pipelineId);
    }
    AggregateOverflowException overflow = cause(cause, AggregateOverflowException.class);
    if (overflow != null) {
      return new QueryExecutionException(
          AGGREGATE_OVERFLOW,
          AGGREGATE_OVERFLOW
              + ": operator "
              + operatorId
              + " of pipeline "
              + pipelineId
              + ": "
              + overflow.getMessage(),
          operatorId,
          pipelineId,
          cause);
    }
    String diagnosticId;
    if (causedBy(cause, DatabaseChangedException.class)) {
      diagnosticId = DatabaseChangedException.DIAGNOSTIC;
    } else if (causedBy(cause, SpillException.class)) {
      diagnosticId = SPILL_FAILED;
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
    return cause(failure, type) != null;
  }

  /** The first {@code type} in {@code failure}'s cause chain, or {@code null}. */
  private static <T extends Throwable> T cause(Throwable failure, Class<T> type) {
    // Bounded: a cyclic cause chain is cut after a fixed depth.
    Throwable cause = failure;
    for (int depth = 0; cause != null && depth < 32; depth++) {
      if (type.isInstance(cause)) {
        return type.cast(cause);
      }
      cause = cause.getCause();
    }
    return null;
  }

  public static QueryExecutionException cancelled(int operatorId, int pipelineId) {
    return new QueryExecutionException(
        CANCELLED,
        pipelineId == NO_PIPELINE
            ? CANCELLED + ": the execution was cancelled"
            : CANCELLED + ": the execution was cancelled (pipeline " + pipelineId + ")",
        operatorId,
        pipelineId,
        null);
  }

  /**
   * An execution refused before it started because no admission slot freed within the wait; {@code
   * detail} names the limit and the wait.
   */
  public static QueryExecutionException admissionRejected(String detail) {
    return new QueryExecutionException(
        ADMISSION_REJECTED, ADMISSION_REJECTED + ": " + detail, NO_OPERATOR, NO_PIPELINE, null);
  }

  /** An execution that waited for a running slot longer than the wait timeout. */
  public static QueryExecutionException admissionTimedOut(String detail) {
    return new QueryExecutionException(
        ADMISSION_TIMEOUT, ADMISSION_TIMEOUT + ": " + detail, NO_OPERATOR, NO_PIPELINE, null);
  }

  /** A deterministic rejection with its own stable diagnostic; {@code detail} names the cause. */
  public static QueryExecutionException rejected(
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

  /** The failing pipeline's ID, or {@link #NO_PIPELINE} outside any pipeline. */
  public int pipelineId() {
    return pipelineId;
  }
}
