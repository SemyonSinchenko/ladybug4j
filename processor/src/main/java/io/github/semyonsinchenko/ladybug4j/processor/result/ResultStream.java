package io.github.semyonsinchenko.ladybug4j.processor.result;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionTimeoutException;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.StreamingTask;
import io.github.semyonsinchenko.ladybug4j.processor.spi.ResultUnit;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The consumer side of a streamed result: the root pipeline publishes result batches into a bounded
 * hand-off while it runs, and {@link #next()} takes them in hand-off order. Taking a batch resumes
 * a worker that parked on the full hand-off, so the consumer's pace bounds the result's memory.
 *
 * <p>Waits: {@link #next()} waits at most until the query deadline, which covers production only;
 * once production ended, the queued batches have no deadline. A failure, cancellation, or timeout
 * ends the stream: the next request fails with the first failure's stable diagnostic, untaken
 * batches are released undelivered, and batches already taken stay valid until closed.
 *
 * <p>Threading: one consumer at a time calls {@link #next()}; {@link #cancel()} and {@link
 * #close()} may come from any thread.
 *
 * <p>Lifetime: from {@link QueryProcessor#start} until {@link #close()} ({@code EXECUTION_GLOBAL}).
 * Production's resources end with production, not with the consumer.
 */
public final class ResultStream implements AutoCloseable {

  private final StreamingTask task;
  private final ResultHandOff<StreamingTask.Worker> handOff;
  private final ExecutionContext context;
  private final List<String> names;
  private final List<LogicalType> types;
  private final String format;
  private final AtomicBoolean consumerClosed = new AtomicBoolean();
  // Written by the consumer when it takes the end; read by cancel() on any thread.
  private volatile boolean endTaken;
  // Set by a cancel before the consumer took the end, even after production ended.
  private volatile boolean consumerCancelled;

  public ResultStream(
      StreamingTask task, List<String> names, List<LogicalType> types, String format) {
    this.task = task;
    this.format = format;
    this.handOff = task.handOff();
    this.context = task.context();
    this.names = names;
    this.types = types;
  }

  /** The number of result columns. */
  public int columnCount() {
    return names.size();
  }

  /** The name of column {@code column}. */
  public String columnName(int column) {
    return names.get(column);
  }

  /** The logical type ID of column {@code column}. */
  public LogicalTypeId columnType(int column) {
    return types.get(column).id();
  }

  /** The complete logical type of column {@code column}, with every nested child type. */
  public LogicalType columnLogicalType(int column) {
    return types.get(column);
  }

  /** The maximum number of published, untaken batches. */
  public int handOffCapacity() {
    return handOff.capacity();
  }

  /** The name of the result format whose units the stream hands out. */
  public String format() {
    return format;
  }

  /**
   * The next result batch of an Arrow-format stream, as {@link #nextUnit()}.
   *
   * @throws IllegalStateException if the stream's format is not the built-in Arrow format, before
   *     taking anything
   */
  public ResultBatch next() {
    if (!ArrowResultFormat.NAME.equals(format)) {
      throw new IllegalStateException(
          "the result is in the " + format + " format, not in Arrow batches");
    }
    return (ResultBatch) nextUnit();
  }

  /**
   * The next unit in hand-off order, or {@code null} once every unit was taken; the caller owns it
   * until it closes it.
   *
   * @throws QueryExecutionException the stream's first failure, also on every later call; the
   *     cancellation diagnostic once {@link #cancel()} came before the end was taken, even after
   *     production ended; {@link ExecutionTimeoutException} once the query deadline passed while
   *     production runs
   * @throws IllegalStateException if the stream was closed
   */
  public ResultUnit nextUnit() {
    if (consumerCancelled) {
      throw failureOr(cancelledFailure());
    }
    while (true) {
      ResultHandOff.Taken<StreamingTask.Worker> taken = handOff.take(deadline());
      if (taken.resume() != null) {
        task.resume(taken.resume());
      }
      if (taken.unit() != null) {
        return taken.unit();
      }
      if (taken.end()) {
        endTaken = true;
        return null;
      }
      if (taken.failure() != null) {
        throw taken.failure();
      }
      if (taken.interrupted()) {
        throw interrupted();
      }
      deadlinePassed();
    }
  }

  /**
   * Waits until a batch is ready, the stream ended, or it failed, bounded by the query deadline,
   * without taking anything. An interrupt of the waiting thread cancels production.
   *
   * @throws RuntimeException the stream's first failure, after production released its resources or
   *     the join timeout passed; in the latter case it carries the join timeout as suppressed
   */
  public void awaitFirst() {
    while (true) {
      ResultHandOff.Ready ready = handOff.awaitReady(deadline());
      if (ready == ResultHandOff.Ready.READY) {
        break;
      }
      if (ready == ResultHandOff.Ready.INTERRUPTED) {
        RuntimeException cancelled = cancelForInterrupt();
        boolean ended = handOff.awaitProductionDone(joinDeadline());
        Thread.currentThread().interrupt();
        RuntimeException failure = failureOr(cancelled);
        if (!ended) {
          failure.addSuppressed(joinTimeout());
        }
        throw failure;
      }
      deadlinePassed();
    }
    if (handOff.failure() != null) {
      handOff.awaitProductionDone(joinDeadline());
      throw handOff.failure();
    }
  }

  /** Cancels production for an interrupt of the consumer; the flag is restored before returning. */
  private RuntimeException interrupted() {
    RuntimeException cancelled = cancelForInterrupt();
    Thread.currentThread().interrupt();
    return failureOr(cancelled);
  }

  private RuntimeException cancelForInterrupt() {
    QueryExecutionException cancelled = cancelledFailure();
    context.recordFailure(cancelled);
    return cancelled;
  }

  private QueryExecutionException cancelledFailure() {
    return QueryExecutionException.cancelled(
        QueryExecutionException.NO_OPERATOR, task.pipeline().id());
  }

  private RuntimeException failureOr(RuntimeException fallback) {
    RuntimeException failure = handOff.failure();
    return failure != null ? failure : fallback;
  }

  private long joinDeadline() {
    return System.nanoTime() + context.options().joinTimeout().toNanos();
  }

  private ExecutionTimeoutException joinTimeout() {
    return new ExecutionTimeoutException(
        "stopping the workers after cancellation",
        context.options().joinTimeout(),
        task.pipeline().id());
  }

  private long deadline() {
    return System.nanoTime() + context.remainingNanos();
  }

  /** Fails the stream with the query deadline while production runs; a no-op once it is done. */
  private void deadlinePassed() {
    context.recordFailure(
        new ExecutionTimeoutException(
            "the query deadline", context.options().queryTimeout(), task.pipeline().id()));
  }

  /**
   * Cancels the stream without waiting: production stops if it has not ended, and unless the
   * consumer already took the end, every later {@link #next()} fails with the cancellation
   * diagnostic, also when production had ended. Batches already taken stay valid. Callable from any
   * thread.
   */
  public void cancel() {
    if (!endTaken) {
      consumerCancelled = true;
    }
    // Production's outcome is sealed before the consumer can see the end of the stream, which is
    // before production is done. A consumer closing a stream it read to the end in that window
    // must not cancel the finished execution: the cancellation listeners would treat it as
    // cancelled, and code generation would drop the compile requests the execution queued.
    if (!task.ended() && !handOff.productionDone()) {
      context.cancel();
    }
  }

  /** Whether production ended, by any outcome, and released its resources. */
  public boolean productionEnded() {
    return handOff.productionDone();
  }

  /**
   * Whether the stream is at its end without waiting: production ended after publishing every unit
   * and no published unit is left to take, so {@link #nextUnit()} returns {@code null} at once,
   * unless the stream is cancelled first. True once the end can be taken, also before production
   * released its resources. Never waits; callable from any thread.
   */
  public boolean exhausted() {
    return handOff.exhausted();
  }

  /** Whether production ended after publishing every batch. */
  public boolean productionSucceeded() {
    return task.succeeded();
  }

  /**
   * Runs {@code callback} once production ended, on the thread that ended it, or at once on this
   * thread if it already did. It runs after the profile is complete and {@link
   * #productionSucceeded()} is final, and before {@link #productionEnded()} turns true. The
   * callback must not wait or throw.
   */
  public void whenProductionEnded(Runnable callback) {
    task.whenProductionEnded(callback);
  }

  /**
   * Waits up to {@code timeoutNanos} for production to end; returns whether it did. Never cancels.
   */
  public boolean awaitProductionEnded(long timeoutNanos) {
    return handOff.awaitProductionDone(System.nanoTime() + timeoutNanos);
  }

  /**
   * The execution profile.
   *
   * @throws IllegalStateException until production ended
   */
  public QueryProfile profile() {
    if (!task.ended()) {
      throw new IllegalStateException("the profile is complete only once production ended");
    }
    return context.profile();
  }

  /**
   * Lets go of the stream without waiting: cancels production if it runs and releases every untaken
   * batch, now or when production ends. Idempotent; callable from any thread, including an Arrow
   * release callback.
   */
  public void detach() {
    if (consumerClosed.compareAndSet(false, true)) {
      handOff.closeConsumer();
      cancel();
    }
  }

  /**
   * Cancels production if it runs, releases every untaken batch, and waits up to the join timeout
   * for production to end; idempotent. Batches already taken stay valid.
   *
   * @throws ExecutionTimeoutException if production did not end within the join timeout; it then
   *     releases its state itself when it ends
   */
  @Override
  public void close() {
    detach();
    if (!handOff.awaitProductionDone(joinDeadline())) {
      throw joinTimeout();
    }
  }

  /** Installs the production task's {@link StreamingTask#beforeProductionDone} test seam. */
  public void beforeProductionDone(Runnable hook) {
    task.beforeProductionDone(hook);
  }

  /** The number of published, untaken batches; for tests in this package. */
  public int queuedBatches() {
    return handOff.queued();
  }

  /** The number of parked workers; for tests in this package. */
  public int parkedWorkers() {
    return handOff.parkedCount();
  }
}
