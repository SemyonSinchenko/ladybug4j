package io.github.semyonsinchenko.ladybug4j.processor;

import java.time.Duration;

/**
 * The deterministic failure of an execution that exceeded its deadline, or whose workers did not
 * stop within the join timeout after cancellation. It names the pipeline; the execution never waits
 * indefinitely. Worker state left behind is reported by scope closure, not waited on.
 *
 * <p>Native counterpart: the timeout branch of {@code TaskScheduler::scheduleTaskAndWaitOrError}
 * ({@code src/common/task_system/task_scheduler.cpp}), which interrupts the query.
 *
 * <p>Lifetime: an immutable diagnostic value.
 */
public final class ExecutionTimeoutException extends QueryExecutionException {

  /** The stable diagnostic of a query deadline or join timeout. */
  public static final String TIMED_OUT = "LBJ-processor-execution-timeout";

  ExecutionTimeoutException(String what, Duration timeout, int pipelineId) {
    super(
        TIMED_OUT,
        TIMED_OUT + ": " + what + " of pipeline " + pipelineId + " exceeded " + timeout,
        NO_OPERATOR,
        pipelineId,
        null);
  }
}
