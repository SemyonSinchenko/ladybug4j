package io.github.semyonsinchenko.ladybug4j.common.vector;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;

/**
 * The shared factorization-domain state of one {@code DataChunk} batch: capacity, row-domain count,
 * the shared selection, the flat/unflat state, and the optional packed parent/child slices. Every
 * vector inserted into a chunk must reference the chunk's exact state object.
 *
 * <p>Selection ownership has one rule: the state owns exactly one reusable scratch selection (the
 * initial empty {@code ALL} domain, later morphed to an {@code INDEXED} single value by {@link
 * #setFlatSingleValue(int)} and back by {@link #resetForBatch(int)}), and every other selection
 * installed through {@link #setSelection(SelectionVector)} stays the caller's responsibility - the
 * state never closes it. {@link #close()} releases only the scratch and any packed-slice buffer.
 *
 * <p>Flat/unflat transitions are stored eagerly and validated completely at {@link
 * #validateForPublication()}: a populated flat state selects exactly one position with a count of
 * zero or one, an unflat state's count must equal its selected position count, and every installed
 * selection's domain must fit the batch capacity (checked eagerly at {@link
 * #setSelection(SelectionVector)}). Invalid combinations therefore cannot publish.
 *
 * <p>Stable-shape reuse performs no native allocation: {@link #resetForBatch(int)} parks the
 * scratch's metadata buffer instead of releasing it, so alternating batches over one pool slot
 * reuse the same selection storage.
 *
 * <p>Lifetime: state exists for one batch ({@code BATCH_LOCAL}); close happens through the owning
 * chunk. Selections supplied through {@link #setSelection(SelectionVector)} stay the caller's
 * responsibility.
 *
 * <p>Batch-state mutation is package-private on purpose: the owning {@link DataChunk} exposes the
 * public mutators and validates the pool generation on every call, so a state reference saved from
 * an earlier pool borrow cannot mutate the live batch. Reads stay public and report the live shared
 * state.
 */
public final class DataChunkState {

  /** Whether the chunk domain is flat (one value) or unflat (a selected row domain). */
  public enum DomainState {
    FLAT,
    UNFLAT
  }

  private final int capacity;
  private final MemoryGovernor governor;
  private final MemoryScope scope;
  private final SelectionVector scratch;
  private SelectionVector selection;
  private int count;
  private DomainState domainState;
  private PackedChildSlices packedSlices;
  private boolean closed;
  private PoolGuard poolGuard;

  private DataChunkState(
      int capacity, SelectionVector scratch, MemoryGovernor governor, MemoryScope scope) {
    this.capacity = capacity;
    this.scratch = scratch;
    this.selection = scratch;
    this.governor = governor;
    this.scope = scope;
    this.domainState = DomainState.UNFLAT;
  }

  /**
   * Creates a batch state owning one reusable empty {@code ALL(0, 0)} scratch selection over the
   * declared capacity, in the default unflat state: nothing is published until the producer
   * declares a row domain, matching the pinned native freshly-constructed state.
   */
  public static DataChunkState create(int capacity, MemoryGovernor governor, MemoryScope scope) {
    VectorLayout.checkCapacity(capacity);
    if (governor == null) {
      throw new IllegalArgumentException("governor");
    }
    if (scope == null) {
      throw new IllegalArgumentException("scope");
    }
    return new DataChunkState(
        capacity, SelectionVector.reusable(0, capacity, governor, scope), governor, scope);
  }

  /** The checked capacity of the batch domain. */
  public int capacity() {
    return capacity;
  }

  /** The current row-domain count within {@code [0, capacity]}. */
  public int count() {
    ensureAcquired();
    return count;
  }

  /** Sets the row-domain count; rejected at publication unless it matches the selection. */
  void setCount(int count) {
    ensureAcquired();
    if (count < 0 || count > capacity) {
      throw new IllegalArgumentException(
          "count " + count + " outside the batch capacity [0, " + capacity + "]");
    }
    this.count = count;
  }

  /** The shared selection of the batch domain; mutable through the selection API. */
  public SelectionVector selection() {
    ensureAcquired();
    return selection;
  }

  /**
   * Replaces the shared selection. The selection must fit the batch capacity and must be open;
   * installed selections stay the caller's responsibility and are never closed by this state or its
   * chunk. The state-owned scratch is parked (not closed) and becomes the shared selection again at
   * {@link #setFlatSingleValue(int)} or {@link #resetForBatch(int)}.
   *
   * @throws IllegalStateException if the selection has closed
   * @throws IllegalArgumentException if the selection's domain exceeds the batch capacity
   */
  void setSelection(SelectionVector selection) {
    ensureAcquired();
    if (selection == null) {
      throw new IllegalArgumentException("selection");
    }
    if (selection.isClosed()) {
      throw new IllegalStateException("cannot install a closed selection");
    }
    if (selection.domainCount() > capacity) {
      throw new IllegalArgumentException(
          "selection domain "
              + selection.domainCount()
              + " exceeds the batch capacity "
              + capacity);
    }
    if (selection == this.selection) {
      return;
    }
    this.selection = selection;
  }

  /** The current flat/unflat domain state. */
  public DomainState domainState() {
    ensureAcquired();
    return domainState;
  }

  /** Sets the flat/unflat domain state; the flat invariant is checked at publication. */
  void setDomainState(DomainState domainState) {
    ensureAcquired();
    if (domainState == null) {
      throw new IllegalArgumentException("domainState");
    }
    this.domainState = domainState;
  }

  /**
   * Installs the flat single-value state: the domain becomes {@link DomainState#FLAT} and the
   * state's reusable scratch selection becomes an {@code INDEXED([position])} selection over the
   * batch capacity. The scratch allocates its four-byte metadata buffer once and reuses it on every
   * later call, so stable-shape flat batches perform no native allocation. The row-domain count is
   * unchanged. Selections the caller installed stay the caller's responsibility.
   *
   * @throws IllegalArgumentException if {@code position} is outside {@code [0, capacity)}
   */
  void setFlatSingleValue(int position) {
    ensureAcquired();
    if (position < 0 || position >= capacity) {
      throw new IllegalArgumentException(
          "flat single-value position " + position + " outside [0, " + capacity + ")");
    }
    scratch.installSinglePosition(position);
    this.selection = scratch;
    this.domainState = DomainState.FLAT;
  }

  /** Restores the unflat domain state and keeps the current selection. */
  void setUnflat() {
    ensureAcquired();
    this.domainState = DomainState.UNFLAT;
  }

  /** The packed parent/child slices of this batch, or {@code null} when none are installed. */
  public PackedChildSlices packedSlices() {
    ensureAcquired();
    return packedSlices;
  }

  /**
   * Installs validated packed parent/child slices; the state takes ownership of the descriptor's
   * off-heap prefix buffer and closes it at {@link #resetForBatch(int)}, {@link #close()}, or when
   * a later installation replaces it. Installing twice without a reset therefore never leaks the
   * earlier descriptor.
   *
   * @throws IllegalArgumentException if {@code packedSlices} is {@code null}
   */
  void setPackedSlices(PackedChildSlices packedSlices) {
    ensureAcquired();
    if (packedSlices == null) {
      throw new IllegalArgumentException("packedSlices; batch reset clears packed slices");
    }
    closePackedSlices();
    this.packedSlices = packedSlices;
  }

  /**
   * Restores the empty unflat batch state the chunk's {@code reset(rowCount)} declares: the
   * state-owned scratch selection returns to {@code ALL(0, rowCount)} (its metadata buffer, if any,
   * is parked for reuse), the row-domain count becomes {@code rowCount}, the packed-slice buffer
   * closes, and caller-installed selections are dropped without being closed.
   */
  void resetForBatch(int rowCount) {
    ensureAcquired();
    if (rowCount < 0 || rowCount > capacity) {
      throw new IllegalArgumentException(
          "row count " + rowCount + " outside the batch capacity [0, " + capacity + "]");
    }
    // Declare first: declareRowCount validates against the scratch's domain and can reject (a
    // caller shrank it through the public reset), and no partial state may be published on that
    // path - the shared selection, count, flatness, and packed slices all move together below.
    scratch.declareRowCount(rowCount);
    this.selection = scratch;
    this.count = rowCount;
    this.domainState = DomainState.UNFLAT;
    closePackedSlices();
  }

  /** Clears the packed slices; package-private batch-reset path. */
  void clearPackedSlices() {
    ensureAcquired();
    closePackedSlices();
  }

  /**
   * Validates the publication invariants: a flat state selects exactly one position with a count of
   * zero or one, an unflat state's count equals its selected position count, and installed packed
   * slices are internally consistent and carry exactly {@code count} children. The packed
   * descriptor is independent of the live selection: native serving order need not follow the bound
   * selection's position order.
   *
   * @throws IllegalStateException if any batch invariant is violated
   */
  public void validateForPublication() {
    ensureAcquired();
    long selected = selection.selectedCount();
    if (domainState == DomainState.FLAT) {
      if (selected != 1 || count > 1) {
        throw new IllegalStateException(
            "flat state must select exactly one position with a count of zero or one: selected "
                + selected
                + ", count "
                + count);
      }
    } else if (count != selected) {
      throw new IllegalStateException(
          "unflat row count "
              + count
              + " does not match the selection's "
              + selected
              + " selected positions");
    }
    if (packedSlices != null) {
      packedSlices.validateConsistency(count);
    }
  }

  /**
   * Closes the state-owned scratch selection and any installed packed-slice buffer, exactly once.
   * Selections installed through {@link #setSelection(SelectionVector)} stay the caller's
   * responsibility and are never closed here.
   */
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    closePackedSlices();
    scratch.close();
  }

  private void closePackedSlices() {
    if (packedSlices != null) {
      packedSlices.close();
      packedSlices = null;
    }
  }

  private void ensureAcquired() {
    if (closed) {
      throw new IllegalStateException("data chunk state is closed");
    }
    // The state is one shared object per slot (it owns the reusable scratch), so it checks the
    // active flag rather than a per-borrow generation; see PoolGuard.
    if (poolGuard != null && !poolGuard.isActive()) {
      throw new IllegalStateException(
          "data chunk state is not currently acquired from its pool; the pooled batch was"
              + " returned");
    }
  }

  /** Package-private pool wiring: the slot's shared acquisition guard. */
  void attachPoolGuard(PoolGuard guard) {
    this.poolGuard = guard;
  }

  /** The governor the owning chunk allocates growth under; used by the chunk stage. */
  MemoryGovernor governor() {
    return governor;
  }

  /** The scope responsible for the owning chunk's buffers; used by the chunk stage. */
  MemoryScope scope() {
    return scope;
  }
}
