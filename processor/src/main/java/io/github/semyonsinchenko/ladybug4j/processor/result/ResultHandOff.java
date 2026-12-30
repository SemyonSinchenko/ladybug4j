package io.github.semyonsinchenko.ladybug4j.processor.result;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.processor.Cleanup;
import io.github.semyonsinchenko.ladybug4j.processor.spi.ResultUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The bounded FIFO between the root pipeline's workers and the consumer of a streamed result,
 * together with the stream's terminal state and the bookkeeping of the workers that feed it.
 *
 * <p>The queue holds at most {@link #capacity()} published, untaken batches. A worker whose batch
 * does not fit parks: it is recorded here and its job returns, so it holds no scheduler thread. The
 * consumer that takes a batch hands one parked worker back for resubmission. The terminal state is
 * running, ended (every batch was published), or failed with the first error; production itself is
 * done once its resources were released, which may be after the failure was recorded.
 *
 * <p>Exactly one thread ends production: the one that observes, under the lock, that no worker is
 * running and that either none is parked or the stream failed. Every queue, park, and terminal
 * transition happens under one lock and its condition; the lock is never held across execution,
 * I/O, a batch close, or a callback. Batches and workers removed under the lock are closed by the
 * caller after it unlocked.
 *
 * <p>Lifetime: one streamed execution ({@code EXECUTION_GLOBAL}); it outlives production until the
 * consumer has taken or released every batch.
 *
 * @param <W> the parked worker type
 */
public final class ResultHandOff<W> {

  private static final long POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(Limits.TASK_POLL_MILLIS);

  /** What a worker whose batch did not fit does next. */
  public enum Park {
    /** It was recorded as parked; its job must return without touching its state again. */
    PARKED,
    /** A slot became free meanwhile; it publishes again. */
    RETRY,
    /** The stream failed or was closed; it stops. */
    STOP
  }

  /**
   * The outcome of a consumer's take: a unit (a result batch of the Arrow format), the end, a
   * failure, or an interrupt of the waiting thread, and a worker to resume. All empty means the
   * deadline passed.
   */
  public record Taken<W>(
      ResultUnit unit, boolean end, RuntimeException failure, W resume, boolean interrupted) {

    Taken(ResultUnit unit, boolean end, RuntimeException failure, W resume) {
      this(unit, end, failure, resume, false);
    }
  }

  /** How a wait for a ready stream ended. */
  public enum Ready {
    READY,
    DEADLINE,
    INTERRUPTED
  }

  private final ReentrantLock lock = new ReentrantLock();
  private final Condition changed = lock.newCondition();
  private final ResultUnit[] queue;
  private int limit;
  private final ArrayDeque<W> parked = new ArrayDeque<>();
  private int head;
  private int size;
  private int active;
  private boolean ending;
  private RuntimeException failure;
  private boolean ended;
  private boolean productionDone;
  private boolean decided;
  private boolean consumerClosed;
  private boolean timedWaits;
  private boolean waiting;
  private long waitingSince;
  private long waitedNanos;

  /**
   * A hand-off for at most {@code workers} root workers: capacity {@code 2 × workers}, at least 2,
   * until {@link #fewerWorkers} lowers it.
   */
  public ResultHandOff(int workers) {
    this.queue = new ResultUnit[Math.max(2, 2 * workers)];
    this.limit = queue.length;
  }

  /**
   * {@code workers} of the workers counted by {@link #workersStarting} will not start, because the
   * source's exact morsel count needs fewer; the capacity shrinks to {@code 2 ×} the rest, at least
   * 2. Call before the first worker is submitted, with at least one worker left.
   */
  public void fewerWorkers(int workers) {
    if (workers == 0) {
      return;
    }
    lock.lock();
    try {
      active -= workers;
      if (active < 1 || size > 0) {
        throw new IllegalStateException("fewer workers after the start: " + workers);
      }
      limit = Math.max(2, 2 * active);
    } finally {
      lock.unlock();
    }
  }

  /**
   * Starts summing the consumer's waits in {@link #take} and {@link #awaitReady}; call before the
   * first of them. Without it, a wait reads no clock.
   */
  public void timeWaits() {
    lock.lock();
    try {
      timedWaits = true;
    } finally {
      lock.unlock();
    }
  }

  /**
   * The consumer's summed waits in {@link #take} and {@link #awaitReady} so far, a wait in progress
   * counted up to now; 0 unless {@link #timeWaits} was called. Callable from any thread.
   */
  public long waitedNanos() {
    lock.lock();
    try {
      return waiting ? waitedNanos + (System.nanoTime() - waitingSince) : waitedNanos;
    } finally {
      lock.unlock();
    }
  }

  /** Holding the lock, before the consumer waits on the condition. */
  private void waitStarting() {
    if (timedWaits && !waiting) {
      waiting = true;
      waitingSince = System.nanoTime();
    }
  }

  /** Holding the lock, when the consumer's call returns. */
  private void waitEnded() {
    if (waiting) {
      waiting = false;
      waitedNanos += System.nanoTime() - waitingSince;
    }
  }

  /** The maximum number of published, untaken batches. */
  public int capacity() {
    lock.lock();
    try {
      return limit;
    } finally {
      lock.unlock();
    }
  }

  /** Counts {@code workers} workers as running before their jobs are submitted. */
  public void workersStarting(int workers) {
    lock.lock();
    try {
      active += workers;
    } finally {
      lock.unlock();
    }
  }

  /**
   * Enqueues {@code unit} if a slot is free and the stream is neither failed nor closed by its
   * consumer; otherwise the caller keeps the unit.
   */
  public boolean offer(ResultUnit unit) {
    lock.lock();
    try {
      if (failure != null || consumerClosed || size == limit) {
        return false;
      }
      queue[(head + size) % queue.length] = unit;
      size++;
      changed.signalAll();
      return true;
    } finally {
      lock.unlock();
    }
  }

  /** Parks {@code worker}, whose batch did not fit, unless it should retry or stop. */
  public Park park(W worker) {
    lock.lock();
    try {
      if (failure != null || consumerClosed) {
        return Park.STOP;
      }
      if (size < limit) {
        return Park.RETRY;
      }
      parked.addLast(worker);
      active--;
      return Park.PARKED;
    } finally {
      lock.unlock();
    }
  }

  /**
   * A running worker stopped for good. Returns whether the caller must end production: no worker
   * runs, and none is parked or the stream failed or was closed.
   */
  public boolean workerFinished() {
    lock.lock();
    try {
      active--;
      return claimEnding();
    } finally {
      lock.unlock();
    }
  }

  /**
   * Starts the next probe pass of the root pipeline on the thread that claimed the end of the
   * previous one ({@link #workerFinished()} returned true): counts {@code workers} workers as
   * running and gives up the claim. Returns false, keeping the claim, when the stream failed or its
   * consumer closed it in the meantime; the caller then ends production.
   */
  public boolean nextPass(int workers) {
    lock.lock();
    try {
      if (!ending || active != 0 || !parked.isEmpty()) {
        throw new IllegalStateException("a pass starts only after the previous one ended");
      }
      if (failure != null || consumerClosed) {
        return false;
      }
      ending = false;
      active = workers;
      return true;
    } finally {
      lock.unlock();
    }
  }

  /**
   * A worker taken for resumption could not be resubmitted and stopped; as {@link
   * #workerFinished()}.
   */
  public boolean resumeFailed() {
    return workerFinished();
  }

  /**
   * Records {@code error} as the stream's failure unless one was recorded or production is done.
   * Returns whether the caller must end production because no worker runs.
   */
  public boolean fail(RuntimeException error) {
    lock.lock();
    try {
      if (productionDone || decided) {
        return false;
      }
      if (failure == null && !ended) {
        failure = error;
        changed.signalAll();
      }
      return claimEnding();
    } finally {
      lock.unlock();
    }
  }

  private boolean claimEnding() {
    if (ending || active > 0) {
      return false;
    }
    if (!parked.isEmpty() && failure == null && !consumerClosed) {
      return false;
    }
    ending = true;
    return true;
  }

  /** The parked workers, removed; for the thread ending production. */
  public List<W> drainParked() {
    lock.lock();
    try {
      List<W> drained = new ArrayList<>(parked);
      parked.clear();
      return drained;
    } finally {
      lock.unlock();
    }
  }

  /**
   * Seals production's outcome: {@code error}, or a failure recorded before this call, or success.
   * Every later {@link #fail} is a no-op, so the returned outcome is final.
   */
  public RuntimeException decide(RuntimeException error) {
    lock.lock();
    try {
      decided = true;
      return failure != null ? failure : error;
    } finally {
      lock.unlock();
    }
  }

  /**
   * Production ends with {@code error}, or {@code null}: the stream fails, unless it already
   * failed, or ends after its queued batches. Returns the untaken batches of a failed or
   * consumer-closed stream, which the caller closes before {@link #markProductionDone()}; wakes
   * every waiter.
   */
  public List<ResultUnit> endProduction(RuntimeException error) {
    lock.lock();
    try {
      if (error != null && failure == null) {
        failure = error;
      }
      if (failure == null) {
        ended = true;
      }
      List<ResultUnit> discarded = failure != null || consumerClosed ? drainQueue() : List.of();
      changed.signalAll();
      return discarded;
    } finally {
      lock.unlock();
    }
  }

  /**
   * Production released every resource, every discarded batch, and its holder token; wakes every
   * waiter for production's end.
   */
  public void markProductionDone() {
    List<ResultUnit> discarded;
    lock.lock();
    try {
      productionDone = true;
      discarded = consumerClosed ? drainQueue() : List.of();
      changed.signalAll();
    } finally {
      lock.unlock();
    }
    closeAll(discarded);
  }

  /** Production ended with {@code error}, or {@code null}, all at once; for tests. */
  public void productionEnded(RuntimeException error) {
    try {
      closeAll(endProduction(error));
    } finally {
      markProductionDone();
    }
  }

  /**
   * Takes the next batch, waiting until one is published, the stream ended or failed, or {@code
   * deadlineNanos} passes while production runs. A failure is returned before any queued batch. The
   * deadline applies only while production runs, also to queued batches; once it passed, an empty
   * outcome is returned.
   *
   * @throws IllegalStateException if the consumer closed the stream
   */
  public Taken<W> take(long deadlineNanos) {
    lock.lock();
    try {
      while (true) {
        if (consumerClosed) {
          throw new IllegalStateException("the result stream is closed");
        }
        if (failure != null) {
          return new Taken<>(null, false, failure, null);
        }
        if (!productionDone && deadlineNanos - System.nanoTime() <= 0) {
          return new Taken<>(null, false, null, null);
        }
        if (size > 0) {
          ResultUnit batch = queue[head];
          queue[head] = null;
          head = (head + 1) % queue.length;
          size--;
          W resume = parked.pollFirst();
          if (resume != null) {
            active++;
          }
          changed.signalAll();
          return new Taken<>(batch, false, null, resume);
        }
        if (ended) {
          return new Taken<>(null, true, null, null);
        }
        long remaining = deadlineNanos - System.nanoTime();
        if (remaining <= 0) {
          return new Taken<>(null, false, null, null);
        }
        waitStarting();
        changed.awaitNanos(Math.min(remaining, POLL_NANOS));
      }
    } catch (InterruptedException interrupted) {
      return new Taken<>(null, false, null, null, true);
    } finally {
      waitEnded();
      lock.unlock();
    }
  }

  /**
   * Waits until a batch is queued, the stream ended or failed, or {@code deadlineNanos} passes,
   * without taking anything. An interrupt ends the wait with its flag cleared.
   */
  public Ready awaitReady(long deadlineNanos) {
    lock.lock();
    try {
      while (size == 0 && !ended && failure == null) {
        long remaining = deadlineNanos - System.nanoTime();
        if (remaining <= 0) {
          return Ready.DEADLINE;
        }
        waitStarting();
        changed.awaitNanos(Math.min(remaining, POLL_NANOS));
      }
      return Ready.READY;
    } catch (InterruptedException interrupted) {
      return Ready.INTERRUPTED;
    } finally {
      waitEnded();
      lock.unlock();
    }
  }

  /**
   * The consumer lets go: later offers are refused and untaken batches are closed now or, if
   * production still runs, when it ends. Returns whether production is done.
   */
  public boolean closeConsumer() {
    List<ResultUnit> discarded;
    boolean done;
    lock.lock();
    try {
      consumerClosed = true;
      discarded = drainQueue();
      done = productionDone;
      changed.signalAll();
    } finally {
      lock.unlock();
    }
    closeAll(discarded);
    return done;
  }

  /**
   * Waits until production is done or {@code deadlineNanos} passes; returns whether it is done.
   * Interrupts do not end the wait, which is bounded anyway: the flag is restored before returning,
   * so a cancelled consumer still observes production's end before it lets go.
   */
  boolean awaitProductionDone(long deadlineNanos) {
    boolean interrupted = false;
    lock.lock();
    try {
      while (!productionDone) {
        long remaining = deadlineNanos - System.nanoTime();
        if (remaining <= 0) {
          return false;
        }
        try {
          changed.awaitNanos(Math.min(remaining, POLL_NANOS));
        } catch (InterruptedException interrupt) {
          interrupted = true;
        }
      }
      return true;
    } finally {
      lock.unlock();
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
    }
  }

  /**
   * Whether the stream ended successfully and no published batch is left to take. True as soon as
   * the end was handed out, which may be before production released its resources: a successful end
   * is final, because no failure is recorded once the stream ended.
   */
  public boolean exhausted() {
    lock.lock();
    try {
      return ended && size == 0;
    } finally {
      lock.unlock();
    }
  }

  /** Whether production released its resources. */
  public boolean productionDone() {
    lock.lock();
    try {
      return productionDone;
    } finally {
      lock.unlock();
    }
  }

  /** The stream's first failure, or {@code null}. */
  RuntimeException failure() {
    lock.lock();
    try {
      return failure;
    } finally {
      lock.unlock();
    }
  }

  /** The number of published, untaken batches; for tests. */
  public int queued() {
    lock.lock();
    try {
      return size;
    } finally {
      lock.unlock();
    }
  }

  /** The number of parked workers; for tests. */
  int parkedCount() {
    lock.lock();
    try {
      return parked.size();
    } finally {
      lock.unlock();
    }
  }

  private List<ResultUnit> drainQueue() {
    List<ResultUnit> drained = new ArrayList<>(size);
    while (size > 0) {
      drained.add(queue[head]);
      queue[head] = null;
      head = (head + 1) % queue.length;
      size--;
    }
    return drained;
  }

  public static void closeAll(List<? extends ResultUnit> units) {
    RuntimeException failure = null;
    for (ResultUnit unit : units) {
      failure = Cleanup.close(unit, failure);
    }
    if (failure != null) {
      throw failure;
    }
  }
}
