package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.accounting.MemoryLeakException;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkPool;
import io.github.semyonsinchenko.ladybug4j.common.vector.PooledBatch;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.processor.result.PooledResult;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Bounded per-worker/per-pipeline pool of reusable {@link ResultSet} slots on the exact {@link
 * DataChunkPool} slot protocol: one result shell stays paired with one chunk slot, and every
 * acquisition returns that pair under a fresh generation. No second owning hierarchy is introduced;
 * the buffers stay owned by the chunk pool's scopes.
 *
 * <p>Native counterpart: result-set reuse surface of {@code
 * src/include/processor/result/result_set.h}. Slots are shapeless at creation; the vector-layout
 * shape fixes on the first {@link #acquire(List)} or {@link #defineShape(List)}. Acquisition resets
 * the borrowed pair before handout: the chunk pool performs the deferred chunk reset, and the
 * multiplicity returns to one. Alternating result shapes (row counts, selection forms, flatness,
 * packed slices, multiplicity) reuse the same bounded shells; the layout shape itself never changes
 * for the lifetime of the pool.
 *
 * <p>Publication contract: {@link PooledResult#markPublished()} followed by {@link
 * PooledResult#close()} discards both the result slot and its chunk slot, so a slot is never reused
 * while published authority remains. A chunk slot discarded by the chunk pool's retention ceiling
 * retires its result shell at the next acquisition.
 *
 * <p>Lifetime: the pool lives for one execution or pipeline stage ({@code EXECUTION_GLOBAL});
 * borrowed results are worker- and batch-local. {@link #close()} rejects further acquisition and
 * reports slots still acquired as {@link MemoryLeakException} naming the pool and the outstanding
 * slot generations; it never blocks on foreign leases.
 */
public final class ResultSetPool implements AutoCloseable {

  // The PooledResult handle and the acquired-set entry; calibrated with -XX:-DoEscapeAnalysis.
  private static final long RESULT_SHELL_BYTES = 160;

  private final String name;
  private final int maxSlots;
  private final DataChunkPool chunkPool;
  private final MemoryMetrics metrics;

  private final List<ResultSlot> slots = new ArrayList<>();
  private final Deque<ResultSlot> idle = new ArrayDeque<>();
  private final Set<ResultSlot> acquired = new HashSet<>();
  private List<VectorLayout> shape;
  private boolean closed;

  /** One built result slot: a result shell permanently paired with one chunk-pool slot. */
  public static final class ResultSlot {

    public final ResultSet resultSet;
    PooledBatch chunkBatch;
    long generation;

    ResultSlot(ResultSet resultSet, PooledBatch chunkBatch, long generation) {
      this.resultSet = resultSet;
      this.chunkBatch = chunkBatch;
      this.generation = generation;
    }
  }

  /** Creates a result pool with the chunk pool's default retention ceiling. */
  public static ResultSetPool create(
      String name,
      int maxSlots,
      int chunkCapacity,
      MemoryGovernor governor,
      MemoryScope parentScope) {
    return create(name, maxSlots, chunkCapacity, governor, parentScope, 0);
  }

  /**
   * Creates a bounded result pool; a positive {@code retentionCeilingBytes} pins the chunk pool's
   * data-region ceiling explicitly.
   */
  public static ResultSetPool create(
      String name,
      int maxSlots,
      int chunkCapacity,
      MemoryGovernor governor,
      MemoryScope parentScope,
      long retentionCeilingBytes) {
    if (name == null || name.isBlank()) {
      throw new IllegalArgumentException("pool name must be non-blank");
    }
    if (maxSlots < 1) {
      throw new IllegalArgumentException("maxSlots must be positive: " + maxSlots);
    }
    if (governor == null) {
      throw new IllegalArgumentException("governor");
    }
    if (parentScope == null) {
      throw new IllegalArgumentException("parentScope");
    }
    DataChunkPool chunkPool =
        DataChunkPool.create(
            name + "-chunks",
            maxSlots,
            chunkCapacity,
            governor,
            parentScope,
            retentionCeilingBytes);
    return new ResultSetPool(name, maxSlots, chunkPool, governor.metrics());
  }

  private ResultSetPool(String name, int maxSlots, DataChunkPool chunkPool, MemoryMetrics metrics) {
    this.name = name;
    this.maxSlots = maxSlots;
    this.chunkPool = chunkPool;
    this.metrics = metrics;
  }

  /**
   * The documented per-acquire shell constant: the most heap bytes one steady-state acquire, use
   * through views, and close of a result with {@code vectors} vectors may allocate, independent of
   * the row count. It is the chunk pool's {@link DataChunkPool#borrowShellBudgetBytes(int)} plus
   * this pool's own result shell. Allocation-budget tests assert against it; it is not a runtime
   * limit.
   */
  public static long acquireShellBudgetBytes(int vectors) {
    return DataChunkPool.borrowShellBudgetBytes(vectors) + RESULT_SHELL_BYTES;
  }

  /** Pins the vector-layout shape of every slot; must match a shape fixed earlier. */
  public void defineShape(List<VectorLayout> layouts) {
    List<VectorLayout> requested = copyAndValidate(layouts);
    chunkPool.defineShape(requested);
    synchronized (this) {
      shape = requested;
    }
  }

  private static List<VectorLayout> copyAndValidate(List<VectorLayout> layouts) {
    if (layouts == null) {
      throw new IllegalArgumentException("layouts");
    }
    List<VectorLayout> requested = new ArrayList<>(layouts.size());
    for (VectorLayout layout : layouts) {
      if (layout == null) {
        throw new IllegalArgumentException("layout");
      }
      requested.add(layout);
    }
    return List.copyOf(requested);
  }

  /**
   * Acquires a result of the given shape, fixing the pool shape on the first call. The returned
   * slot is reset before handout: the chunk is back at its full-capacity {@code ALL} output state
   * and the multiplicity is one.
   *
   * @throws IllegalStateException if the pool has closed, the shape differs from the fixed one, or
   *     the slot bound is reached with no idle slot
   */
  public PooledResult acquire(List<VectorLayout> layouts) {
    List<VectorLayout> requested = copyAndValidate(layouts);
    synchronized (this) {
      ensureOpen();
      chunkPool.defineShape(requested);
      shape = requested;
      return acquireLocked();
    }
  }

  /**
   * Acquires a result of the fixed shape.
   *
   * @throws IllegalStateException if the pool has closed or the shape is not fixed yet
   */
  public PooledResult acquire() {
    synchronized (this) {
      ensureOpen();
      if (shape == null) {
        throw new IllegalStateException(
            "pool '" + name + "' has no fixed shape; call defineShape or acquire(layouts) first");
      }
      return acquireLocked();
    }
  }

  private PooledResult acquireLocked() {
    ResultSlot slot = reacquireIdle();
    boolean fresh = slot == null;
    if (fresh) {
      if (slots.size() >= maxSlots) {
        throw new IllegalStateException(
            "pool '" + name + "' has no idle slot and reached its slot bound " + maxSlots);
      }
      PooledBatch batch = chunkPool.acquire();
      ResultSet resultSet = ResultSet.create();
      resultSet.addChunk(batch.chunk());
      slot = new ResultSlot(resultSet, batch, batch.generation());
      slots.add(slot);
    }
    acquired.add(slot);
    if (fresh) {
      metrics.recordPoolAllocation();
    } else {
      metrics.recordPoolReuse();
    }
    return new PooledResult(this, slot, slot.generation);
  }

  /**
   * Reacquires the paired chunk slot of the first idle result slot, or returns {@code null} after
   * retiring the shell when the chunk slot was discarded at return (published buffers or retention
   * ceiling): the old shell wrapped a closed chunk and can never be handed out again.
   */
  private ResultSlot reacquireIdle() {
    ResultSlot slot = idle.pollFirst();
    if (slot == null) {
      return null;
    }
    try {
      PooledBatch batch = chunkPool.reacquire(slot.chunkBatch);
      slot.chunkBatch = batch;
      slot.generation = batch.generation();
      // The chunk and vector shells are per-borrow: refresh the shell the result shell stores, so
      // its grouping keeps pointing at the live borrow of the paired slot.
      List<DataChunk> stored = slot.resultSet.chunks();
      for (int index = 0; index < stored.size(); index++) {
        slot.resultSet.replaceChunk(index, batch.chunk());
      }
      slot.resultSet.setMultiplicity(1);
      return slot;
    } catch (IllegalStateException discarded) {
      // The inner batch was already returned and its chunk slot already discarded, so only the
      // stale shell itself must be retired here.
      retireStaleShell(slot);
      return null;
    }
  }

  /**
   * Closes the pool exactly once: acquisition is rejected, idle slots are closed through their
   * result shells and the chunk pool, and slots still acquired are reported as a {@link
   * MemoryLeakException} whose identifiers are the outstanding slot generations. Cleanup never
   * blocks on foreign leases; failures are attached as suppressed diagnostics.
   */
  @Override
  public void close() {
    List<ResultSlot> outstanding;
    RuntimeException primary = null;
    synchronized (this) {
      if (closed) {
        return;
      }
      closed = true;
      outstanding = List.copyOf(acquired);
      acquired.clear();
      for (ResultSlot slot : idle) {
        try {
          slot.resultSet.close();
        } catch (RuntimeException failure) {
          primary = attach(primary, failure);
        }
      }
      idle.clear();
      slots.clear();
    }
    if (!outstanding.isEmpty()) {
      List<Long> generations = new ArrayList<>(outstanding.size());
      for (ResultSlot slot : outstanding) {
        generations.add(slot.generation);
      }
      primary = attachOrKeep(primary, new MemoryLeakException(name, generations));
    }
    try {
      chunkPool.close();
    } catch (RuntimeException failure) {
      primary = attachOrKeep(primary, failure);
    }
    if (primary != null) {
      throw primary;
    }
  }

  public void returnResult(ResultSlot slot, boolean published) {
    synchronized (this) {
      acquired.remove(slot);
      if (closed) {
        slot.resultSet.close();
        slot.chunkBatch.close();
        return;
      }
      if (published) {
        retirePublished(slot);
        return;
      }
      slot.resultSet.setMultiplicity(1);
      slot.chunkBatch.close();
      idle.addLast(slot);
    }
  }

  /**
   * Discards a result slot whose buffers were published: the result shell closes its chunk and the
   * still-open chunk batch is marked published, discarding the paired chunk slot as well.
   */
  private void retirePublished(ResultSlot slot) {
    slots.remove(slot);
    idle.remove(slot);
    slot.resultSet.close();
    slot.chunkBatch.markPublished();
    slot.chunkBatch.close();
    slot.chunkBatch = null;
    metrics.recordPoolDiscard();
  }

  /** Retires a shell whose paired chunk slot was already discarded by the chunk pool. */
  private void retireStaleShell(ResultSlot slot) {
    slots.remove(slot);
    idle.remove(slot);
    slot.resultSet.close();
    slot.chunkBatch = null;
    metrics.recordPoolDiscard();
  }

  private void ensureOpen() {
    if (closed) {
      throw new IllegalStateException("result set pool '" + name + "' is closed");
    }
  }

  private static RuntimeException attach(RuntimeException primary, Throwable next) {
    if (primary == null) {
      return next instanceof RuntimeException runtime ? runtime : new IllegalStateException(next);
    }
    primary.addSuppressed(next);
    return primary;
  }

  private static RuntimeException attachOrKeep(RuntimeException primary, RuntimeException next) {
    if (primary == null) {
      return next;
    }
    primary.addSuppressed(next);
    return primary;
  }
}
