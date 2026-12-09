package io.github.semyonsinchenko.ladybug4j.common.spill;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryLimitExceededException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.common.memory.SpillHook;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

/**
 * The memory planner's view of one query (change 137 design D2-D6): its governor, its spillable
 * consumers, its pinned bytes, and its spill directory. With spilling on it is the governor's
 * {@link SpillHook}: a denied reservation of the query frees spillable memory through {@link
 * #free(long)} on the denied thread.
 *
 * <p>The runtime reports events, never per batch: a pipeline is starting ({@link
 * #pipelineStarting}), a consumer registers or finishes, state is pinned or unpinned. Every event
 * recomputes the database's grants.
 *
 * <p>Lifetime: one per execution ({@code EXECUTION_GLOBAL}); {@link #close()} runs when the
 * execution ends, after its workers were joined and its consumers dropped their runs, and removes
 * the execution's spill files.
 */
public final class QueryMemoryPlan implements SpillHook, AutoCloseable {

  /** The bytes of one query by class (design D1). */
  public record Classes(long spillable, long pinned, long working) {}

  private final MemoryPlanner planner;
  private final MemoryGovernor governor;
  private final long executionId;
  private final List<SpillableConsumer> consumers = new CopyOnWriteArrayList<>();
  private final AtomicLong pinnedBytes = new AtomicLong();
  private final AtomicLong borrowRefusals = new AtomicLong();
  private final AtomicLong pipelineStartWaitNanos = new AtomicLong();
  // Spills of this query's runs in progress on any thread (change 138).
  private final java.util.concurrent.atomic.AtomicInteger spillsInFlight =
      new java.util.concurrent.atomic.AtomicInteger();
  private SpillDirectory directory;
  private volatile boolean closed;

  QueryMemoryPlan(MemoryPlanner planner, MemoryGovernor governor, long executionId) {
    this.planner = planner;
    this.governor = governor;
    this.executionId = executionId;
  }

  /** Whether the database spills; without it consumers do not register and nothing is spilled. */
  public boolean spilling() {
    return planner.spilling();
  }

  /** The query's governor. */
  public MemoryGovernor governor() {
    return governor;
  }

  /** The execution's spill directory, created on first use. */
  public synchronized SpillDirectory directory() {
    if (closed) {
      throw new IllegalStateException("the memory plan of execution " + executionId + " closed");
    }
    if (directory == null) {
      directory = planner.spillManager().openExecution(executionId);
    }
    return directory;
  }

  /**
   * Registers {@code consumer}, owned by the calling thread, and recomputes the grants.
   *
   * @throws IllegalStateException with spilling off
   */
  public void register(SpillableConsumer consumer) {
    if (!spilling()) {
      throw new IllegalStateException("spilling is off");
    }
    consumer.attach(this, Thread.currentThread());
    consumers.add(consumer);
    planner.recompute();
  }

  /** Removes {@code consumer}, whose runs its operator dropped, and recomputes the grants. */
  public void finish(SpillableConsumer consumer) {
    if (consumers.remove(consumer)) {
      consumer.attach(null, null);
      planner.recompute();
    }
  }

  /** The registered consumers; a snapshot. */
  public List<SpillableConsumer> consumers() {
    return List.copyOf(consumers);
  }

  /**
   * Adds {@code delta} bytes, negative to unpin, to the state a reader needs in memory, and
   * recomputes the grants.
   */
  public void pinned(long delta) {
    pinnedBytes.addAndGet(delta);
    planner.recompute();
  }

  /** The least a spillable consumer must be able to hold when its pipeline starts. */
  public long minRunBytes() {
    return planner.settings().minRunBytes();
  }

  /**
   * Waits until each of {@code consumers} new consumers can get the minimum run size, before a
   * pipeline's workers start (memory-manager "Pipeline start reserves each consumer's minimum").
   * Does nothing with spilling off or without consumers.
   *
   * @throws MemoryLimitExceededException naming the minimum when the wait times out
   * @throws CancellationException if the query's waits are cancelled
   */
  public void pipelineStarting(int consumers) {
    if (!spilling() || consumers == 0) {
      return;
    }
    long start = System.nanoTime();
    long timeout = governor.holder().manager().waitTimeoutNanos();
    long minimum = planner.settings().minRunBytes();
    try {
      while (true) {
        long perConsumer = planner.shareFor(this, consumers) / consumers;
        if (perConsumer >= minimum) {
          return;
        }
        if (governor.holder().waitsCancelled() || Thread.currentThread().isInterrupted()) {
          throw new CancellationException(
              "pipeline start of execution " + executionId + " was cancelled");
        }
        if (System.nanoTime() - start > timeout) {
          throw new MemoryLimitExceededException(
              "memory limit denied: a pipeline with "
                  + consumers
                  + " spillable consumers needs the minimum run size of "
                  + minimum
                  + " bytes each, and the room left by pinned, working and other queries' memory"
                  + " gives "
                  + perConsumer);
        }
        LockSupport.parkNanos(MemoryPlanner.POLL_NANOS);
      }
    } finally {
      pipelineStartWaitNanos.addAndGet(System.nanoTime() - start);
    }
  }

  /**
   * The SpillHook of the query's governor: spills runs on the calling thread. When that frees less
   * than {@code bytes} while other threads are spilling this query's runs, it waits for those
   * spills, under the memory wait timeout, since their bytes return to the governor when they end
   * (change 138); the caller then retries its reservation.
   */
  @Override
  public long free(long bytes) {
    if (closed) {
      return 0;
    }
    long freed = planner.steal(this, bytes);
    if (freed >= bytes || spillsInFlight.get() == 0) {
      return freed;
    }
    long deadline = System.nanoTime() + waitTimeoutNanos();
    while (spillsInFlight.get() > 0
        && System.nanoTime() - deadline < 0
        && !Thread.currentThread().isInterrupted()) {
      LockSupport.parkNanos(MemoryPlanner.POLL_NANOS / 20);
    }
    return freed;
  }

  /** The memory wait timeout of the query's manager; one second for a standalone governor. */
  private long waitTimeoutNanos() {
    MemoryManager.Holder holder = governor.holder();
    return holder == null ? MemoryPlanner.POLL_NANOS * 50 : holder.manager().waitTimeoutNanos();
  }

  void spillStarted() {
    spillsInFlight.incrementAndGet();
  }

  void spillEnded() {
    spillsInFlight.decrementAndGet();
  }

  boolean borrow(SpillableConsumer consumer, long bytes) {
    boolean granted = planner.borrow(consumer, bytes);
    if (!granted) {
      borrowRefusals.incrementAndGet();
    }
    return granted;
  }

  /** The bytes the query's consumers hold; racy, a sum of measured gauges. */
  long consumerBytes() {
    long bytes = 0;
    for (SpillableConsumer consumer : consumers) {
      bytes += consumer.bytes();
    }
    return bytes;
  }

  long pinnedBytes() {
    return Math.max(0, pinnedBytes.get());
  }

  /** The query's diagnostic name, its governor's holder name. */
  public String name() {
    return governor.holder().name();
  }

  /** The query's bytes by class (memory-manager "Memory classes"). */
  public Classes classes() {
    long spillable = consumerBytes();
    long pinned = pinnedBytes();
    long working = Math.max(0, governor.outstandingBytes() - spillable - pinned);
    return new Classes(spillable, pinned, working);
  }

  /** Grant requests refused because the room was taken. */
  public long borrowRefusals() {
    return borrowRefusals.get();
  }

  /** Time spent waiting for the minimum at pipeline starts. */
  public long pipelineStartWaitNanos() {
    return pipelineStartWaitNanos.get();
  }

  /** Bytes of the query's runs written to spill files. */
  public long spilledBytes() {
    long bytes = 0;
    for (SpillableConsumer consumer : consumers) {
      bytes += consumer.spilledBytes();
    }
    return bytes;
  }

  boolean isClosed() {
    return closed;
  }

  /**
   * Ends the plan: no more stealing from or for this query, its consumers are forgotten, and its
   * spill directory is removed. Runs its operators did not drop are dropped here. Idempotent.
   */
  @Override
  public void close() {
    SpillDirectory toClose;
    synchronized (this) {
      if (closed) {
        return;
      }
      closed = true;
      toClose = directory;
      directory = null;
    }
    governor.spillHook(null);
    RuntimeException failure = null;
    try {
      for (SpillableConsumer consumer : consumers) {
        for (SpillableRun run : consumer.runs()) {
          try {
            run.drop();
          } catch (RuntimeException e) {
            failure = add(failure, e);
          }
        }
        consumer.attach(null, null);
      }
      consumers.clear();
    } finally {
      planner.remove(this);
      if (toClose != null) {
        try {
          toClose.close();
        } catch (RuntimeException e) {
          failure = add(failure, e);
        }
      }
    }
    if (failure != null) {
      throw failure;
    }
  }

  private static RuntimeException add(RuntimeException first, RuntimeException next) {
    if (first == null) {
      return next;
    }
    first.addSuppressed(next);
    return first;
  }
}
