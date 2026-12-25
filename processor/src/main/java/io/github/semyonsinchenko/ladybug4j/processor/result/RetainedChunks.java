package io.github.semyonsinchenko.ladybug4j.processor.result;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.processor.Cleanup;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.StageBindings;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The data chunks one prepared statement's workers keep between executions: per pipeline and
 * worker, the result-set chunks with the vectors installed into them, and the chunks adopting
 * operators own. An execution takes a worker's set, resets it, and gives it back after a normal
 * end; every other end discards it.
 *
 * <p>Memory: every retained byte is reserved under {@link #governor()}, a child of the database
 * budget in the {@code DERIVED} pool, and registered in a child of the cache's scope, one per set.
 * While a set serves an execution its vectors grow through the execution's governor, and a set
 * holding any buffer not reserved under this cache's governor is discarded rather than kept, so no
 * retained chunk points at execution memory. Idle sets are released by {@link #evict} when the
 * budget needs memory.
 *
 * <p>Lifetime: statement-retained ({@code STATEMENT_RETAINED}): owned by one prepared statement and
 * released by its owner ({@link #release}) when the statement or the database closes, or earlier by
 * {@link #evict}; the scope and governor close once no execution holds a set any more. A set an
 * execution takes is execution-global while the execution runs, and each worker's chunks in it are
 * worker-local. Thread safety: every method takes the cache's lock; {@link #evict}, which may run
 * on any thread, only tries it.
 */
public final class RetainedChunks {

  /**
   * UTF-8 data each string vector of a retained chunk reserves when the chunk is created, so small
   * strings never grow it during an execution.
   */
  public static final long UTF8_PRESIZE_BYTES = 4096;

  private final MemoryGovernor governor;
  private final MemoryScope scope;
  private final ReentrantLock lock = new ReentrantLock();
  private final Map<Long, WorkerChunks> idle = new HashMap<>();
  // Workers whose set held execution memory at the end of an execution of the current plan, for
  // example vectors an operator without retention installed into a result-set chunk: they
  // allocate per execution from then on, since a set that is never kept only costs more.
  private final java.util.Set<Long> refused = new java.util.HashSet<>();
  private PhysicalPlan plan;
  private StageBindings bindings;
  // Sets taken or created for an execution and not yet given back or discarded.
  private int outstanding;
  private boolean released;
  private boolean finished;

  /**
   * A cache whose chunks are reserved under {@code governor} and registered in children of {@code
   * scope}; the cache owns both and closes them once released and no set is outstanding.
   */
  public RetainedChunks(MemoryGovernor governor, MemoryScope scope) {
    this.governor = governor;
    this.scope = scope;
  }

  public MemoryGovernor governor() {
    return governor;
  }

  /**
   * Starts an execution of {@code plan} with {@code bindings}: idle sets of another plan or
   * bindings are closed, since their chunks were shaped by them.
   */
  public void beginExecution(PhysicalPlan plan, StageBindings bindings) {
    lock.lock();
    try {
      if (this.plan != plan || this.bindings != bindings) {
        closeIdle();
        refused.clear();
        this.plan = plan;
        this.bindings = bindings;
      }
    } finally {
      lock.unlock();
    }
  }

  /**
   * The set of worker {@code worker} of pipeline {@code pipelineId} for a starting execution: the
   * idle set, reset, when it holds {@code resultChunks} result-set chunks; otherwise a new empty
   * set; null once the cache was released.
   */
  public WorkerChunks take(int pipelineId, int worker, int resultChunks) {
    lock.lock();
    try {
      if (released || refused.contains(key(pipelineId, worker))) {
        return null;
      }
      WorkerChunks set = idle.remove(key(pipelineId, worker));
      outstanding++;
      if (set != null && set.resultChunks.size() == resultChunks) {
        return set.reuse();
      }
      if (set != null) {
        set.close();
      }
      MemoryScope setScope =
          scope.createChild("retained-p" + pipelineId + "-w" + worker, ScopeRole.POOL);
      return new WorkerChunks(this, pipelineId, worker, setScope, false);
    } finally {
      lock.unlock();
    }
  }

  /**
   * Keeps {@code set}, used by an execution of {@code executed} that ended normally, as its
   * worker's idle set; closes it instead when the cache was released or moved to another plan.
   */
  public void giveBack(WorkerChunks set, PhysicalPlan executed, StageBindings executedBindings) {
    lock.lock();
    try {
      outstanding--;
      WorkerChunks replaced =
          released || plan != executed || bindings != executedBindings
              ? set
              : idle.put(key(set.pipelineId, set.worker), set);
      if (replaced != null) {
        replaced.close();
      }
      finishIfDone();
    } finally {
      lock.unlock();
    }
  }

  /** Closes {@code set}, used by an execution that failed, or that holds execution memory. */
  public void discard(WorkerChunks set) {
    lock.lock();
    try {
      outstanding--;
      set.close();
      finishIfDone();
    } finally {
      lock.unlock();
    }
  }

  /**
   * Closes {@code set}, which held execution memory when its execution ended, and lets its worker
   * allocate per execution for the rest of the current plan.
   */
  public void refuse(WorkerChunks set) {
    lock.lock();
    try {
      outstanding--;
      refused.add(key(set.pipelineId, set.worker));
      set.close();
      finishIfDone();
    } finally {
      lock.unlock();
    }
  }

  /**
   * Releases idle sets until at least {@code bytes} were released; returns the bytes released from
   * this cache's governor. Never waits: a cache another thread holds is skipped.
   */
  public long evict(long bytes) {
    if (!lock.tryLock()) {
      return 0;
    }
    try {
      long before = governor.outstandingBytes();
      for (WorkerChunks set : new ArrayList<>(idle.values())) {
        if (before - governor.outstandingBytes() >= bytes) {
          break;
        }
        idle.remove(key(set.pipelineId, set.worker));
        set.close();
      }
      return Math.max(0, before - governor.outstandingBytes());
    } finally {
      lock.unlock();
    }
  }

  /**
   * The workers of the current plan whose set held execution memory when an execution ended, as
   * {@code pipelineId:worker}; they allocate per execution until the plan changes.
   */
  public List<String> refusedWorkers() {
    lock.lock();
    try {
      List<String> workers = new ArrayList<>();
      for (long key : refused) {
        workers.add((key >>> 32) + ":" + (int) key);
      }
      return workers;
    } finally {
      lock.unlock();
    }
  }

  /** The bytes this cache holds reserved, idle and taken sets together. */
  public long retainedBytes() {
    return governor.outstandingBytes();
  }

  /**
   * Closes every idle set and lets no further execution take one; the scope and governor close once
   * every outstanding set came back. Idempotent.
   */
  public void release() {
    lock.lock();
    try {
      released = true;
      closeIdle();
      finishIfDone();
    } finally {
      lock.unlock();
    }
  }

  /** Whether {@link #release} ran. */
  public boolean isReleased() {
    lock.lock();
    try {
      return released;
    } finally {
      lock.unlock();
    }
  }

  private void finishIfDone() {
    if (!released || outstanding > 0 || finished) {
      return;
    }
    finished = true;
    try {
      scope.close();
    } finally {
      governor.close();
    }
  }

  private void closeIdle() {
    for (WorkerChunks set : idle.values()) {
      set.close();
    }
    idle.clear();
  }

  private static long key(int pipelineId, int worker) {
    return ((long) pipelineId << 32) | (worker & 0xffffffffL);
  }

  /**
   * One worker's retained chunks: its result-set chunks in descriptor order, and the chunks its
   * operators own, by operator ID and ordinal. Every chunk is reserved under the cache's governor
   * and registered in the set's own scope.
   */
  public static final class WorkerChunks {

    public final RetainedChunks cache;
    final int pipelineId;
    final int worker;
    public final MemoryGovernor governor;
    public final MemoryScope scope;
    public final List<DataChunk> resultChunks = new ArrayList<>();
    public final Map<Long, DataChunk> owned = new HashMap<>();
    // Whether the set came back from an earlier execution: its chunks hold their vectors.
    public final boolean reused;
    private boolean closed;

    private WorkerChunks(
        RetainedChunks cache, int pipelineId, int worker, MemoryScope scope, boolean reused) {
      this.cache = cache;
      this.pipelineId = pipelineId;
      this.worker = worker;
      this.governor = cache.governor;
      this.scope = scope;
      this.reused = reused;
    }

    /** This set as the input of a new execution: every chunk reset to a fresh chunk's state. */
    private WorkerChunks reuse() {
      WorkerChunks next = new WorkerChunks(cache, pipelineId, worker, scope, true);
      next.resultChunks.addAll(resultChunks);
      next.owned.putAll(owned);
      for (DataChunk chunk : next.resultChunks) {
        chunk.reset(0);
      }
      for (DataChunk chunk : next.owned.values()) {
        chunk.reset(0);
      }
      return next;
    }

    public static long ownedKey(int operatorId, int ordinal) {
      return ((long) operatorId << 32) | (ordinal & 0xffffffffL);
    }

    /**
     * Ends the vectors' growth through the execution's governor and reports whether every chunk is
     * open and every chunk and buffer is reserved under the cache's governor, so the set may be
     * kept.
     */
    public boolean endExecution() {
      boolean keep = !closed;
      List<DataChunk> all = new ArrayList<>(resultChunks);
      all.addAll(owned.values());
      for (DataChunk chunk : all) {
        if (chunk.isClosed()) {
          keep = false;
          continue;
        }
        // A chunk created under the execution's governor, after a denial, holds execution memory.
        keep &= chunk.state().governor() == governor;
        for (ValueVector vector : chunk.vectors()) {
          if (vector != null) {
            vector.growThrough(null);
            keep &= vector.ownedBy(governor);
          }
        }
      }
      return keep;
    }

    /** Closes every chunk and the set's scope, which releases their buffers. Idempotent. */
    private void close() {
      if (closed) {
        return;
      }
      closed = true;
      RuntimeException failure = null;
      for (DataChunk chunk : owned.values()) {
        failure = Cleanup.close(chunk, failure);
      }
      for (DataChunk chunk : resultChunks) {
        failure = Cleanup.close(chunk, failure);
      }
      failure = Cleanup.close(scope, failure);
      if (failure != null) {
        throw failure;
      }
    }
  }
}
