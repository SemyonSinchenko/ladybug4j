package io.github.semyonsinchenko.ladybug4j.processor.join;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionTimeoutException;
import io.github.semyonsinchenko.ladybug4j.processor.Pipeline;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * One bounded join window shared by every job of a task, including iterative rounds, or the watch
 * over a worker its coordinator runs inline.
 */
public final class BoundedJobJoin implements AutoCloseable {
  private static final long POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(Limits.TASK_POLL_MILLIS);

  /**
   * An inline worker reads the clock for the query deadline and its coordinator's interrupt flag at
   * every this many cancellation checks: a clock read per operator call was 16 % of a one-row
   * batch's time, and the interrupt read about 6 % of a one-row probe pipeline's time.
   */
  static final int INLINE_DEADLINE_INTERVAL = 64;

  private final ExecutionContext context;
  private final Pipeline pipeline;
  private boolean stopping;
  private long stopDeadline;
  private boolean interrupted;
  // The first check reads the clock, so a deadline passed before the worker started fires at once.
  private int inlineChecks = INLINE_DEADLINE_INTERVAL - 1;

  public BoundedJobJoin(ExecutionContext context, Pipeline pipeline) {
    this.context = context;
    this.pipeline = pipeline;
  }

  /**
   * Waits for one worker: with the query deadline while the execution runs, and with the task's
   * single join window once it is cancelled, so the whole join after cancellation is bounded by one
   * join timeout. Never waits indefinitely.
   */
  public <T> T await(Future<T> future) {
    while (true) {
      long now = System.nanoTime();
      long wait;
      if (context.isCancelled()) {
        if (!stopping) {
          stopping = true;
          stopDeadline = now + context.options().joinTimeout().toNanos();
        }
        wait = stopDeadline - now;
        if (wait <= 0) {
          throw new ExecutionTimeoutException(
              "stopping the workers after cancellation",
              context.options().joinTimeout(),
              pipeline.id());
        }
      } else {
        long remaining = context.remainingNanos();
        if (remaining <= 0) {
          context.recordFailure(
              new ExecutionTimeoutException(
                  "the query deadline", context.options().queryTimeout(), pipeline.id()));
          continue;
        }
        wait = Math.min(remaining, POLL_NANOS);
      }
      try {
        return future.get(wait, TimeUnit.NANOSECONDS);
      } catch (TimeoutException stillRunning) {
        // Re-evaluate the cancellation state and deadlines.
      } catch (CancellationException cancelledByScheduler) {
        context.recordFailure(
            QueryExecutionException.cancelled(QueryExecutionException.NO_OPERATOR, pipeline.id()));
        return null;
      } catch (ExecutionException escaped) {
        context.recordFailure(
            QueryExecutionException.failed(
                escaped.getCause(), QueryExecutionException.NO_OPERATOR, pipeline.id()));
        return null;
      } catch (InterruptedException interruptedWait) {
        // The interrupt becomes a cancellation; the flag is restored when the task returns, not
        // now, so the remaining waits inside the join window do not fail immediately and spin.
        interrupted = true;
        context.recordFailure(
            QueryExecutionException.cancelled(QueryExecutionException.NO_OPERATOR, pipeline.id()));
      }
    }
  }

  /**
   * What {@link #await} watches, for a coordinator that runs its pipeline's only worker itself,
   * called at each of the worker's cancellation checks. At every {@value
   * #INLINE_DEADLINE_INTERVAL}th check, a passed query deadline records the timeout, and an
   * interrupt of the coordinator records a cancellation and is restored when the task returns, as
   * for a join. The execution's own cancellation flag is read by the worker at every check.
   */
  public void checkInline() {
    if (++inlineChecks < INLINE_DEADLINE_INTERVAL) {
      return;
    }
    inlineChecks = 0;
    if (Thread.interrupted()) {
      interrupted = true;
      context.recordFailure(
          QueryExecutionException.cancelled(QueryExecutionException.NO_OPERATOR, pipeline.id()));
    }
    if (!context.isCancelled() && context.remainingNanos() <= 0) {
      context.recordFailure(
          new ExecutionTimeoutException(
              "the query deadline", context.options().queryTimeout(), pipeline.id()));
    }
  }

  @Override
  public void close() {
    if (interrupted) Thread.currentThread().interrupt();
  }
}
