package io.github.semyonsinchenko.ladybug4j.common.vector;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.memory.accounting.MemoryLeakException;
import io.github.semyonsinchenko.ladybug4j.common.memory.accounting.MemorySizes;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.NestedVectors;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Bounded per-worker/per-pipeline pool of reusable {@link DataChunk} slots: one chunk shell, its
 * vectors, their buffers, and the shared selection storage stay built across batches and are handed
 * out under generation guards. Slots are shapeless at creation; the vector-layout shape fixes on
 * the first {@link #acquire(List)} or an explicit {@link #defineShape(List)} and never changes for
 * the lifetime of the pool.
 *
 * <p>Native counterpart: JVM-specific bounded batch reuse over the batch lifecycle of {@code
 * src/include/common/data_chunk/data_chunk.h}. Acquisition returns a reused idle slot ({@code
 * poolReuse}) or builds a new one ({@code poolAllocation}) while fewer than {@code maxSlots} slots
 * exist and the governor admits the full slot; a denied build fails deterministically and leaves
 * every prior slot usable. The deferred chunk reset happens at acquire, not at return, so a
 * returned slot keeps its last-batch content until it is handed out again.
 *
 * <p>Publication contract: a borrower that lets buffers escape the batch calls {@link
 * PooledBatch#markPublished()}; {@link PooledBatch#close()} of a published batch then discards the
 * slot ({@code poolDiscard}) instead of returning it for reuse, so a slot is never reused while
 * published authority remains. The return path also discards a slot whose owners still carry
 * authority beyond the batch's own leases - an undeclared publication, a consumer lease, or a
 * forgotten slice - so aliased storage can never be rewritten by a later acquisition. The pool does
 * not track consumer leases: the consumers' scopes keep the bytes alive until the leases close, and
 * the discarded slot's owners close immediately while physical release defers to the final
 * outstanding lease.
 *
 * <p>A returned slot whose data regions grew beyond the retention ceiling is discarded as well, so
 * exceptional oversized storage cannot permanently raise the retained pool footprint. The ceiling
 * defaults to four times the per-row cost of the fixed shape times the chunk capacity and can be
 * pinned explicitly at creation.
 *
 * <p>Lifetime: the pool and its slot buffers live for one execution or pipeline stage under a
 * {@code POOL}-role child scope of {@code parentScope} ({@code EXECUTION_GLOBAL}); borrowed batches
 * are worker- and batch-local. A borrower returns a batch through {@link PooledBatch#close()} and
 * never closes the borrowed chunk or vector shells: those shells share the slot's leases, and
 * closing one is the pool's own owner-side operation. {@link #close()} rejects further acquisition,
 * closes idle slots, and reports slots still acquired as {@link MemoryLeakException} naming the
 * pool and the outstanding slot generations; it never blocks on foreign leases.
 */
public final class DataChunkPool implements AutoCloseable {

  private static final int DEFAULT_RETENTION_FACTOR = 4;

  // Calibrated with -XX:-DoEscapeAnalysis, so the bound holds whether or not C2 scalar-replaces
  // the borrow shells and views.
  private static final long BORROW_SHELL_BASE_BYTES = 288;
  private static final long BORROW_SHELL_PER_VECTOR_BYTES = 320;
  // The extra child view shells each view of a nested parent prepares, per nested schema node.
  private static final long BORROW_SHELL_PER_NESTED_PARENT_BYTES = 32;

  private final String name;
  private final int maxSlots;
  private final int chunkCapacity;
  private final MemoryGovernor governor;
  private final MemoryMetrics metrics;
  private final MemoryScope poolScope;
  private final long explicitCeilingBytes;

  private final List<Slot> slots = new ArrayList<>();
  private final Deque<Slot> idle = new ArrayDeque<>();
  private final Set<Slot> acquired = new HashSet<>();
  private List<VectorLayout> shape;
  private long ceilingBytes;
  private int slotCounter;
  private boolean closed;

  /**
   * One built pool slot. The slot owns a {@code POOL}-role child scope holding every buffer owner
   * of the chunk, so a discard or pool close releases the slot's bytes by closing the chunk shell
   * and then the scope. The state (with its reusable scratch) is built once per slot; the chunk and
   * vector shells are rebuilt per acquisition so every borrow carries an immutable expected
   * generation. Generations are assigned by the pool and mirrored into the chunk.
   */
  static final class Slot {

    final MemoryScope scope;
    final DataChunkState state;
    final PoolGuard guard;
    final long initialDataBytes;
    DataChunk chunk;
    long generation;

    Slot(
        MemoryScope scope,
        DataChunkState state,
        DataChunk chunk,
        long initialDataBytes,
        PoolGuard guard) {
      this.scope = scope;
      this.state = state;
      this.chunk = chunk;
      this.initialDataBytes = initialDataBytes;
      this.guard = guard;
    }
  }

  /**
   * Creates a pool with the default retention ceiling. See {@link #create(String, int, int,
   * MemoryGovernor, MemoryScope, long)}.
   */
  public static DataChunkPool create(
      String name,
      int maxSlots,
      int chunkCapacity,
      MemoryGovernor governor,
      MemoryScope parentScope) {
    return create(name, maxSlots, chunkCapacity, governor, parentScope, 0);
  }

  /**
   * Creates a bounded pool under a {@code POOL}-role child scope of {@code parentScope}. A positive
   * {@code retentionCeilingBytes} replaces the default data-region ceiling a returned slot must
   * stay under to be kept for reuse.
   */
  public static DataChunkPool create(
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
    VectorLayout.checkCapacity(chunkCapacity);
    if (governor == null) {
      throw new IllegalArgumentException("governor");
    }
    if (parentScope == null) {
      throw new IllegalArgumentException("parentScope");
    }
    if (retentionCeilingBytes < 0) {
      throw new IllegalArgumentException("negative retention ceiling: " + retentionCeilingBytes);
    }
    MemoryScope poolScope = parentScope.createChild(name, ScopeRole.POOL);
    return new DataChunkPool(
        name, maxSlots, chunkCapacity, governor, poolScope, retentionCeilingBytes);
  }

  private DataChunkPool(
      String name,
      int maxSlots,
      int chunkCapacity,
      MemoryGovernor governor,
      MemoryScope poolScope,
      long explicitCeilingBytes) {
    this.name = name;
    this.maxSlots = maxSlots;
    this.chunkCapacity = chunkCapacity;
    this.governor = governor;
    this.metrics = governor.metrics();
    this.poolScope = poolScope;
    this.explicitCeilingBytes = explicitCeilingBytes;
  }

  /**
   * The documented per-borrow shell constant: the most heap bytes one steady-state acquire, use
   * through {@link VectorView}s, and return of a slot with {@code vectors} vectors may allocate,
   * independent of the row count. It covers the fresh chunk shell and its slot list, the {@link
   * PooledBatch}, one fresh vector shell per vector, and a read and a write view per vector - the
   * objects the fresh-shell-per-borrow rule requires. It is the bound without escape analysis, so
   * it does not depend on JIT state. Allocation-budget tests assert against it; it is not a runtime
   * limit.
   */
  public static long borrowShellBudgetBytes(int vectors) {
    if (vectors < 0) {
      throw new IllegalArgumentException("negative vector count: " + vectors);
    }
    return BORROW_SHELL_BASE_BYTES + BORROW_SHELL_PER_VECTOR_BYTES * vectors;
  }

  /**
   * The documented per-batch heap allowance of a borrow of {@code shape}, nested or not: the base
   * shell constant plus the per-vector constant for every schema node, so that each child vector
   * shell and its view shells count like a top-level vector, plus a small constant per nested
   * parent node for the child view shells its views prepare. Child-view arrays belong to their
   * vectors and are not allocated per batch. The allowance depends only on the schema, never on
   * rows or child values.
   */
  public static long borrowShellBudgetBytes(List<VectorLayout> shape) {
    long nodes = 0;
    long nestedParents = 0;
    for (VectorLayout layout : shape) {
      nodes += layout.nodeCount();
      nestedParents += nestedParents(layout);
    }
    return BORROW_SHELL_BASE_BYTES
        + BORROW_SHELL_PER_VECTOR_BYTES * nodes
        + BORROW_SHELL_PER_NESTED_PARENT_BYTES * nestedParents;
  }

  private static long nestedParents(VectorLayout layout) {
    long parents = layout.isNested() ? 1 : 0;
    for (VectorLayout child : layout.children()) {
      parents += nestedParents(child);
    }
    return parents;
  }

  /** Pins the vector-layout shape of every slot; must match a shape fixed earlier. */
  public void defineShape(List<VectorLayout> layouts) {
    List<VectorLayout> requested = copyAndValidate(layouts);
    synchronized (this) {
      ensureOpen();
      fixShape(requested);
    }
  }

  /**
   * Acquires a batch, fixing the pool shape to {@code layouts} on the first call. The returned slot
   * is reset to its full-capacity {@code ALL} output state before handout; growth of a slot beyond
   * the retention ceiling discards it on return, so the ceiling never accumulates.
   *
   * @throws IllegalStateException if the pool has closed, the shape differs from the fixed one, or
   *     the slot bound is reached with no idle slot
   */
  public PooledBatch acquire(List<VectorLayout> layouts) {
    List<VectorLayout> requested = copyAndValidate(layouts);
    synchronized (this) {
      ensureOpen();
      fixShape(requested);
      return acquireLocked();
    }
  }

  /**
   * Acquires a batch of the fixed shape; the deferred reset of the reused slot happens here, in the
   * acquiring thread, before handout.
   *
   * @throws IllegalStateException if the pool has closed or the shape is not fixed yet
   */
  public PooledBatch acquire() {
    synchronized (this) {
      ensureOpen();
      if (shape == null) {
        throw new IllegalStateException(
            "pool '" + name + "' has no fixed shape; call defineShape or acquire(layouts) first");
      }
      return acquireLocked();
    }
  }

  /**
   * Reacquires the exact slot of an already-returned batch; the mechanism composite pools use to
   * keep a shell paired with its chunk slot. The slot must still exist (not discarded by a
   * published or oversized return) and be idle.
   *
   * @throws IllegalStateException if the pool has closed, the batch was not returned, or the
   *     batch's slot was discarded
   */
  public PooledBatch reacquire(PooledBatch returnedBatch) {
    if (returnedBatch == null) {
      throw new IllegalArgumentException("returnedBatch");
    }
    synchronized (this) {
      ensureOpen();
      returnedBatch.ensureReturned();
      Slot slot = returnedBatch.slot;
      if (!slots.contains(slot)) {
        throw new IllegalStateException(
            "pool '"
                + name
                + "' discarded the slot of generation "
                + returnedBatch.generation()
                + "; it cannot be reacquired");
      }
      if (!idle.remove(slot)) {
        throw new IllegalStateException(
            "pool '"
                + name
                + "' slot of generation "
                + returnedBatch.generation()
                + " is not idle");
      }
      return activate(slot, false);
    }
  }

  /**
   * Closes the pool exactly once: acquisition is rejected, idle slots are closed, and slots still
   * acquired are reported as a {@link MemoryLeakException} whose identifiers are the outstanding
   * slot generations. Cleanup never blocks on foreign leases; failures of the bounded cleanup are
   * attached as suppressed diagnostics.
   */
  @Override
  public void close() {
    List<Slot> outstanding;
    RuntimeException primary = null;
    synchronized (this) {
      if (closed) {
        return;
      }
      closed = true;
      outstanding = List.copyOf(acquired);
      acquired.clear();
      if (!outstanding.isEmpty()) {
        primary = new MemoryLeakException(name, generations(outstanding));
      }
      for (Slot slot : idle) {
        try {
          closeSlot(slot);
        } catch (RuntimeException failure) {
          primary = attach(primary, failure);
        }
      }
      idle.clear();
      slots.clear();
    }
    try {
      poolScope.close();
    } catch (RuntimeException failure) {
      primary = attach(primary, failure);
    }
    if (primary != null) {
      throw primary;
    }
  }

  private PooledBatch acquireLocked() {
    Slot slot = idle.pollFirst();
    boolean fresh = slot == null;
    if (fresh) {
      if (slots.size() >= maxSlots) {
        throw new IllegalStateException(
            "pool '" + name + "' has no idle slot and reached its slot bound " + maxSlots);
      }
      slot = buildSlot();
      slots.add(slot);
    }
    return activate(slot, fresh);
  }

  private PooledBatch activate(Slot slot, boolean fresh) {
    slot.generation = slot.guard.acquire();
    // Fresh shells per acquisition: each borrow carries an immutable expected generation, so
    // references saved from any earlier borrow fail with a stale-batch diagnostic instead of
    // silently touching the live generation.
    ArrayList<ValueVector> borrowVectors = new ArrayList<>(slot.chunk.liveVectors().size());
    for (ValueVector current : slot.chunk.liveVectors()) {
      borrowVectors.add(current.freshBorrowShell(slot.guard, slot.generation));
    }
    slot.chunk =
        DataChunk.freshBorrowShell(
            slot.chunk.capacity(), slot.state, borrowVectors, slot.guard, slot.generation);
    resetSlot(slot);
    acquired.add(slot);
    if (fresh) {
      metrics.recordPoolAllocation();
    } else {
      metrics.recordPoolReuse();
    }
    return new PooledBatch(this, slot, slot.generation);
  }

  private void resetSlot(Slot slot) {
    slot.chunk.reset(slot.chunk.capacity());
  }

  private Slot buildSlot() {
    long slotBytes = slotAllocationBytes(shape);
    // Advisory full-slot admission: reserved and released before any allocation so an obviously
    // oversized build fails before any partial work. The per-buffer reserves during the build
    // below stay the hard limit check and clean up deterministically on denial.
    governor.reserve(slotBytes);
    governor.abandonReservation(slotBytes);
    return buildSlotBuffers();
  }

  private Slot buildSlotBuffers() {
    MemoryScope slotScope =
        poolScope.createChild(name + "-slot-" + (++slotCounter), ScopeRole.POOL);
    DataChunk chunk = null;
    List<ValueVector> vectors = new ArrayList<>(shape.size());
    boolean complete = false;
    try {
      chunk = DataChunk.create(chunkCapacity, governor, slotScope);
      for (VectorLayout layout : shape) {
        ValueVector vector =
            ValueVector.allocate(layout, chunkCapacity, chunk.state(), governor, slotScope);
        vectors.add(vector);
        chunk.setVector(vectors.size() - 1, vector);
      }
      complete = true;
      // Every public access through the chunk and its vectors validates the slot's generation
      // token; the shared state checks the active flag (see PoolGuard). The built shells arm at
      // the first acquisition, which hands out fresh per-borrow shells.
      PoolGuard guard = new PoolGuard();
      chunk.attachPoolGuard(guard);
      chunk.state().attachPoolGuard(guard);
      for (ValueVector vector : vectors) {
        vector.attachPoolGuard(guard, guard.generation());
      }
      return new Slot(slotScope, chunk.state(), chunk, dataRegionBytes(vectors), guard);
    } finally {
      if (!complete) {
        // Close exactly what exists: inserted vectors through the chunk, a partially built vector
        // through the list, then the slot scope, which releases every created owner.
        if (chunk != null) {
          chunk.close();
        }
        for (int i = vectors.size() - 1; i >= 0; i--) {
          vectors.get(i).close();
        }
        slotScope.close();
      }
    }
  }

  void returnBatch(Slot slot, boolean published) {
    synchronized (this) {
      acquired.remove(slot);
      // The retention and authority checks run while the slot's guards still match the borrowed
      // generation; retiring the guard token afterwards makes every later access through the
      // returned batch's references fail, and only the owner-side close paths may touch the
      // chunk.
      boolean oversize = dataRegionBytes(slot.chunk.liveVectors()) > ceilingBytes;
      // Design D10: cross-thread retains increment the generation's authority, and a slot with
      // outstanding foreign authority - a publication retain, a consumer lease, or a slice the
      // borrower never closed - must not be reacquired. Declared publications discard explicitly;
      // this check discards undeclared ones instead of silently reusing aliased storage.
      boolean foreignAuthority = hasForeignAuthority(slot.chunk.liveVectors());
      slot.guard.retire();
      if (closed) {
        closeSlotQuietly(slot);
        return;
      }
      if (published || oversize || foreignAuthority) {
        discardSlot(slot);
        return;
      }
      idle.addLast(slot);
    }
  }

  private static boolean hasForeignAuthority(List<ValueVector> vectors) {
    for (ValueVector vector : vectors) {
      if (vector.hasExtraAuthority()) {
        return true;
      }
    }
    return false;
  }

  private void discardSlot(Slot slot) {
    slots.remove(slot);
    idle.remove(slot);
    slot.chunk.close();
    slot.scope.close();
    metrics.recordPoolDiscard();
  }

  private void closeSlot(Slot slot) {
    slot.chunk.close();
    slot.scope.close();
  }

  private void closeSlotQuietly(Slot slot) {
    try {
      closeSlot(slot);
    } catch (RuntimeException ignored) {
      // The pool already reported its leak diagnostics at close.
    }
  }

  private void fixShape(List<VectorLayout> requested) {
    if (shape == null) {
      shape = requested;
      long maxRowBytes = 1;
      for (VectorLayout layout : requested) {
        maxRowBytes = Math.max(maxRowBytes, rowBytes(layout));
      }
      ceilingBytes =
          explicitCeilingBytes > 0
              ? explicitCeilingBytes
              : MemorySizes.checkedMultiply(
                  MemorySizes.checkedMultiply(DEFAULT_RETENTION_FACTOR, chunkCapacity),
                  maxRowBytes);
      return;
    }
    if (!shape.equals(requested)) {
      throw new IllegalStateException(
          "pool '" + name + "' is fixed to shape " + shape + ", got " + requested);
    }
  }

  private List<VectorLayout> copyAndValidate(List<VectorLayout> layouts) {
    if (layouts == null) {
      throw new IllegalArgumentException("layouts");
    }
    List<VectorLayout> requested = new ArrayList<>(layouts.size());
    for (VectorLayout layout : layouts) {
      if (layout == null) {
        throw new IllegalArgumentException("layout");
      }
      if (!layout.isSupported()) {
        NestedVectors.reject(layout.unsupportedKind());
      }
      requested.add(layout);
    }
    return List.copyOf(requested);
  }

  /**
   * The sum of the primary data-region bytes of the slot's vectors: the only region that grows
   * under reuse (the UTF-8 data cursor). Offsets, validity, selection metadata, and internal-ID
   * components are fixed by the shape and capacity.
   */
  private static long dataRegionBytes(List<ValueVector> vectors) {
    long total = 0;
    for (ValueVector vector : vectors) {
      // A retired shell (its result set already closed it) retains no measurable data region;
      // nested vectors count every descendant's data and offset regions.
      total = MemorySizes.checkedAdd(total, vector.retainedDataBytes());
    }
    return total;
  }

  private static long rowBytes(VectorLayout layout) {
    return switch (layout.form()) {
      case FIXED_WIDTH -> layout.byteWidth();
      case BOOLEAN, UTF8 -> 1L;
      case INTERNAL_ID -> 16L;
      // One list offset per row plus about one child row per parent row.
      case LIST -> MemorySizes.checkedAdd(4L, rowBytes(layout.child(0)));
      case FIXED_LIST -> MemorySizes.checkedMultiply(layout.listSize(), rowBytes(layout.child(0)));
      case STRUCT -> {
        long total = 0;
        for (VectorLayout child : layout.children()) {
          total = MemorySizes.checkedAdd(total, rowBytes(child));
        }
        yield Math.max(1L, total);
      }
      case DENSE_UNION -> {
        long widest = 0;
        for (VectorLayout member : layout.children()) {
          widest = Math.max(widest, rowBytes(member));
        }
        yield MemorySizes.checkedAdd(5L, widest);
      }
      case UNSUPPORTED -> throw new AssertionError("unsupported layouts are rejected earlier");
    };
  }

  private long slotAllocationBytes(List<VectorLayout> layouts) {
    long total = 0;
    for (VectorLayout layout : layouts) {
      total =
          MemorySizes.checkedAdd(
              total, ValueVector.treeAllocationBytes(layout, chunkCapacity, chunkCapacity));
    }
    return total;
  }

  private static List<Long> generations(List<Slot> slots) {
    List<Long> generations = new ArrayList<>(slots.size());
    for (Slot slot : slots) {
      generations.add(slot.generation);
    }
    return generations;
  }

  private void ensureOpen() {
    if (closed) {
      throw new IllegalStateException("chunk pool '" + name + "' is closed");
    }
  }

  private static RuntimeException attach(RuntimeException primary, Throwable next) {
    if (primary == null) {
      return next instanceof RuntimeException runtime ? runtime : new IllegalStateException(next);
    }
    primary.addSuppressed(next);
    return primary;
  }
}
