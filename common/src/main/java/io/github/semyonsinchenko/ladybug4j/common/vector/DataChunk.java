package io.github.semyonsinchenko.ladybug4j.common.vector;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import java.util.ArrayList;
import java.util.List;

/**
 * The one-batch container of the single runtime hierarchy: a {@code DataChunk} is one closeable
 * batch over a single row/factorization domain, with fixed capacity, ordered positional {@link
 * ValueVector} slots, and the one exact shared {@link DataChunkState} every inserted vector
 * references. It validates inserts, publishes only fully filled slots, and resets to a clean output
 * state for reuse.
 *
 * <p>Native counterpart: {@code src/include/common/data_chunk/data_chunk.h}. A chunk groups value
 * vectors, the row count, the shared selection, and the flat/unflat and packed-slice state of its
 * domain; it is the row and factorization domain that physical operators exchange. The chunk owns
 * its state and the vectors inserted into it, while the buffers those vectors lease stay owned by
 * the {@link MemoryScope} given at creation: {@link #close()} closes the vectors' leases and the
 * state's own reusable scratch selection exactly once, never a caller-installed selection, and the
 * scope releases the bytes.
 *
 * <p>Lifetime: one batch ({@code BATCH_LOCAL}); {@link #reset(int)} restores the reusable output
 * state, and the {@code generation} guard lets the reuse stage reject stale access.
 */
public final class DataChunk implements AutoCloseable {

  private final int capacity;
  private final DataChunkState state;
  private final List<ValueVector> vectors;
  private long generation;
  private boolean closed;
  private PoolGuard poolGuard;

  private DataChunk(int capacity, DataChunkState state, long generation) {
    this(capacity, state, generation, new ArrayList<>());
  }

  /** A chunk that takes {@code vectors}, a mutable list no one else keeps, as its own. */
  private DataChunk(
      int capacity, DataChunkState state, long generation, ArrayList<ValueVector> vectors) {
    this.capacity = capacity;
    this.state = state;
    this.generation = generation;
    this.vectors = vectors;
  }

  /**
   * The per-borrow shell the pool hands out at each acquisition: a new chunk object over the slot's
   * shared state and freshly wrapped vector shells, carrying the borrow's immutable expected
   * generation. References saved from an earlier borrow hold the earlier shells and fail every
   * accessor against the advanced guard. The chunk takes {@code borrowVectors} as its own list, so
   * a borrow copies no list; the caller must not keep it.
   */
  static DataChunk freshBorrowShell(
      int capacity,
      DataChunkState state,
      ArrayList<ValueVector> borrowVectors,
      PoolGuard guard,
      long generation) {
    DataChunk chunk = new DataChunk(capacity, state, generation, borrowVectors);
    chunk.poolGuard = guard;
    return chunk;
  }

  /**
   * Creates a chunk with its own {@link DataChunkState} sharing one {@code ALL(0, capacity)}
   * selection, at generation 1.
   */
  public static DataChunk create(int capacity, MemoryGovernor governor, MemoryScope scope) {
    return new DataChunk(capacity, DataChunkState.create(capacity, governor, scope), 1L);
  }

  /**
   * Inserts {@code vector} at the ordered {@code slot}. The vector must match the chunk capacity,
   * reference this chunk's exact state instance (vectors are built with {@code
   * ValueVector.allocate(layout, capacity, chunk.state(), governor, scope)}), and no slot may be
   * filled twice or hold the same vector instance twice.
   *
   * @throws IllegalStateException if the chunk has closed
   * @throws IllegalArgumentException for any violated insert invariant
   */
  public void setVector(int slot, ValueVector vector) {
    ensureOpen();
    if (slot < 0) {
      throw new IllegalArgumentException("negative slot " + slot);
    }
    if (vector == null) {
      throw new IllegalArgumentException("vector");
    }
    if (vector.capacity() != capacity) {
      throw new IllegalArgumentException(
          "vector capacity "
              + vector.capacity()
              + " does not match the chunk capacity "
              + capacity);
    }
    if (vector.state() != state) {
      throw new IllegalArgumentException("vector does not share this chunk's DataChunkState");
    }
    while (vectors.size() <= slot) {
      vectors.add(null);
    }
    if (vectors.get(slot) != null) {
      throw new IllegalArgumentException("slot " + slot + " is already filled");
    }
    if (vectors.contains(vector)) {
      throw new IllegalArgumentException("the same vector instance is already inserted");
    }
    vectors.set(slot, vector);
  }

  /**
   * The vector at {@code slot}, or {@code null} when the slot was never filled.
   *
   * @throws IndexOutOfBoundsException if {@code slot} is outside the inserted slot range
   */
  public ValueVector vector(int slot) {
    if (slot < 0 || slot >= vectors.size()) {
      throw new IndexOutOfBoundsException("slot " + slot + " outside [0, " + vectors.size() + ")");
    }
    return vectors.get(slot);
  }

  /** The highest filled slot plus one; zero for a chunk without vectors. */
  public int vectorSlots() {
    return vectors.size();
  }

  /**
   * The ordered vectors, including {@code null} entries for unfilled interior slots. The returned
   * list is an unmodifiable copy; {@code List.copyOf} is unusable here because it rejects null
   * elements.
   */
  public List<ValueVector> vectors() {
    return java.util.Collections.unmodifiableList(new ArrayList<>(vectors));
  }

  /** The live slot list without a copy; package-private for the pool's per-borrow paths. */
  List<ValueVector> liveVectors() {
    return vectors;
  }

  /** The number of filled slots. */
  public int filledSlots() {
    int filled = 0;
    for (ValueVector vector : vectors) {
      if (vector != null) {
        filled++;
      }
    }
    return filled;
  }

  /** The shared factorization-domain state; the exact instance every inserted vector carries. */
  public DataChunkState state() {
    return state;
  }

  /**
   * Sets the row-domain count of the shared state; see {@link DataChunkState#setCount}. Batch state
   * is mutable only through the chunk, so a state reference saved from an earlier pool borrow
   * cannot reach these mutators.
   */
  public void setCount(int count) {
    ensureOpen();
    state.setCount(count);
  }

  /**
   * Replaces the shared selection of the shared state; see {@link DataChunkState#setSelection}.
   * Installed selections stay the caller's responsibility and are never closed by the chunk.
   */
  public void setSelection(SelectionVector selection) {
    ensureOpen();
    state.setSelection(selection);
  }

  /**
   * The shared state's reusable {@link SelectionWriter}, for refining this chunk's selection in
   * place.
   *
   * @throws IllegalStateException if the chunk has closed or its pool borrow was returned
   */
  public SelectionWriter selectionWriter() {
    ensureOpen();
    return state.selectionWriter();
  }

  /**
   * The shared state's reusable {@link PackedSliceWriter}, for publishing packed parent/child
   * slices without per-batch native allocation.
   *
   * @throws IllegalStateException if the chunk has closed or its pool borrow was returned
   */
  public PackedSliceWriter packedSliceWriter() {
    ensureOpen();
    return state.packedSliceWriter();
  }

  /**
   * Installs the chunk's own {@code ALL(start, rowCount)} selection and the row count without
   * touching vector data or allocating: serves one contiguous range of rows already in the chunk's
   * vectors, such as one bound node's children inside a decoded relationship batch.
   *
   * @throws IllegalArgumentException if {@code [start, start + rowCount)} is outside the capacity
   */
  public void selectRange(int start, int rowCount) {
    ensureOpen();
    state.selectRange(start, rowCount);
  }

  /**
   * Selects every row of {@code [0, rowCount)} with the state-owned {@code ALL} selection and sets
   * the row count, without resetting vectors; a producer's per-batch dense declaration.
   *
   * @throws IllegalArgumentException if {@code rowCount} is outside {@code [0, capacity]}
   */
  public void selectAll(int rowCount) {
    ensureOpen();
    state.selectAll(rowCount);
  }

  /**
   * Sets the flat/unflat domain state of the shared state; see {@link
   * DataChunkState#setDomainState}.
   */
  public void setDomainState(DataChunkState.DomainState domainState) {
    ensureOpen();
    state.setDomainState(domainState);
  }

  /**
   * Installs the flat single-value state on the shared state; see {@link
   * DataChunkState#setFlatSingleValue}.
   */
  public void setFlatSingleValue(int position) {
    ensureOpen();
    state.setFlatSingleValue(position);
  }

  /** Restores the unflat domain state of the shared state; see {@link DataChunkState#setUnflat}. */
  public void setUnflat() {
    ensureOpen();
    state.setUnflat();
  }

  /**
   * Installs the content of packed parent/child slices on the shared state, copying them into the
   * state's reusable buffers and closing the given descriptor; see {@link
   * DataChunkState#setPackedSlices}. Producers use {@link #packedSliceWriter()} instead.
   */
  public void setPackedSlices(PackedChildSlices packedSlices) {
    ensureOpen();
    state.setPackedSlices(packedSlices);
  }

  /** The checked capacity of the batch domain. */
  public int capacity() {
    return capacity;
  }

  /** The current row-domain count of the shared state. */
  public int rowCount() {
    return state.count();
  }

  /** The acquisition generation; starts at 1 and guards pooled reuse later. */
  public long generation() {
    return generation;
  }

  /** Package-private generation guard for the reuse stage; every acquisition bumps it. */
  void setGeneration(long generation) {
    if (generation < 1) {
      throw new IllegalArgumentException("generation must be positive: " + generation);
    }
    this.generation = generation;
  }

  /**
   * Validates the publication invariants: every slot from 0 through {@link #vectorSlots()} minus
   * one must be filled, and the shared state must satisfy its publication invariants (selection
   * count, flatness, packed slices).
   *
   * @throws IllegalStateException for a missing position or a state invariant violation
   */
  public void validateForPublication() {
    for (int slot = 0; slot < vectors.size(); slot++) {
      if (vectors.get(slot) == null) {
        throw new IllegalStateException("slot " + slot + " is missing before publication");
      }
    }
    state.validateForPublication();
  }

  /**
   * Restores the reusable output state for a fresh batch of {@code rowCount} rows: the shared
   * selection returns to {@code ALL(0, rowCount)}, the row-domain count to {@code rowCount}, the
   * domain to the default unflat state, and the packed slices are cleared. Every filled vector is
   * reset for reuse: nullable validity becomes all-valid with publication tails cleared, base and
   * count return to zero, and UTF-8 cursors restart at offset zero, so no stale bytes, offsets,
   * selections, flatness, or packed slices are observable in the next batch. A single-value flat
   * batch is re-declared by its producer.
   *
   * @throws IllegalStateException if the chunk has closed
   * @throws IllegalArgumentException if {@code rowCount} is outside {@code [0, capacity]}
   */
  public void reset(int rowCount) {
    ensureOpen();
    if (rowCount < 0 || rowCount > capacity) {
      throw new IllegalArgumentException(
          "row count " + rowCount + " outside the batch capacity [0, " + capacity + "]");
    }
    state.resetForBatch(rowCount);
    for (int slot = 0; slot < vectors.size(); slot++) {
      ValueVector vector = vectors.get(slot);
      if (vector == null) {
        continue;
      }
      // Validity bits [0, rowCount) become valid and every bit above is zero, so the publication
      // tail above the exposed rows is clean; the cost follows rowCount and the bits written since
      // the last reset, not the capacity. A producer that later widens the window past rowCount
      // must write those validity bits (VectorView.fillAllValid, for example); otherwise
      // publication reports possible nulls. Struct and fixed-list children reset at the same rows.
      vector.resetForBatch(rowCount);
      // The batch declares the vector's logical window for the next batch, so publication exposes
      // exactly the declared rows without a per-producer declaration step.
      vector.setBaseAndCount(0, rowCount);
    }
  }

  /**
   * Closes each filled vector once in reverse insertion order, then the batch state (its reusable
   * scratch selection and any packed-slice buffer), exactly once. The buffers stay owned by the
   * creation scope, which releases them independently. A selection installed through {@link
   * DataChunkState#setSelection(SelectionVector)} stays the caller's responsibility and is never
   * closed here.
   */
  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    for (int slot = vectors.size() - 1; slot >= 0; slot--) {
      ValueVector vector = vectors.get(slot);
      if (vector != null) {
        vector.close();
      }
    }
    state.close();
  }

  /** Whether {@link #close()} has won; closed chunks reject every access. */
  public boolean isClosed() {
    return closed;
  }

  private void ensureOpen() {
    if (closed) {
      throw new IllegalStateException("data chunk is closed");
    }
    if (poolGuard != null && poolGuard.generation() != generation) {
      throw new IllegalStateException(
          "data chunk belongs to pool generation "
              + generation
              + " but the slot is at generation "
              + poolGuard.generation()
              + "; the pooled batch was returned or the slot was reacquired");
    }
  }

  /** Package-private pool wiring: the slot's shared acquisition guard. */
  void attachPoolGuard(PoolGuard guard) {
    this.poolGuard = guard;
  }
}
