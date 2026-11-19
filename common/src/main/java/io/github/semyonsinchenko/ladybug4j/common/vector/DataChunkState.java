package io.github.semyonsinchenko.ladybug4j.common.vector;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.SegmentLifetimeMode;
import java.lang.foreign.MemorySegment;

/**
 * The shared factorization-domain state of one {@code DataChunk} batch: capacity, row-domain count,
 * the shared selection, the flat/unflat state, and the optional packed parent/child slices. Every
 * vector inserted into a chunk must reference the chunk's exact state object.
 *
 * <p>Selection ownership has one rule: the state owns exactly two reusable scratch selections, and
 * every other selection installed through {@link #setSelection(SelectionVector)} stays the caller's
 * responsibility - the state never closes it. The active scratch is the initial empty {@code ALL}
 * domain, morphed to an {@code INDEXED} single value by {@link #setFlatSingleValue(int)} and back
 * by {@link #resetForBatch(int)}; the spare scratch receives what the state's {@link
 * SelectionWriter} writes, and the two swap roles when a written selection is published, so the
 * selection being refined stays readable until then. {@link #close()} releases both scratches and
 * any packed-slice buffer.
 *
 * <p>Flat/unflat transitions are stored eagerly and validated completely at {@link
 * #validateForPublication()}: a populated flat state selects exactly one position with a count of
 * zero or one, an unflat state's count must equal its selected position count, and every installed
 * selection's domain must fit the batch capacity (checked eagerly at {@link
 * #setSelection(SelectionVector)}). Invalid combinations therefore cannot publish.
 *
 * <p>Stable-shape reuse performs no native allocation: {@link #resetForBatch(int)} parks the
 * scratches' metadata buffers instead of releasing them, so alternating batches over one pool slot
 * reuse the same selection storage, and the writer reuses the spare buffer once it has grown to the
 * batch capacity.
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
  private SelectionVector scratch;
  private SelectionVector spare;
  private final SelectionWriter writer;
  private SelectionVector selection;
  private int count;
  private DomainState domainState;
  private PackedChildSlices packedSlices;
  private PackedChildSlices reusablePacked;
  private final PackedSliceWriter packedWriter;
  private boolean closed;
  private PoolGuard poolGuard;

  private DataChunkState(
      int capacity,
      SelectionVector scratch,
      SelectionVector spare,
      MemoryGovernor governor,
      MemoryScope scope) {
    this.capacity = capacity;
    this.scratch = scratch;
    this.spare = spare;
    this.writer =
        new SelectionWriter(
            this, governor.segmentLifetimeMode() == SegmentLifetimeMode.CHECKED_LEASE);
    this.packedWriter = new PackedSliceWriter(this);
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
        capacity,
        SelectionVector.reusable(0, capacity, governor, scope),
        SelectionVector.reusable(0, capacity, governor, scope),
        governor,
        scope);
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

  /**
   * The state's reusable selection writer; the owning {@link DataChunk} hands it out after checking
   * the pool generation.
   */
  SelectionWriter selectionWriter() {
    ensureAcquired();
    return writer;
  }

  /**
   * The spare scratch buffer for the writer, sized once for {@code capacity} int32 positions or
   * whole bitmask words, whichever is larger. The installed selection is never the spare.
   */
  MemorySegment spareScratchBuffer() {
    ensureAcquired();
    long bytes = Math.max((long) capacity << 2, SelectionVector.bitmaskStorageBytes(capacity));
    return spare.scratchBuffer(bytes);
  }

  /**
   * Installs the spare scratch, which the writer has validated, as the shared selection and makes
   * the previous active scratch the new spare. An unflat state's count becomes the selected count.
   */
  void installWrittenSelection(SelectionForm form, long selectedCount, int rowDomain) {
    ensureAcquired();
    spare.installWritten(form, selectedCount, rowDomain);
    SelectionVector published = spare;
    spare = scratch;
    scratch = published;
    selection = published;
    if (domainState == DomainState.UNFLAT) {
      count = (int) selectedCount;
    }
  }

  /**
   * Installs the state-owned {@code ALL(0, rowCount)} selection and the row count without touching
   * vectors, packed slices, or flatness; the per-batch alternative to installing a new {@code ALL}
   * selection object.
   */
  void selectRange(int start, int rowCount) {
    ensureAcquired();
    scratch.declareRange(start, rowCount);
    this.selection = scratch;
    this.count = rowCount;
  }

  void selectAll(int rowCount) {
    ensureAcquired();
    if (rowCount < 0 || rowCount > capacity) {
      throw new IllegalArgumentException(
          "row count " + rowCount + " outside the batch capacity [0, " + capacity + "]");
    }
    scratch.declareRowCount(rowCount);
    this.selection = scratch;
    this.count = rowCount;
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
   * Installs the content of validated packed parent/child slices: copies {@code packedSlices} into
   * the state's reusable packed buffers and closes it, so the state never accumulates descriptors.
   * {@link #packedSlices()} then reports the state's own descriptor.
   *
   * @throws IllegalArgumentException if {@code packedSlices} is {@code null}
   */
  void setPackedSlices(PackedChildSlices packedSlices) {
    ensureAcquired();
    if (packedSlices == null) {
      throw new IllegalArgumentException("packedSlices; batch reset clears packed slices");
    }
    if (packedSlices == reusablePacked) {
      // The state's own descriptor may hold a previous batch's stale content; producers publish
      // through the packed-slice writer, which validates what it installs.
      throw new IllegalArgumentException(
          "cannot reinstall the state's own packed descriptor; publish through packedSliceWriter");
    }
    try {
      int parents = packedSlices.parentCount();
      packedWriter.begin(parents, packedSlices.parentDomain());
      for (int i = 0; i < parents; i++) {
        packedWriter.setParentPosition(i, packedSlices.parentPosition(i));
      }
      for (int i = 0; i <= parents; i++) {
        packedWriter.setPrefixOffset(
            i, packedSlices.prefixOffsets().getAtIndex(NativeLayouts.LE_LONG, i));
      }
      packedWriter.publish(packedSlices.childCount());
    } finally {
      packedSlices.close();
    }
  }

  /** The state's reusable packed-slice writer; handed out through the owning chunk. */
  PackedSliceWriter packedSliceWriter() {
    ensureAcquired();
    return packedWriter;
  }

  /**
   * Writer support: uninstalls the current packed slices and returns the reusable descriptor with
   * room for {@code parents} served parents, creating or growing its buffers on demand.
   */
  PackedChildSlices packedSlicesForWriting(int parents) {
    ensureAcquired();
    packedSlices = null;
    if (reusablePacked == null) {
      reusablePacked = PackedChildSlices.reusable(governor, scope);
    }
    reusablePacked.ensureCapacity(parents);
    return reusablePacked;
  }

  /** Writer support: installs the validated reusable descriptor. */
  void installPackedSlices(PackedChildSlices written) {
    ensureAcquired();
    packedSlices = written;
  }

  /**
   * Restores the empty unflat batch state the chunk's {@code reset(rowCount)} declares: the
   * state-owned scratch selection returns to {@code ALL(0, rowCount)} (its metadata buffer, if any,
   * is parked for reuse), the row-domain count becomes {@code rowCount}, the packed slices are
   * uninstalled (their buffers are kept for the next batch), and caller-installed selections are
   * dropped without being closed.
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
    this.packedSlices = null;
  }

  /** Clears the packed slices; package-private batch-reset path. Buffers are kept. */
  void clearPackedSlices() {
    ensureAcquired();
    packedSlices = null;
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
    spare.close();
  }

  private void closePackedSlices() {
    packedSlices = null;
    if (reusablePacked != null) {
      reusablePacked.close();
      reusablePacked = null;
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

  /**
   * The governor the owning chunk allocates growth under; used by the chunk stage, and by vector
   * installation, which allocates a chunk's vectors under the chunk's own governor (change 135.9).
   */
  public MemoryGovernor governor() {
    return governor;
  }

  /** The scope responsible for the owning chunk's buffers; used by the chunk stage. */
  public MemoryScope scope() {
    return scope;
  }
}
