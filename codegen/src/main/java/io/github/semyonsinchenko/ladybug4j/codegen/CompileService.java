package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.common.support.PlatformSupport;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The database's background compilation service for adaptive mode: a bounded worker pool separate
 * from the query workers, a bounded request queue, deduplication by stage cache key, a finite
 * per-compile timeout, cancellation of a queued request whose every requesting execution was
 * cancelled, and a bounded close.
 *
 * <p>A request is a {@link Request}: one shared cache future, the regions waiting on its outcome,
 * and the execution IDs that requested it. The first request compiles on the pool; a later request
 * for the same key joins the waiters. Completion publishes the outcome to each waiter on the thread
 * that completed the future, so the stage becomes visible through the region's volatile field.
 *
 * <p>Compile threads own no native memory: bytecode emission and class definition are heap only, so
 * the close order relative to the memory manager is safe.
 *
 * <p>Lifetime: one database; closed by {@link CodegenBackend#close(Duration)}.
 */
final class CompileService {

  private record Waiter(CompileTarget region, long executionId) {}

  private static final class Request {
    final StageCacheKey key;
    final CompileTarget source;
    final CompletableFuture<StageCompiler.Outcome> future;
    final List<Waiter> waiters = new ArrayList<>();
    final long submittedAt = System.nanoTime();
    volatile long queueWaitNanos;
    volatile boolean started;
    CompileTask task;

    Request(
        StageCacheKey key, CompileTarget source, CompletableFuture<StageCompiler.Outcome> future) {
      this.key = key;
      this.source = source;
      this.future = future;
    }
  }

  private final StageCache cache;
  private final CodegenOptions options;
  private final ThreadPoolExecutor executor;
  private final Runnable afterCompile;
  private final Object lock = new Object();
  private final Map<StageCacheKey, Request> requests = new HashMap<>();
  private volatile boolean closed;
  private volatile CountDownLatch testGate;
  private volatile long testDelayMillis;
  private volatile java.util.function.LongSupplier clock = System::nanoTime;

  CompileService(StageCache cache, CodegenOptions options) {
    this(cache, options, () -> {});
  }

  /**
   * A service whose compile threads run {@code afterCompile} after each compilation; the backend
   * writes its stage profile there when a write is due, never on a query worker.
   */
  CompileService(StageCache cache, CodegenOptions options, Runnable afterCompile) {
    this.cache = cache;
    this.options = options;
    this.afterCompile = afterCompile;
    this.executor =
        new ThreadPoolExecutor(
            options.compileThreads(),
            options.compileThreads(),
            0L,
            TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(options.compileQueueCapacity()),
            new CompileThreadFactory(),
            new ThreadPoolExecutor.AbortPolicy());
  }

  /** The number of queued or running requests; for tests. */
  int queuedRequests() {
    synchronized (lock) {
      return requests.size();
    }
  }

  /** A gate a test may hold to keep a compile running; production leaves it {@code null}. */
  void testGate(CountDownLatch gate) {
    this.testGate = gate;
  }

  /**
   * The clock adaptive regions measure their interpreted time with, read once by each worker's
   * region state; {@link System#nanoTime} in production.
   */
  java.util.function.LongSupplier clock() {
    return clock;
  }

  /** Replaces the clock of regions started from now on, so a test controls measured time. */
  void testClock(java.util.function.LongSupplier clock) {
    this.clock = clock;
  }

  /** A delay before a compile finishes, so a test can publish it during a long execution. */
  void testDelayMillis(long millis) {
    this.testDelayMillis = millis;
  }

  /**
   * Requests {@code region}'s compilation for {@code execution}. The execution's cancellation flag
   * is checked under the service lock, so a cancellation either sees this request and drops it or
   * is seen here and refuses it; no request can be queued after its execution was cancelled.
   */
  void request(CompileTarget region, ExecutionContext execution) {
    if (execution.isCancelled()) {
      region.cancelledRequest();
      return;
    }
    request(region, execution.executionId(), execution);
  }

  /** A request without an execution context; for tests. */
  void request(CompileTarget region, long executionId) {
    request(region, executionId, null);
  }

  /**
   * Requests {@code region}'s compilation for {@code executionId}. When the same key is already
   * queued or compiling, the region joins that request; a completed cache entry is published at
   * once; a rejected request leaves the region interpreted with {@code QUEUE_FULL}.
   */
  private void request(CompileTarget region, long executionId, ExecutionContext execution) {
    StageCacheKey key = region.key();
    Waiter waiter = new Waiter(region, executionId);
    Request request = null;
    boolean submit = false;
    StageCompiler.Outcome completed = null;
    synchronized (lock) {
      if (closed || (execution != null && execution.isCancelled())) {
        region.cancelledRequest();
        return;
      }
      request = requests.get(key);
      if (request == null) {
        CompletableFuture<StageCompiler.Outcome> future = cache.insert(key);
        if (future == null) {
          // A completed entry (successful, failed, or timed out) already exists for the key.
          CompletableFuture<StageCompiler.Outcome> existing = cache.entry(key);
          if (existing != null && existing.isDone() && !existing.isCompletedExceptionally()) {
            completed = existing.getNow(null);
          }
          if (completed == null) {
            completed =
                StageCompiler.Outcome.failed(
                    FallbackReason.COMPILE_FAILED,
                    "the cached compilation of this stage failed",
                    0,
                    0,
                    0);
          }
        } else {
          request = new Request(key, region, future);
          requests.put(key, request);
          submit = true;
        }
      }
      if (request != null) {
        if (request.future.isDone()) {
          completed = request.future.getNow(null);
          if (completed == null) {
            completed =
                StageCompiler.Outcome.failed(
                    FallbackReason.COMPILE_FAILED, "the compilation was cancelled", 0, 0, 0);
          }
        } else {
          request.waiters.add(waiter);
        }
      }
    }
    if (completed != null) {
      region.finished(completed, 0, StageCache.Status.HIT);
      return;
    }
    if (!submit) {
      // Joined a queued or running request; its completion publishes to this region.
      return;
    }
    Request submitted = request;
    submitted.future.completeOnTimeout(
        StageCompiler.Outcome.failed(
            FallbackReason.COMPILE_TIMEOUT,
            "the compilation exceeded " + options.compileTimeout(),
            0,
            0,
            0),
        options.compileTimeout().toNanos(),
        TimeUnit.NANOSECONDS);
    submitted.future.whenComplete((outcome, failure) -> finish(submitted, outcome, failure));
    submitted.task = new CompileTask(submitted);
    try {
      executor.execute(submitted.task);
    } catch (RejectedExecutionException full) {
      reject(submitted);
    }
  }

  private void reject(Request request) {
    List<Waiter> waiters;
    synchronized (lock) {
      requests.remove(request.key, request);
      cache.remove(request.key, request.future);
      waiters = new ArrayList<>(request.waiters);
      request.waiters.clear();
    }
    request.future.cancel(false);
    for (Waiter waiter : waiters) {
      waiter.region.rejected();
    }
  }

  /** Called exactly once per request, by the thread that completed its shared future. */
  private void finish(Request request, StageCompiler.Outcome outcome, Throwable failure) {
    List<Waiter> waiters;
    synchronized (lock) {
      requests.remove(request.key, request);
      waiters = new ArrayList<>(request.waiters);
      request.waiters.clear();
    }
    StageCompiler.Outcome value = outcome;
    if (value == null) {
      value =
          StageCompiler.Outcome.failed(
              FallbackReason.COMPILE_FAILED,
              failure == null ? "the compilation was cancelled" : String.valueOf(failure),
              0,
              0,
              0);
    }
    StageCache.Status status =
        value.failure() == FallbackReason.COMPILE_TIMEOUT
            ? StageCache.Status.HIT
            : StageCache.Status.MISS;
    for (Waiter waiter : waiters) {
      waiter.region.finished(value, request.queueWaitNanos, status);
    }
  }

  /**
   * Removes {@code executionId} from every request's waiters. A request whose waiters become empty
   * while still queued is removed, its cache future cancelled, and its regions return to {@code
   * IDLE}; a running request is never interrupted and still completes for later executions.
   */
  void executionCancelled(long executionId) {
    List<Request> dropped = new ArrayList<>();
    List<CompileTarget> cancelledRegions = new ArrayList<>();
    synchronized (lock) {
      for (Request request : requests.values()) {
        Iterator<Waiter> waiters = request.waiters.iterator();
        while (waiters.hasNext()) {
          Waiter waiter = waiters.next();
          if (waiter.executionId == executionId) {
            waiters.remove();
            cancelledRegions.add(waiter.region);
          }
        }
        if (request.waiters.isEmpty() && !request.started) {
          dropped.add(request);
        }
      }
      for (Request request : dropped) {
        requests.remove(request.key, request);
        cache.remove(request.key, request.future);
      }
    }
    for (Request request : dropped) {
      if (request.task != null) {
        executor.remove(request.task);
      }
      request.future.cancel(false);
    }
    for (CompileTarget region : cancelledRegions) {
      region.cancelledRequest();
    }
  }

  /**
   * Stops accepting requests, cancels every queued one, and waits up to {@code timeout} for the
   * running compiles. Returns whether no compile thread is alive; a compile that outlives the
   * timeout keeps running, like a worker that does not stop.
   */
  boolean close(Duration timeout) {
    synchronized (lock) {
      if (closed) {
        return true;
      }
      closed = true;
      for (Request request : new ArrayList<>(requests.values())) {
        cache.remove(request.key, request.future);
        request.future.cancel(false);
      }
      requests.clear();
    }
    // Cancellation is cooperative: drain the queue without interrupting a thread, so a compile
    // that is already running either finishes within the join timeout or is reported.
    List<Runnable> queued = new ArrayList<>();
    executor.getQueue().drainTo(queued);
    for (Runnable runnable : queued) {
      if (runnable instanceof CompileTask task) {
        task.request.future.cancel(false);
      }
    }
    executor.shutdown();
    try {
      return executor.awaitTermination(timeout.toMillis(), TimeUnit.MILLISECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  private final class CompileTask implements Runnable {
    private final Request request;

    CompileTask(Request request) {
      this.request = request;
    }

    @Override
    public void run() {
      request.started = true;
      request.queueWaitNanos = System.nanoTime() - request.submittedAt;
      synchronized (lock) {
        request.source.compiling();
      }
      CountDownLatch gate = testGate;
      if (gate != null) {
        try {
          gate.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          return;
        }
      }
      if (request.future.isDone()) {
        // Timed out or cancelled while queued: discard the result, as a late compilation does.
        return;
      }
      long delay = testDelayMillis;
      if (delay > 0) {
        try {
          Thread.sleep(delay);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          return;
        }
      }
      RegionCompileEvent event = PlatformSupport.JFR ? new RegionCompileEvent() : null;
      if (event != null) {
        event.begin();
      }
      try {
        StageCompiler.Outcome outcome;
        try {
          outcome = request.source.emitAndDefine(options);
        } catch (RuntimeException failure) {
          outcome =
              StageCompiler.Outcome.failed(
                  FallbackReason.COMPILE_FAILED, "rendering failed: " + failure, 0, 0, 0);
        }
        request.future.complete(outcome);
      } finally {
        if (event != null) {
          event.end();
        }
        if (event != null && event.shouldCommit()) {
          request.source.describe(event);
          event.cacheStatus = StageCache.Status.MISS.name();
          event.queueWaitNanos = request.queueWaitNanos;
          event.commit();
        }
      }
      afterCompile.run();
    }
  }

  private static final class CompileThreadFactory implements ThreadFactory {
    @Override
    public Thread newThread(Runnable runnable) {
      Thread thread = new Thread(runnable);
      thread.setName("ladybug4j-compile-" + THREAD_IDS.incrementAndGet());
      thread.setDaemon(true);
      return thread;
    }
  }

  private static final AtomicInteger THREAD_IDS = new AtomicInteger();
}
