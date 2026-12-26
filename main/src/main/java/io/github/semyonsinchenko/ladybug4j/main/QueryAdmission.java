package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * A database's bound on executions whose production runs at once, across all its connections: an
 * execution takes a slot before its query governor opens and gives it back when the governor
 * closes, at the end of production (a stream parked on a slow consumer keeps its slot, because it
 * keeps its memory). Executions beyond the limit wait in first-come order for at most the wait
 * timeout and then fail with {@link QueryExecutionException#ADMISSION_TIMEOUT}; a waiter cancelled
 * by its connection or by the database's close fails with the cancellation diagnostic. With a queue
 * bound, an execution that finds that many already waiting fails at once with {@link
 * QueryExecutionException#ADMISSION_REJECTED}, so a server sheds load instead of letting waits pile
 * up. A limit of zero admits every execution at once and only counts; a queue bound of zero bounds
 * nothing.
 *
 * <p>Threading: every method is safe from any thread; waits are bounded by the wait timeout.
 */
public final class QueryAdmission {

  private final int limit;
  private final int maxQueued;
  private final long waitNanos;
  private final ReentrantLock lock = new ReentrantLock();
  private final Condition changed = lock.newCondition();
  private final ArrayDeque<Waiter> queue = new ArrayDeque<>();
  private int running;
  private long admitted;
  private long rejected;
  private long timedOut;
  private boolean closed;

  /** One queued execution; its connection may cancel it. */
  static final class Waiter {
    private boolean granted;
    private boolean cancelled;
  }

  /**
   * The admission counters, a snapshot taken under the admission's lock.
   *
   * @param limit the most executions running at once; {@code 0} for no limit
   * @param running executions holding a slot: from admission to the end of their production
   * @param queued executions waiting for a slot
   * @param admitted executions given a slot since the database opened
   * @param rejected executions that failed with {@code LBJ-processor-admission-rejected}
   * @param timedOut executions that failed with {@code LBJ-processor-admission-timeout}
   */
  public record Status(
      int limit, int running, int queued, long admitted, long rejected, long timedOut) {}

  QueryAdmission(int limit, int maxQueued, Duration wait) {
    if (limit < 0 || maxQueued < 0) {
      throw new IllegalArgumentException(
          "admission limit and queue bound must not be negative: " + limit + ", " + maxQueued);
    }
    this.limit = limit;
    this.maxQueued = maxQueued;
    this.waitNanos = wait.toNanos();
  }

  /**
   * Takes a slot, waiting behind earlier executions when {@code limit} run; {@code waiter} is the
   * caller's handle for {@link #cancel}, which must be fresh.
   *
   * @throws QueryExecutionException {@link QueryExecutionException#ADMISSION_TIMEOUT} when no slot
   *     freed within the wait, or the cancellation diagnostic when the waiter or the admission was
   *     cancelled first
   */
  void acquire(Waiter waiter) {
    lock.lock();
    try {
      if (closed || waiter.cancelled) {
        throw cancelled();
      }
      if (limit == 0 || (running < limit && queue.isEmpty())) {
        running++;
        admitted++;
        return;
      }
      if (maxQueued > 0 && queue.size() >= maxQueued) {
        rejected++;
        throw QueryExecutionException.admissionRejected(
            limit + " executions were running and " + maxQueued + " were waiting");
      }
      queue.addLast(waiter);
      long remaining = waitNanos;
      while (!waiter.granted && !waiter.cancelled && remaining > 0) {
        remaining = changed.awaitNanos(remaining);
      }
      if (waiter.granted) {
        return;
      }
      queue.remove(waiter);
      if (waiter.cancelled) {
        throw cancelled();
      }
      timedOut++;
      throw QueryExecutionException.admissionTimedOut(
          limit
              + " executions were running and none ended within "
              + TimeUnit.NANOSECONDS.toMillis(waitNanos)
              + " ms");
    } catch (InterruptedException interrupted) {
      // The caller's thread was interrupted while it waited: the wait ends as a cancellation and
      // the interrupt status stays set, as for an interrupted execution.
      queue.remove(waiter);
      Thread.currentThread().interrupt();
      throw cancelled();
    } finally {
      lock.unlock();
    }
  }

  /** Gives a slot back: hands it to the first waiter, or frees it. */
  void release() {
    lock.lock();
    try {
      Waiter next = queue.pollFirst();
      if (next != null) {
        next.granted = true;
        admitted++;
        changed.signalAll();
      } else {
        running--;
      }
    } finally {
      lock.unlock();
    }
  }

  /** Ends {@code waiter}'s wait with the cancellation diagnostic, unless it already has a slot. */
  void cancel(Waiter waiter) {
    lock.lock();
    try {
      waiter.cancelled = true;
      changed.signalAll();
    } finally {
      lock.unlock();
    }
  }

  /** Cancels every waiter and every later acquire: the database is closing. */
  void close() {
    lock.lock();
    try {
      closed = true;
      for (Waiter waiter : queue) {
        waiter.cancelled = true;
      }
      changed.signalAll();
    } finally {
      lock.unlock();
    }
  }

  Status status() {
    lock.lock();
    try {
      return new Status(limit, running, queue.size(), admitted, rejected, timedOut);
    } finally {
      lock.unlock();
    }
  }

  private static QueryExecutionException cancelled() {
    return QueryExecutionException.cancelled(
        QueryExecutionException.NO_OPERATOR, QueryExecutionException.NO_PIPELINE);
  }
}
