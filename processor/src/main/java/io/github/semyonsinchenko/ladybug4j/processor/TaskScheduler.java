package io.github.semyonsinchenko.ladybug4j.processor;

import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The fixed pool of worker threads that run every task's worker jobs: native {@code TaskScheduler}
 * ({@code src/common/task_system/task_scheduler.cpp}). It has exactly {@code threads} platform
 * daemon threads named {@code ladybug4j-worker-N}, started at creation, so per-worker pools and
 * memory credits stay bounded. A dependency pipeline's coordinating caller thread waits and
 * finalizes, as in native, and runs the worker itself only when the pipeline has exactly one
 * (change 124.13); the streamed root pipeline is finalized by whichever thread ends its production.
 * A {@code ThreadPoolExecutor} with one shared queue runs the jobs: change 124.14 measured a
 * work-stealing {@code ForkJoinPool} against it and kept the executor.
 *
 * <p>Lifetime: owned by the database ({@code EXECUTION_GLOBAL}); {@link #close(Duration)} stops the
 * threads with a bounded join.
 */
public final class TaskScheduler implements AutoCloseable {

  private final int threads;
  private final ThreadPoolExecutor executor;
  private final List<Thread> workers = new CopyOnWriteArrayList<>();
  private volatile Runnable beforeSubmit;

  private TaskScheduler(int threads) {
    this.threads = threads;
    AtomicInteger counter = new AtomicInteger();
    ThreadFactory factory =
        job -> {
          Thread thread = new Thread(job, "ladybug4j-worker-" + counter.getAndIncrement());
          thread.setDaemon(true);
          workers.add(thread);
          return thread;
        };
    this.executor =
        new ThreadPoolExecutor(
            threads, threads, 0, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(), factory);
    executor.prestartAllCoreThreads();
  }

  /** Starts a scheduler with {@code threads} worker threads. */
  public static TaskScheduler create(int threads) {
    if (threads < 1) {
      throw new IllegalArgumentException("threads must be positive: " + threads);
    }
    return new TaskScheduler(threads);
  }

  /** The number of worker threads. */
  public int threads() {
    return threads;
  }

  /**
   * The heap bytes the worker threads have allocated so far, summed: a diagnostic for
   * allocation-budget tests, which difference it around executions. Not a hot-path call.
   */
  public long workerAllocatedBytes() {
    com.sun.management.ThreadMXBean bean =
        (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    long total = 0;
    for (Thread worker : workers) {
      long bytes = bean.getThreadAllocatedBytes(worker.threadId());
      if (bytes > 0) {
        total += bytes;
      }
    }
    return total;
  }

  /** Whether this thread belongs to this scheduler; checked once before iterative dispatch. */
  public boolean isWorkerThread(Thread thread) {
    return workers.contains(thread);
  }

  /** The worker threads; for tests in this package. */
  List<Thread> workerThreads() {
    return List.copyOf(workers);
  }

  /** The number of jobs queued and not yet started; for tests in this package. */
  int queuedJobs() {
    return executor.getQueue().size();
  }

  /**
   * Runs {@code hook} on the submitting thread before each job is submitted or queued; a test seam
   * for this package, which uses it to close the scheduler between two submissions.
   */
  void beforeEachSubmit(Runnable hook) {
    beforeSubmit = hook;
  }

  <T> Future<T> submit(Callable<T> job) {
    runBeforeSubmit();
    return executor.submit(job);
  }

  /**
   * Queues {@code job}; a job still queued when the scheduler closes is cancelled, which runs its
   * {@link FutureTask#done()} on the closing thread.
   */
  void execute(FutureTask<?> job) {
    runBeforeSubmit();
    executor.execute(job);
  }

  private void runBeforeSubmit() {
    Runnable hook = beforeSubmit;
    if (hook != null) {
      hook.run();
    }
  }

  /**
   * Stops accepting jobs, cancels queued ones, and waits at most {@code timeout} for the threads to
   * end. Running jobs are never interrupted: they stop when they observe their execution's
   * cancellation flag, which the database raises before closing the scheduler. Returns whether the
   * threads ended; idempotent.
   */
  public boolean close(Duration timeout) {
    executor.shutdown();
    // Queued jobs never start; cancelling their futures lets waiting coordinators fail at once
    // with the cancellation diagnostic instead of waiting for their deadline.
    List<Runnable> queued = new ArrayList<>();
    executor.getQueue().drainTo(queued);
    for (Runnable job : queued) {
      if (job instanceof Future<?> future) {
        future.cancel(false);
      }
    }
    try {
      return executor.awaitTermination(timeout.toNanos(), TimeUnit.NANOSECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  /** {@link #close(Duration)} with {@link ExecutionOptions#DEFAULT_JOIN_TIMEOUT}. */
  @Override
  public void close() {
    if (!close(ExecutionOptions.DEFAULT_JOIN_TIMEOUT)) {
      throw new IllegalStateException(
          "worker threads did not stop within " + ExecutionOptions.DEFAULT_JOIN_TIMEOUT);
    }
  }
}
