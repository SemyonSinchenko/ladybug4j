package io.github.semyonsinchenko.ladybug4j.common.memory;

import io.github.semyonsinchenko.ladybug4j.common.testing.ExecutionEnd;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.arrow.memory.BufferAllocator;

/**
 * Test-side, query-shaped cancellation harness over the stage-05 memory primitives: sibling workers
 * hold input, output, and scratch retains inside their own {@code WORKER} and {@code SINK} scopes;
 * one worker fails; the harness records the FIRST failure, cancels and joins the siblings within a
 * finite timeout, closes every untransferred retain, and discards local sink state. A result holder
 * exists only between {@link #publishResult(List)} and a failure cleanup, so no partial result
 * escapes.
 */
final class QueryCancellationHarness {

  /** Finite join bound for the executor; the harness has no other unbounded wait. */
  static final int JOIN_TIMEOUT_SECONDS = 5;

  private final BufferAllocator allocator;
  private final MemoryGovernor governor;
  private final MemoryScope queryScope;
  private final MemoryScope resultScope;
  private final MemoryOwner inputOwner;
  private final ExecutorService executor;
  private final List<Worker> workers = new ArrayList<>();
  private final AtomicBoolean cancelled = new AtomicBoolean();
  private final AtomicReference<Throwable> firstFailure = new AtomicReference<>();
  private final List<Throwable> secondaryFailures = new ArrayList<>();
  private List<BufferLease> resultRetains;

  QueryCancellationHarness(
      BufferAllocator allocator,
      MemoryMetrics metrics,
      String name,
      int workerCount,
      int inputRows,
      SegmentLifetimeMode mode) {
    this.allocator = allocator;
    this.governor = new MemoryGovernor(Long.MAX_VALUE, metrics, mode);
    this.queryScope = MemoryScope.create(name, ScopeRole.QUERY);
    this.resultScope = queryScope.createChild(name + "-result", ScopeRole.RESULT);
    this.inputOwner =
        MemoryOwner.allocate(
            allocator, (long) inputRows * Long.BYTES, MemoryPurpose.DATA, governor, queryScope);
    this.executor = Executors.newFixedThreadPool(workerCount);
  }

  /** One sibling worker's held resources; every retain here is untransferred on failure. */
  final class Worker implements AutoCloseable {

    final MemoryScope scope;
    final MemoryScope sink;
    final BufferLease input;
    final MemoryOwner scratch;
    final BufferLease scratchLease;
    final MemoryOwner output;
    final BufferLease outputLease;
    final WorkerMemoryCredit credit;

    Worker(int index) {
      this.scope = queryScope.createChild("worker-" + index, ScopeRole.WORKER);
      this.sink = scope.createChild("sink-" + index, ScopeRole.SINK);
      this.credit = scope.createWorkerCredit(governor);
      this.input = inputOwner.lease();
      this.scratch =
          MemoryOwner.allocate(allocator, 64, MemoryPurpose.DATA, governor, credit, scope);
      this.scratchLease = scratch.lease();
      this.output = MemoryOwner.allocate(allocator, 64, MemoryPurpose.DATA, governor, credit, sink);
      this.outputLease = output.lease();
    }

    /** Closes the untransferred retains and discards the local sink state. */
    @Override
    public void close() {
      input.close();
      scratchLease.close();
      outputLease.close();
      sink.close();
      scope.close();
    }
  }

  MemoryGovernor governor() {
    return governor;
  }

  MemoryScope queryScope() {
    return queryScope;
  }

  MemoryScope resultScope() {
    return resultScope;
  }

  boolean failed() {
    return firstFailure.get() != null;
  }

  Throwable firstFailure() {
    return firstFailure.get();
  }

  /** Failures that arrived after the first one; the root cause never changes. */
  List<Throwable> secondaryFailures() {
    synchronized (secondaryFailures) {
      return List.copyOf(secondaryFailures);
    }
  }

  /** The published result holder, or null before publication and after failure cleanup. */
  List<BufferLease> resultRetains() {
    return resultRetains;
  }

  /** The number of retains registered in the result scope; probes an in-flight transfer. */
  int resultRegisteredLeases() {
    return resultScope.registeredLeases();
  }

  boolean isCancelled() {
    return cancelled.get();
  }

  /** Adds one sibling worker holding input, output, and scratch retains. */
  Worker addWorker() {
    Worker worker = new Worker(workers.size());
    workers.add(worker);
    return worker;
  }

  /** Allocates one intermediate buffer owned by the query scope. */
  MemoryOwner addQueryBuffer(long bytes) {
    return MemoryOwner.allocate(allocator, bytes, MemoryPurpose.DATA, governor, queryScope);
  }

  /** Runs {@code body} on one sibling thread; the body must record its own failures. */
  void submit(Callable<Void> body) {
    executor.submit(body);
  }

  /** Records {@code failure}; the first call wins and later failures become secondary. */
  void recordFailure(Throwable failure) {
    if (!firstFailure.compareAndSet(null, failure)) {
      synchronized (secondaryFailures) {
        secondaryFailures.add(failure);
      }
    }
  }

  /** Publishes the transferred result retains as the query's result holder. */
  void publishResult(List<BufferLease> retains) {
    resultRetains = List.copyOf(retains);
  }

  /**
   * Cancels the siblings, joins the executor within {@link #JOIN_TIMEOUT_SECONDS}, closes every
   * untransferred retain, discards the local sink state and any published result holder, and
   * attaches cleanup failures as suppressed diagnostics of the first failure. Records {@code
   * failureIfNone} first when no worker recorded a failure. Returns whether the join met the
   * timeout.
   *
   * <p>A worker scope and its credit may close only after the worker's last reserve, which the
   * successful join establishes. When the join times out, nothing is closed: the timeout is
   * attached to the first failure (or becomes it) and the method returns {@code false}, so the
   * caller fails deterministically instead of racing a still-running worker.
   */
  boolean cancelJoinAndCleanup(Throwable failureIfNone) {
    firstFailure.compareAndSet(null, failureIfNone);
    cancelled.set(true);
    executor.shutdownNow();
    boolean joined;
    try {
      joined = executor.awaitTermination(JOIN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      joined = false;
    }
    if (!joined) {
      IllegalStateException timeout =
          new IllegalStateException(
              "workers did not join within "
                  + JOIN_TIMEOUT_SECONDS
                  + " s; worker and query scopes were left open");
      if (!firstFailure.compareAndSet(null, timeout)) {
        firstFailure.get().addSuppressed(timeout);
      }
      return false;
    }
    Throwable cleanupFailure = null;
    for (Worker worker : workers) {
      try {
        worker.close();
      } catch (Throwable failure) {
        cleanupFailure = attach(cleanupFailure, failure);
      }
    }
    if (resultRetains != null) {
      for (BufferLease retain : resultRetains) {
        try {
          retain.close();
        } catch (Throwable failure) {
          cleanupFailure = attach(cleanupFailure, failure);
        }
      }
      resultRetains = null;
    }
    try {
      queryScope.close();
    } catch (Throwable failure) {
      cleanupFailure = attach(cleanupFailure, failure);
    }
    try {
      resultScope.close();
    } catch (Throwable failure) {
      cleanupFailure = attach(cleanupFailure, failure);
    }
    try {
      // The execution ends after its scopes closed: in region mode this releases the region.
      ExecutionEnd.release(governor);
    } catch (Throwable failure) {
      cleanupFailure = attach(cleanupFailure, failure);
    }
    Throwable recorded = firstFailure.get();
    if (cleanupFailure != null && recorded != null) {
      recorded.addSuppressed(cleanupFailure);
    }
    return joined;
  }

  private static Throwable attach(Throwable primary, Throwable next) {
    if (primary == null) {
      return next instanceof RuntimeException runtime ? runtime : new IllegalStateException(next);
    }
    primary.addSuppressed(next);
    return primary;
  }
}
