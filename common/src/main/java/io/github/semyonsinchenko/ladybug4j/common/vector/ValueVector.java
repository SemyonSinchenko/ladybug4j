package io.github.semyonsinchenko.ladybug4j.common.vector;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.memory.BufferLease;
import io.github.semyonsinchenko.ladybug4j.common.memory.CopyReason;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryOwner;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPurpose;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemorySizes;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The column/buffer-view role of the single runtime hierarchy: one concrete closeable metadata
 * shell over layout-specific Arrow-compatible buffers, with no subclass hierarchy. Behavior
 * switches on the physical {@link VectorLayout} form: bit-packed Boolean, fixed-width little-endian
 * values, int32-offset UTF-8, and named internal-ID components; nested and extension layouts are
 * rejected before any allocation.
 *
 * <p>Native counterpart: {@code src/include/common/vector/value_vector.h}. The vector borrows its
 * buffers through retained {@link BufferLease}s; fixed-width paths allocate no object per row, and
 * no {@code FieldVector} is ever created for access. {@link #allocate} registers the owners it
 * creates with the given {@link MemoryScope}, so the scope (or a pool) owns the bytes and {@link
 * #close()} closes only the vector's own leases; {@link #adoptBuffers} takes ownership of
 * caller-allocated buffers and leases them. {@link #slice} retains fresh leases from the same
 * owners and never copies bytes, so a slice can outlive the vector that produced it.
 *
 * <p>Row indexes address the vector's logical window {@code [0, capacity)}; the window starts at
 * the buffer row recorded in {@link #base()}, which slices adjust. All typed access is explicit
 * little-endian and tolerates unaligned slices. UTF-8 appends use the resettable cursor of
 * non-slice vectors anchored at offset zero; growth is geometric under the governor and recorded as
 * a resize, not as a copy.
 *
 * <p>Hot loops take a {@link VectorView} once per batch through {@link #view()} or {@link
 * #openWriteView(int, int)}: the closed, pool-generation, and storage-bound checks run once there,
 * and row access through the view is unchecked primitive access. The per-row getters and setters
 * here keep their full checks on every call and are meant for tests, API boundaries, and
 * diagnostics, not for kernels. The vector tracks a conservative may-have-nulls flag (see {@link
 * VectorView#mayHaveNulls()}) shared with its slices and pool borrow shells.
 *
 * <p>Lifetime: a vector belongs to one {@link DataChunk} batch ({@code BATCH_LOCAL}); its leases
 * close exactly once, underlying buffers at scope or pool close.
 */
public final class ValueVector implements AutoCloseable {

  private final VectorLayout layout;
  private final int capacity;
  private final DataChunkState state;
  private final MemoryGovernor governor;
  private final MemoryMetrics metrics;
  private final MemoryScope scope;
  private final boolean slice;

  // Each buffer is a member of an owner's allocation: the whole allocation of an owner of its own,
  // or a range of a buffer group that allocate() formed where rounding costs nothing. The vector
  // holds one lease per distinct owner.
  private MemoryOwner.Member valueBuffer;
  private final MemoryOwner.Member validityBuffer;
  private final MemoryOwner.Member offsetBuffer;
  private final MemoryOwner.Member tableIdBuffer;
  private final MemoryOwner.Member idOffsetBuffer;

  private BufferLease valueLease;
  private BufferLease validityLease;
  private BufferLease offsetLease;
  private BufferLease tableIdLease;
  private BufferLease idOffsetLease;

  private MemorySegment value;
  private MemorySegment validity;
  private MemorySegment offsets;
  private MemorySegment tableIds;
  private MemorySegment idOffsets;

  private final NullTracking nulls;

  private int base;
  private int count;
  private long utf8Cursor;
  private long utf8ReservedEnd = -1;
  private boolean closed;
  private PoolGuard poolGuard;
  private long poolGeneration;

  private final Object writeTokenLock = new Object();
  private final List<WritableRegion> writeTokens = new ArrayList<>();

  private ValueVector(
      VectorLayout layout,
      int capacity,
      DataChunkState state,
      MemoryGovernor governor,
      MemoryScope scope,
      boolean slice,
      MemoryOwner.Member valueBuffer,
      MemoryOwner.Member validityBuffer,
      MemoryOwner.Member offsetBuffer,
      MemoryOwner.Member tableIdBuffer,
      MemoryOwner.Member idOffsetBuffer,
      NullTracking nulls) {
    this.layout = layout;
    this.capacity = capacity;
    this.state = state;
    this.governor = governor;
    this.metrics = governor.metrics();
    this.scope = scope;
    this.slice = slice;
    this.valueBuffer = valueBuffer;
    this.validityBuffer = validityBuffer;
    this.offsetBuffer = offsetBuffer;
    this.tableIdBuffer = tableIdBuffer;
    this.idOffsetBuffer = idOffsetBuffer;
    this.nulls = nulls;
  }

  /**
   * Allocates the buffers of {@code layout} for {@code capacity} rows under {@code governor} and
   * registers their owners with {@code scope}. Nullable layouts start all-valid with publication
   * tails cleared; UTF-8 vectors start with a zero cursor and an empty data region. Unsupported
   * nested/extension layouts are rejected before any reservation, metric, or registration.
   *
   * @throws IllegalStateException if {@code state.capacity()} differs from {@code capacity}
   */
  public static ValueVector allocate(
      VectorLayout layout,
      int capacity,
      DataChunkState state,
      MemoryGovernor governor,
      MemoryScope scope) {
    rejectUnsupported(layout);
    VectorLayout.checkCapacity(capacity);
    validateState(state, capacity);
    requireRuntime(governor, scope);
    return allocate(layout, capacity, state, governor, scope, null);
  }

  /**
   * Allocates one vector per layout like {@link #allocate}, for vectors that are created, scoped,
   * and released together, such as the output vectors an operator installs into one chunk. The
   * validity bitmaps that per-vector grouping leaves on owners of their own share one buffer group
   * where {@link MemorySizes#groupFits} admits it; value buffers are never shared across vectors.
   * On failure every vector and owner created so far is released before the failure propagates. The
   * vectors are not meant for pools: a shared owner counts every vector's lease as authority.
   */
  public static ValueVector[] allocateAll(
      List<VectorLayout> layouts,
      int capacity,
      DataChunkState state,
      MemoryGovernor governor,
      MemoryScope scope) {
    VectorLayout.checkCapacity(capacity);
    validateState(state, capacity);
    requireRuntime(governor, scope);
    int count = layouts.size();
    long[] validitySizes = new long[count];
    int shared = 0;
    for (int i = 0; i < count; i++) {
      VectorLayout layout = layouts.get(i);
      rejectUnsupported(layout);
      validitySizes[i] = -1;
      if (layout.nullable()
          && !MemorySizes.groupFits(
              append(mainBytes(layout, capacity), validityBytes(layout, capacity)))) {
        validitySizes[i] = validityBytes(layout, capacity);
        shared++;
      }
    }
    List<MemoryOwner> created = new ArrayList<>(1);
    MemoryOwner.Member[] validity = new MemoryOwner.Member[count];
    ValueVector[] vectors = new ValueVector[count];
    try {
      if (shared > 1) {
        long[] sizes = new long[shared];
        for (int i = 0, n = 0; i < count; i++) {
          if (validitySizes[i] >= 0) {
            sizes[n++] = validitySizes[i];
          }
        }
        if (MemorySizes.groupFits(sizes)) {
          MemoryOwner.Member[] members =
              group(sizes, MemoryPurpose.VALIDITY, governor, scope, created);
          for (int i = 0, n = 0; i < count; i++) {
            if (validitySizes[i] >= 0) {
              validity[i] = members[n++];
            }
          }
        }
      }
      for (int i = 0; i < count; i++) {
        vectors[i] = allocate(layouts.get(i), capacity, state, governor, scope, validity[i]);
      }
    } catch (RuntimeException | Error failure) {
      for (ValueVector vector : vectors) {
        if (vector != null) {
          vector.close();
          vector.closeOwners();
        }
      }
      for (int i = created.size() - 1; i >= 0; i--) {
        created.get(i).close();
      }
      throw failure;
    }
    return vectors;
  }

  /**
   * Closes every owner of a vector that never left its allocating call; owner close is idempotent.
   */
  private void closeOwners() {
    for (MemoryOwner.Member member :
        new MemoryOwner.Member[] {
          valueBuffer, validityBuffer, offsetBuffer, tableIdBuffer, idOffsetBuffer
        }) {
      if (member != null) {
        member.owner().close();
      }
    }
  }

  /**
   * The rounded sizes of {@code layout}'s buffers other than validity and UTF-8 data, in the order
   * values, offsets, table IDs, ID offsets as the form has them.
   */
  private static long[] mainBytes(VectorLayout layout, int capacity) {
    return switch (layout.form()) {
      case FIXED_WIDTH, BOOLEAN ->
          new long[] {VectorAllocators.allocationBytes(layout.dataBytes(capacity))};
      case UTF8 -> new long[] {VectorAllocators.allocationBytes(layout.offsetBytes(capacity))};
      case INTERNAL_ID ->
          new long[] {
            VectorAllocators.allocationBytes(layout.tableIdBytes(capacity)),
            VectorAllocators.allocationBytes(layout.idOffsetBytes(capacity))
          };
      case UNSUPPORTED -> throw new AssertionError("unsupported layouts are rejected earlier");
    };
  }

  private static long validityBytes(VectorLayout layout, int capacity) {
    return VectorAllocators.allocationBytes(layout.validityBytes(capacity));
  }

  private static long[] append(long[] sizes, long last) {
    long[] all = Arrays.copyOf(sizes, sizes.length + 1);
    all[sizes.length] = last;
    return all;
  }

  /**
   * Allocates one vector; a non-null {@code sharedValidity} is the vector's validity bitmap, a
   * member of a group the caller already registered in {@code scope}.
   */
  private static ValueVector allocate(
      VectorLayout layout,
      int capacity,
      DataChunkState state,
      MemoryGovernor governor,
      MemoryScope scope,
      MemoryOwner.Member sharedValidity) {
    MemoryOwner.Member valueBuffer = null;
    MemoryOwner.Member validityBuffer = null;
    MemoryOwner.Member offsetBuffer = null;
    MemoryOwner.Member tableIdBuffer = null;
    MemoryOwner.Member idOffsetBuffer = null;
    List<MemoryOwner> created = new ArrayList<>(3);
    // The main buffers in layout order, then validity when nullable; UTF-8 data is separate.
    long validityBytes = layout.nullable() ? validityBytes(layout, capacity) : -1;
    long[] main = mainBytes(layout, capacity);
    MemoryPurpose mainPurpose =
        switch (layout.form()) {
          case FIXED_WIDTH, BOOLEAN -> MemoryPurpose.DATA;
          case UTF8 -> MemoryPurpose.OFFSET;
          case INTERNAL_ID -> MemoryPurpose.TABLE_ID;
          case UNSUPPORTED -> throw new AssertionError("unsupported layouts are rejected earlier");
        };
    try {
      MemoryOwner.Member[] members;
      long[] all = validityBytes >= 0 ? append(main, validityBytes) : main;
      if (all.length > 1 && MemorySizes.groupFits(all)) {
        members = group(all, mainPurpose, governor, scope, created);
      } else {
        MemoryOwner.Member[] mainMembers =
            main.length > 1 && MemorySizes.groupFits(main)
                ? group(main, mainPurpose, governor, scope, created)
                : separate(main, mainPurpose, governor, scope, created);
        members = Arrays.copyOf(mainMembers, all.length);
        if (sharedValidity != null) {
          members[main.length] = sharedValidity;
        } else if (validityBytes >= 0) {
          members[main.length] =
              separate(
                  new long[] {validityBytes}, MemoryPurpose.VALIDITY, governor, scope, created)[0];
        }
      }
      validityBuffer = validityBytes >= 0 ? members[main.length] : null;
      switch (layout.form()) {
        case FIXED_WIDTH, BOOLEAN -> valueBuffer = members[0];
        case UTF8 -> {
          offsetBuffer = members[0];
          MemoryOwner data = newOwner(MemoryPurpose.AUXILIARY, 0, governor, scope);
          created.add(data);
          valueBuffer = whole(data);
        }
        case INTERNAL_ID -> {
          tableIdBuffer = members[0];
          idOffsetBuffer = members[1];
        }
        case UNSUPPORTED -> throw new AssertionError("unsupported layouts are rejected earlier");
      }
    } catch (RuntimeException | Error failure) {
      for (int i = created.size() - 1; i >= 0; i--) {
        created.get(i).close();
      }
      throw failure;
    }
    ValueVector vector =
        new ValueVector(
            layout,
            capacity,
            state,
            governor,
            scope,
            false,
            valueBuffer,
            validityBuffer,
            offsetBuffer,
            tableIdBuffer,
            idOffsetBuffer,
            new NullTracking(false));
    try {
      vector.leaseAndCache();
    } catch (RuntimeException | Error failure) {
      vector.closeLeases();
      for (int i = created.size() - 1; i >= 0; i--) {
        created.get(i).close();
      }
      throw failure;
    }
    vector.zeroFreshBuffers();
    if (layout.nullable()) {
      Validity.fillRange(vector.validity, 0, capacity, true);
      Validity.clearPublicationTail(vector.validity, capacity, vector.validity.byteSize() << 3);
      vector.nulls.allValidEnd = capacity;
    }
    return vector;
  }

  /**
   * Takes ownership of already-allocated {@code buffers} and leases them for this vector.
   * Construction validates every buffer size against the layout once, and UTF-8 offsets for a zero
   * start, monotonicity, and a terminal offset inside the data region; any violation is rejected
   * before the vector is exposed. The pinned buffer order is: fixed-width/Boolean data (or value
   * bitmap) then validity; UTF-8 offsets then data; internal-ID table IDs then ID offsets, then
   * validity when nullable. The owners stay with the caller.
   */
  public static ValueVector adoptBuffers(
      VectorLayout layout,
      int capacity,
      DataChunkState state,
      List<MemoryOwner> buffers,
      MemoryGovernor governor,
      MemoryScope scope) {
    rejectUnsupported(layout);
    VectorLayout.checkCapacity(capacity);
    validateState(state, capacity);
    requireRuntime(governor, scope);
    if (buffers == null) {
      throw new IllegalArgumentException("buffers");
    }
    long[] expected = adoptExpectedSizes(layout, capacity);
    if (buffers.size() != expected.length) {
      throw new IllegalArgumentException(
          layout.form()
              + " layout with capacity "
              + capacity
              + " needs "
              + expected.length
              + " buffer(s), got "
              + buffers.size());
    }
    for (int i = 0; i < expected.length; i++) {
      MemoryOwner buffer = buffers.get(i);
      if (buffer == null) {
        throw new IllegalArgumentException("buffer " + i + " is null");
      }
      boolean dataExtentCheckedSeparately = layout.form() == VectorLayout.Form.UTF8 && i == 1;
      // Owners are Arrow-rounded, so an adopted buffer may exceed the logical size; it must always
      // cover it. The UTF-8 data extent is validated through the offsets instead.
      if (!dataExtentCheckedSeparately && buffer.size() < expected[i]) {
        throw new IllegalArgumentException(
            "buffer "
                + i
                + " size "
                + buffer.size()
                + " does not cover the required "
                + expected[i]
                + " for "
                + layout.form()
                + " capacity "
                + capacity);
      }
    }
    MemoryOwner.Member valueBuffer = null;
    MemoryOwner.Member validityBuffer = null;
    MemoryOwner.Member offsetBuffer = null;
    MemoryOwner.Member tableIdBuffer = null;
    MemoryOwner.Member idOffsetBuffer = null;
    switch (layout.form()) {
      case FIXED_WIDTH, BOOLEAN -> {
        valueBuffer = whole(buffers.get(0));
        validityBuffer = expected.length > 1 ? whole(buffers.get(1)) : null;
      }
      case UTF8 -> {
        offsetBuffer = whole(buffers.get(0));
        valueBuffer = whole(buffers.get(1));
        validityBuffer = expected.length > 2 ? whole(buffers.get(2)) : null;
      }
      case INTERNAL_ID -> {
        tableIdBuffer = whole(buffers.get(0));
        idOffsetBuffer = whole(buffers.get(1));
        validityBuffer = expected.length > 2 ? whole(buffers.get(2)) : null;
      }
      case UNSUPPORTED -> throw new AssertionError("unsupported layouts are rejected earlier");
    }
    ValueVector vector =
        new ValueVector(
            layout,
            capacity,
            state,
            governor,
            scope,
            false,
            valueBuffer,
            validityBuffer,
            offsetBuffer,
            tableIdBuffer,
            idOffsetBuffer,
            // Adopted validity is unknown until proven otherwise.
            new NullTracking(layout.nullable()));
    try {
      vector.leaseAndCache();
    } catch (RuntimeException | Error failure) {
      vector.closeLeases();
      throw failure;
    }
    try {
      vector.validateAdoptedContent();
    } catch (RuntimeException | Error failure) {
      vector.closeLeases();
      throw failure;
    }
    return vector;
  }

  private static long[] adoptExpectedSizes(VectorLayout layout, int capacity) {
    long validityBytes = layout.validityBytes(capacity);
    return switch (layout.form()) {
      case FIXED_WIDTH ->
          layout.nullable()
              ? new long[] {layout.dataBytes(capacity), validityBytes}
              : new long[] {layout.dataBytes(capacity)};
      case BOOLEAN ->
          layout.nullable()
              ? new long[] {layout.dataBytes(capacity), validityBytes}
              : new long[] {layout.dataBytes(capacity)};
      case UTF8 ->
          layout.nullable()
              ? new long[] {layout.offsetBytes(capacity), 0, validityBytes}
              : new long[] {layout.offsetBytes(capacity), 0};
      case INTERNAL_ID ->
          layout.nullable()
              ? new long[] {
                layout.tableIdBytes(capacity), layout.idOffsetBytes(capacity), validityBytes
              }
              : new long[] {layout.tableIdBytes(capacity), layout.idOffsetBytes(capacity)};
      case UNSUPPORTED -> throw new AssertionError("unsupported layouts are rejected earlier");
    };
  }

  private void validateAdoptedContent() {
    if (layout.form() != VectorLayout.Form.UTF8) {
      return;
    }
    long terminal = 0;
    for (int i = 0; i <= capacity; i++) {
      long current = readOffset(i);
      if (i == 0) {
        if (current != 0) {
          throw new IllegalArgumentException("first UTF-8 offset must be zero, got " + current);
        }
      } else if (current < terminal) {
        throw new IllegalArgumentException(
            "UTF-8 offsets must be monotonic at " + i + ": " + terminal + " > " + current);
      }
      terminal = current;
    }
    if (terminal > value.byteSize()) {
      throw new IllegalArgumentException(
          "terminal UTF-8 offset " + terminal + " exceeds the data region " + value.byteSize());
    }
    utf8Cursor = terminal;
  }

  /** The physical layout metadata. */
  public VectorLayout layout() {
    ensureOpen();
    return layout;
  }

  /** The checked capacity of this vector's logical window. */
  public int capacity() {
    ensureOpen();
    return capacity;
  }

  /** The shared batch state this vector participates in. */
  public DataChunkState state() {
    ensureOpen();
    return state;
  }

  /** The informational allocation purpose of this vector's primary data role. */
  public MemoryPurpose dataPurpose() {
    ensureOpen();
    return switch (layout.form()) {
      case FIXED_WIDTH, BOOLEAN -> MemoryPurpose.DATA;
      case UTF8 -> MemoryPurpose.AUXILIARY;
      case INTERNAL_ID -> MemoryPurpose.TABLE_ID;
      case UNSUPPORTED -> throw new AssertionError("unsupported layouts are never constructed");
    };
  }

  /** The logical base row of this vector's window inside the shared buffers. */
  public int base() {
    ensureOpen();
    return base;
  }

  /** The logical row count inside this vector's window. */
  public int count() {
    ensureOpen();
    return count;
  }

  /**
   * Sets the logical base and count; both must stay inside the capacity. Publishing rows whose
   * validity bits were never written valid since the last reset (see {@link
   * VectorView#fillAllValid()}) sets the may-have-nulls flag, so zero bits are never reported as
   * "no nulls".
   */
  public void setBaseAndCount(int base, int count) {
    ensureOpen();
    if (base < 0 || count < 0 || MemorySizes.checkedAdd((long) base, (long) count) > capacity) {
      throw new IndexOutOfBoundsException(
          "logical range [" + base + ", " + (base + count) + ") outside the capacity " + capacity);
    }
    this.base = base;
    this.count = count;
    if (layout.nullable() && count > 0) {
      nulls.publishWindow((long) base + count);
    }
  }

  /**
   * Opens a writable-region token over the full logical window {@code [0, capacity)}; equivalent to
   * {@code openWrite(0, capacity)}.
   *
   * @throws IllegalStateException if the vector has closed or a live token overlaps the range
   */
  public WritableRegion openWrite() {
    return openWrite(0, capacity);
  }

  /**
   * Opens a writable-region token over the declared range {@code [fromRow, toRowExclusive)}. A
   * vector holds at most one live token unless the live tokens are pairwise disjoint: opening an
   * overlapping token is rejected before any state change, and closing a token releases its claim.
   * Writers verify their rows against the returned token with {@link
   * WritableRegion#checkWrite(int)}.
   *
   * @throws IllegalStateException if the vector has closed or a live token overlaps the range
   * @throws IndexOutOfBoundsException if the range is descending or falls outside {@code [0,
   *     capacity]}
   */
  public WritableRegion openWrite(int fromRow, int toRowExclusive) {
    ensureOpen();
    if (fromRow < 0 || toRowExclusive < fromRow || toRowExclusive > capacity) {
      throw new IndexOutOfBoundsException(
          "writable region ["
              + fromRow
              + ", "
              + toRowExclusive
              + ") outside [0, "
              + capacity
              + ")");
    }
    synchronized (writeTokenLock) {
      for (WritableRegion live : writeTokens) {
        if (fromRow < live.toRowExclusive() && live.fromRow() < toRowExclusive) {
          throw new IllegalStateException(
              "writable region ["
                  + fromRow
                  + ", "
                  + toRowExclusive
                  + ") overlaps the live token ["
                  + live.fromRow()
                  + ", "
                  + live.toRowExclusive()
                  + ")");
        }
      }
      WritableRegion region = new WritableRegion(this, fromRow, toRowExclusive);
      writeTokens.add(region);
      return region;
    }
  }

  /** Releases a closed token's claim; called by {@link WritableRegion#close()}. */
  void releaseWriteToken(WritableRegion region) {
    synchronized (writeTokenLock) {
      writeTokens.remove(region);
    }
  }

  /** The data or Boolean value bitmap segment; UTF-8 vectors expose their grown data region. */
  public MemorySegment dataSnapshot() {
    ensureOpen();
    if (layout.form() == VectorLayout.Form.INTERNAL_ID) {
      throw new IllegalStateException(
          "internal-ID vectors have named components, not a data buffer");
    }
    return value;
  }

  /**
   * The raw, writable Arrow-polarity validity segment. Because a caller may write null bits through
   * it, the vector conservatively assumes it may have nulls afterwards; kernels use {@link #view()}
   * instead.
   *
   * @throws IllegalStateException for non-nullable layouts
   */
  public MemorySegment validityData() {
    MemorySegment segment = validitySegment();
    nulls.mayHaveNulls = true;
    return segment;
  }

  /** The validity segment for read-only or tail-clearing internal use; leaves the flag alone. */
  MemorySegment validitySegment() {
    ensureOpen();
    if (!layout.nullable()) {
      throw new IllegalStateException("non-nullable layouts have no validity buffer");
    }
    return validity;
  }

  /**
   * Whether any row may be null; see {@link VectorView#mayHaveNulls()}. {@code false} guarantees
   * every validity bit of the exposed window is one.
   */
  public boolean mayHaveNulls() {
    ensureOpen();
    return nulls.mayHaveNulls;
  }

  /**
   * The validated read view of this batch: rows {@code [0, count())} of the logical window. Checks
   * closure, the pool generation, and that every component covers the window - for UTF-8, that the
   * window's first and terminal offsets are ordered and inside the data region - once, before any
   * segment is exposed. Interior UTF-8 offsets are not rescanned; see {@link VectorView} for who
   * guarantees their monotonicity.
   *
   * @throws IllegalStateException if the vector is closed, belongs to a returned pool borrow, or
   *     its window exceeds its storage
   */
  public VectorView view() {
    ensureOpen();
    return checkedView(base, count);
  }

  /**
   * A validated view for a producer writing rows {@code [fromRow, toRowExclusive)} of the logical
   * window; view row {@code r} is window row {@code fromRow + r}. Null writes through the view set
   * the may-have-nulls flag; a producer that writes validity any other way calls {@link
   * VectorView#declareMayHaveNulls()}. The producer publishes its rows with {@link
   * #setBaseAndCount(int, int)} as usual.
   *
   * <p>Only the allocating vector can open a write view: a slice is a read-side window over shared
   * buffers whose capacity is its window length rather than a buffer bound.
   *
   * @throws IndexOutOfBoundsException if the range is not inside {@code [0, capacity]}
   * @throws IllegalStateException if the vector is closed, belongs to a returned pool borrow, or is
   *     a slice
   */
  public VectorView openWriteView(int fromRow, int toRowExclusive) {
    ensureOpen();
    if (slice) {
      throw new IllegalStateException(
          "write views require the allocating vector; a slice is a read-side window");
    }
    if (fromRow < 0
        || toRowExclusive < fromRow
        || MemorySizes.checkedAdd((long) base, (long) toRowExclusive) > capacity) {
      throw new IndexOutOfBoundsException(
          "write view ["
              + fromRow
              + ", "
              + toRowExclusive
              + ") outside the window of capacity "
              + capacity
              + " at base "
              + base);
    }
    return checkedView(base + fromRow, toRowExclusive - fromRow);
  }

  private VectorView checkedView(int viewBase, int rows) {
    long end = (long) viewBase + rows;
    if (layout.nullable()) {
      requireCovered("validity", validity, (end + 7) >>> 3);
    }
    switch (layout.form()) {
      case FIXED_WIDTH ->
          requireCovered("data", value, MemorySizes.checkedMultiply(end, layout.byteWidth()));
      case BOOLEAN -> requireCovered("data", value, (end + 7) >>> 3);
      case UTF8 -> {
        requireCovered("offsets", offsets, MemorySizes.checkedMultiply(end + 1, 4L));
        long first = readOffset(viewBase);
        long terminal = readOffset(end);
        if (first > terminal || terminal > value.byteSize()) {
          throw new IllegalStateException(
              "UTF-8 offsets ["
                  + first
                  + ", "
                  + terminal
                  + "] of rows ["
                  + viewBase
                  + ", "
                  + end
                  + ") exceed the data region "
                  + value.byteSize());
        }
      }
      case INTERNAL_ID -> {
        requireCovered("table IDs", tableIds, end << 3);
        requireCovered("ID offsets", idOffsets, end << 3);
      }
      case UNSUPPORTED -> throw new AssertionError("unsupported layouts are never constructed");
    }
    return new VectorView(
        layout, viewBase, rows, value, validity, offsets, tableIds, idOffsets, nulls);
  }

  private static void requireCovered(String component, MemorySegment segment, long bytes) {
    if (segment.byteSize() < bytes) {
      throw new IllegalStateException(
          component + " storage of " + segment.byteSize() + " bytes cannot cover " + bytes);
    }
  }

  /**
   * Clears this vector's publication tail: the validity bits above {@link #count()} in the last
   * bitmap byte the declared window shares with other rows. The bit indices are window-aware - for
   * a slice at a nonzero {@link #base()} they are the absolute rows {@code base + count} through
   * the end of that one shared byte - so the exposed rows and every byte outside the published
   * window are untouched. This is the producer-side repair {@link ArrowVectorView} requires before
   * it publishes a sliced window; vectors reset through {@link #resetForReuse()} already satisfy
   * the tail contract. A count of zero exposes no validity bytes at all, and an absolute window end
   * ({@code base + count}) that is byte-aligned leaves no shared tail bits; both are no-ops.
   *
   * @throws IllegalStateException for non-nullable layouts, which have no validity buffer
   */
  public void clearPublicationTail() {
    ensureOpen();
    if (!layout.nullable()) {
      throw new IllegalStateException("non-nullable layouts have no validity buffer");
    }
    if (count == 0) {
      return;
    }
    long firstTailBit = (long) base + count;
    if ((firstTailBit & 7) == 0) {
      return;
    }
    long sharedByteEnd = ((firstTailBit + 7L) >>> 3) << 3;
    Validity.fillRange(validity, firstTailBit, sharedByteEnd, false);
    nulls.truncateValid(firstTailBit);
  }

  /**
   * Batch-reset support: zeroes every validity bit from window row {@code rowCount} upward, so the
   * next batch's publication tail is clean, and records that those rows are no longer known valid.
   */
  void clearValidityFrom(int rowCount) {
    long fromBit = (long) base + rowCount;
    Validity.clearPublicationTail(validity, fromBit, validity.byteSize() << 3);
    nulls.truncateValid(fromBit);
  }

  /** The UTF-8 int32 offset segment; only defined for UTF-8 layouts. */
  public MemorySegment offsetData() {
    ensureOpen();
    if (layout.form() != VectorLayout.Form.UTF8) {
      throw new IllegalStateException("offsets are only defined for UTF8, got " + layout.form());
    }
    return offsets;
  }

  /** The internal-ID table-ID component segment; only defined for internal-ID layouts. */
  public MemorySegment tableIdData() {
    ensureOpen();
    if (layout.form() != VectorLayout.Form.INTERNAL_ID) {
      throw new IllegalStateException(
          "table IDs are only defined for INTERNAL_ID, got " + layout.form());
    }
    return tableIds;
  }

  /** The internal-ID offset component segment; only defined for internal-ID layouts. */
  public MemorySegment idOffsetData() {
    ensureOpen();
    if (layout.form() != VectorLayout.Form.INTERNAL_ID) {
      throw new IllegalStateException(
          "ID offsets are only defined for INTERNAL_ID, got " + layout.form());
    }
    return idOffsets;
  }

  /** The auxiliary view role of this vector; only defined for UTF-8 and internal-ID layouts. */
  public AuxiliaryBuffer auxiliary() {
    ensureOpen();
    return switch (layout.form()) {
      case UTF8 -> new AuxiliaryBuffer.Utf8Aux(offsets, value, utf8Cursor);
      case INTERNAL_ID -> new AuxiliaryBuffer.IdAux(tableIds, idOffsets);
      case FIXED_WIDTH, BOOLEAN, UNSUPPORTED ->
          throw new IllegalStateException("no auxiliary storage for " + layout.form() + " layouts");
    };
  }

  /**
   * Publication-boundary access for {@link ArrowVectorView}, which retains the underlying owners'
   * Arrow buffers without copying and publishes the member's range. Not part of the public vector
   * API.
   */
  MemoryOwner.Member valueBufferForPublication() {
    ensureOpen();
    return valueBuffer;
  }

  /**
   * Publication-boundary access for {@link ArrowVectorView}; null for non-nullable layouts. Not
   * part of the public vector API.
   */
  MemoryOwner.Member validityBufferForPublication() {
    ensureOpen();
    return validityBuffer;
  }

  private long dataOffset(int index) {
    return MemorySizes.checkedMultiply((long) (base + index), layout.byteWidth());
  }

  private int checkRowIndex(int index) {
    if (index < 0 || index >= capacity) {
      throw new IndexOutOfBoundsException("row " + index + " outside [0, " + capacity + ")");
    }
    return index;
  }

  /** Reads the little-endian byte value at {@code index}. */
  public byte getByte(int index) {
    ensureOpen();
    return value.get(ValueLayout.JAVA_BYTE, dataOffset(checkRowIndex(index)));
  }

  /** Writes the little-endian byte value at {@code index}. */
  public void setByte(int index, byte value) {
    ensureOpen();
    this.value.set(ValueLayout.JAVA_BYTE, dataOffset(checkRowIndex(index)), value);
  }

  /** Reads the little-endian short value at {@code index}. */
  public short getShort(int index) {
    ensureOpen();
    return value.get(NativeLayouts.LE_SHORT, dataOffset(checkRowIndex(index)));
  }

  /** Writes the little-endian short value at {@code index}. */
  public void setShort(int index, short value) {
    ensureOpen();
    this.value.set(NativeLayouts.LE_SHORT, dataOffset(checkRowIndex(index)), value);
  }

  /** Reads the little-endian int value at {@code index}. */
  public int getInt(int index) {
    ensureOpen();
    return value.get(NativeLayouts.LE_INT, dataOffset(checkRowIndex(index)));
  }

  /** Writes the little-endian int value at {@code index}. */
  public void setInt(int index, int value) {
    ensureOpen();
    this.value.set(NativeLayouts.LE_INT, dataOffset(checkRowIndex(index)), value);
  }

  /** Reads the little-endian long value at {@code index}. */
  public long getLong(int index) {
    ensureOpen();
    return value.get(NativeLayouts.LE_LONG, dataOffset(checkRowIndex(index)));
  }

  /** Writes the little-endian long value at {@code index}. */
  public void setLong(int index, long value) {
    ensureOpen();
    this.value.set(NativeLayouts.LE_LONG, dataOffset(checkRowIndex(index)), value);
  }

  /**
   * Reads the low 64 bits of the 16-byte two's complement {@code INT128} value at {@code index}.
   */
  public long int128Low(int index) {
    ensureOpen();
    return value.get(NativeLayouts.LE_LONG, dataOffset(checkRowIndex(index)));
  }

  /** Reads the high 64 bits, sign included, of the {@code INT128} value at {@code index}. */
  public long int128High(int index) {
    ensureOpen();
    return value.get(NativeLayouts.LE_LONG, dataOffset(checkRowIndex(index)) + 8);
  }

  /**
   * Writes the {@code INT128} value {@code high·2^64 + unsigned(low)} at {@code index}: 16
   * little-endian bytes, low word first, as native {@code int128_t} and Arrow {@code decimal128}.
   */
  public void setInt128(int index, long low, long high) {
    ensureOpen();
    long offset = dataOffset(checkRowIndex(index));
    this.value.set(NativeLayouts.LE_LONG, offset, low);
    this.value.set(NativeLayouts.LE_LONG, offset + 8, high);
  }

  /** Reads the little-endian float value at {@code index}. */
  public float getFloat(int index) {
    ensureOpen();
    return value.get(NativeLayouts.LE_FLOAT, dataOffset(checkRowIndex(index)));
  }

  /** Writes the little-endian float value at {@code index}. */
  public void setFloat(int index, float value) {
    ensureOpen();
    this.value.set(NativeLayouts.LE_FLOAT, dataOffset(checkRowIndex(index)), value);
  }

  /** Reads the little-endian double value at {@code index}. */
  public double getDouble(int index) {
    ensureOpen();
    return value.get(NativeLayouts.LE_DOUBLE, dataOffset(checkRowIndex(index)));
  }

  /** Writes the little-endian double value at {@code index}. */
  public void setDouble(int index, double value) {
    ensureOpen();
    this.value.set(NativeLayouts.LE_DOUBLE, dataOffset(checkRowIndex(index)), value);
  }

  /** Reads the bit-packed Boolean value at {@code index}. */
  public boolean getBoolean(int index) {
    ensureOpen();
    checkRowIndex(index);
    return getBit(value, base + index);
  }

  /** Writes the bit-packed Boolean value at {@code index}. */
  public void setBoolean(int index, boolean value) {
    ensureOpen();
    checkRowIndex(index);
    if (value) {
      setBit(this.value, base + index);
    } else {
      clearBit(this.value, base + index);
    }
  }

  /** Whether the row is null; non-nullable layouts report no nulls. */
  public boolean isNull(int index) {
    ensureOpen();
    checkRowIndex(index);
    return layout.nullable() && !Validity.isValid(validity, base + index);
  }

  /**
   * Marks the row null.
   *
   * @throws IllegalStateException for non-nullable layouts
   */
  public void setNull(int index) {
    ensureOpen();
    checkRowIndex(index);
    requireNullable();
    Validity.setNull(validity, base + index);
    nulls.mayHaveNulls = true;
  }

  /**
   * Marks the row non-null.
   *
   * @throws IllegalStateException for non-nullable layouts
   */
  public void setNonNull(int index) {
    ensureOpen();
    checkRowIndex(index);
    requireNullable();
    long bit = (long) base + index;
    Validity.setValid(validity, bit);
    nulls.markValid(bit, bit + 1);
  }

  private void requireNullable() {
    if (!layout.nullable()) {
      throw new IllegalStateException("non-nullable layouts have no validity buffer");
    }
  }

  /** The table-ID component of the internal identifier at {@code index}, without an object. */
  public long tableIdAt(int index) {
    ensureOpen();
    requireInternalId();
    return tableIds.get(NativeLayouts.LE_LONG, ((long) base + checkRowIndex(index)) << 3);
  }

  /** The offset component of the internal identifier at {@code index}, without an object. */
  public long offsetAt(int index) {
    ensureOpen();
    requireInternalId();
    return idOffsets.get(NativeLayouts.LE_LONG, ((long) base + checkRowIndex(index)) << 3);
  }

  /**
   * Copies {@code count} internal identifiers from window rows {@code [sourceRow, sourceRow +
   * count)} of {@code source} to window rows starting at {@code targetRow} of {@code target}: both
   * struct-of-arrays components as two bulk copies, with every bound checked once and no object per
   * row. Overlapping ranges of one buffer copy as if through a temporary.
   *
   * @throws IllegalStateException if either vector is closed, stale, or not an internal-ID vector
   * @throws IndexOutOfBoundsException if either range leaves its vector's capacity
   */
  public static void copyIds(
      ValueVector source, int sourceRow, ValueVector target, int targetRow, int count) {
    source.ensureOpen();
    source.requireInternalId();
    target.ensureOpen();
    target.requireInternalId();
    if (count < 0
        || sourceRow < 0
        || targetRow < 0
        || (long) sourceRow + count > source.capacity
        || (long) targetRow + count > target.capacity) {
      throw new IndexOutOfBoundsException(
          "copy of "
              + count
              + " IDs from row "
              + sourceRow
              + " (capacity "
              + source.capacity
              + ") to row "
              + targetRow
              + " (capacity "
              + target.capacity
              + ")");
    }
    long from = ((long) source.base + sourceRow) << 3;
    long to = ((long) target.base + targetRow) << 3;
    long bytes = (long) count << 3;
    MemorySegment.copy(source.tableIds, from, target.tableIds, to, bytes);
    MemorySegment.copy(source.idOffsets, from, target.idOffsets, to, bytes);
  }

  /**
   * Reads the internal identifier at {@code index}; only defined for internal-ID layouts. Creates
   * one object per call: an API, result, and diagnostic boundary accessor. Execution paths use
   * {@link #tableIdAt(int)}, {@link #offsetAt(int)}, or a {@link VectorView}.
   */
  public InternalId getId(int index) {
    ensureOpen();
    requireInternalId();
    long row = base + checkRowIndex(index);
    return new InternalId(
        tableIds.get(NativeLayouts.LE_LONG, row << 3),
        idOffsets.get(NativeLayouts.LE_LONG, row << 3));
  }

  /** Writes the internal identifier at {@code index}; only defined for internal-ID layouts. */
  public void setId(int index, InternalId id) {
    ensureOpen();
    requireInternalId();
    if (id == null) {
      throw new IllegalArgumentException("id");
    }
    long row = base + checkRowIndex(index);
    tableIds.set(NativeLayouts.LE_LONG, row << 3, id.tableId());
    idOffsets.set(NativeLayouts.LE_LONG, row << 3, id.offset());
  }

  /**
   * Imports {@code count} internal identifiers from native AoS bytes: each 16-byte record is read
   * as little-endian {@code (offset, tableId)} and written into the named table-ID and offset
   * components, starting at this vector's logical base row.
   */
  public void importNativeAos(MemorySegment nativeBytes, int count) {
    ensureOpen();
    requireInternalId();
    if (count < 0
        || count > capacity
        || MemorySizes.checkedAdd((long) base, (long) count) > capacity) {
      throw new IllegalArgumentException(
          "import range ["
              + base
              + ", "
              + (base + (long) count)
              + ") outside the capacity "
              + capacity);
    }
    long expected = MemorySizes.checkedMultiply((long) count, InternalId.NATIVE_BYTE_WIDTH);
    if (nativeBytes.byteSize() != expected) {
      throw new IllegalArgumentException(
          "native AoS bytes " + nativeBytes.byteSize() + " do not match " + count + " identifiers");
    }
    for (int i = 0; i < count; i++) {
      long row = base + i;
      long record = MemorySizes.checkedMultiply((long) i, InternalId.NATIVE_BYTE_WIDTH);
      idOffsets.set(
          NativeLayouts.LE_LONG, row << 3, nativeBytes.get(NativeLayouts.LE_LONG, record));
      tableIds.set(
          NativeLayouts.LE_LONG, row << 3, nativeBytes.get(NativeLayouts.LE_LONG, record + 8));
    }
  }

  /**
   * Imports {@code rowCount} Ladybug null-mask bits starting at bit {@code sourceBit} of {@code
   * nativeNulls} as Arrow validity for window rows {@code [fromRow, fromRow + rowCount)}, inverting
   * polarity once in a single word-at-a-time pass that also detects nulls; the may-have-nulls flag
   * is set when any imported bit is null. Destination bits outside the rows are preserved.
   *
   * @throws IllegalStateException for non-nullable layouts
   * @throws IndexOutOfBoundsException if the rows leave the capacity
   */
  public void importNativeNullMask(
      MemorySegment nativeNulls, long sourceBit, int fromRow, int rowCount) {
    ensureOpen();
    requireNullable();
    if (fromRow < 0 || rowCount < 0 || (long) fromRow + rowCount > capacity) {
      throw new IndexOutOfBoundsException(
          "null-mask import ["
              + fromRow
              + ", "
              + ((long) fromRow + rowCount)
              + ") outside the capacity "
              + capacity);
    }
    long firstBit = (long) base + fromRow;
    if (Validity.invertNativeNullMask(nativeNulls, sourceBit, validity, firstBit, rowCount)) {
      nulls.mayHaveNulls = true;
    } else {
      nulls.markValid(firstBit, firstBit + rowCount);
    }
  }

  private void requireInternalId() {
    if (layout.form() != VectorLayout.Form.INTERNAL_ID) {
      throw new IllegalStateException(
          "internal-ID access requires INTERNAL_ID, got " + layout.form());
    }
  }

  /** The int32 start offset of the value at {@code index}; only defined for UTF-8 layouts. */
  public long utf8Offset(int index) {
    ensureOpen();
    requireUtf8();
    checkRowIndex(index);
    return readOffset(base + index);
  }

  /** The UTF-8 byte length of the value at {@code index}; only defined for UTF-8 layouts. */
  public int utf8Length(int index) {
    ensureOpen();
    requireUtf8();
    checkRowIndex(index);
    long row = base + index;
    return (int) (readOffset(row + 1) - readOffset(row));
  }

  /** A zero-copy slice of the UTF-8 bytes of the value at {@code index}. */
  public MemorySegment utf8Bytes(int index) {
    ensureOpen();
    requireUtf8();
    checkRowIndex(index);
    long row = base + index;
    return value.asSlice(readOffset(row), utf8Length(index));
  }

  /**
   * Appends {@code length} bytes from {@code bytes[offset, offset + length)} as the value at {@code
   * index}, at the internal cursor. Appends must be sequential from offset zero on non-slice
   * vectors; the data region grows geometrically under the governor, recorded as a resize rather
   * than a copy. A denied growth leaves the previous data usable.
   */
  public void appendUtf8(int index, MemorySegment bytes, long offset, long length) {
    ensureOpen();
    requireUtf8();
    requireAppendableRow(index);
    if (offset < 0 || length < 0 || MemorySizes.checkedAdd(offset, length) > bytes.byteSize()) {
      throw new IndexOutOfBoundsException(
          "source range [" + offset + ", " + (offset + length) + ") outside " + bytes.byteSize());
    }
    long cursorEnd = MemorySizes.checkedAdd(utf8Cursor, length);
    if (cursorEnd > Integer.MAX_VALUE) {
      throw new IllegalArgumentException("UTF-8 data exceeds the int32 offset range");
    }
    ensureDataCapacity(cursorEnd);
    MemorySegment.copy(bytes, offset, value, utf8Cursor, length);
    utf8Cursor = cursorEnd;
    // Keep the offsets tail monotonic: every row after the appended one reads as empty until it
    // is appended itself, so no read of the buffer ever sees a decreasing offset.
    writeOffset(index + 1, (int) utf8Cursor);
    for (long row = index + 2; row <= capacity; row++) {
      writeOffset(row, (int) utf8Cursor);
    }
  }

  /**
   * Starts a bulk UTF-8 append of rows from the sequential append row {@code index}: grows the data
   * region (geometrically, under the governor) so that {@code bytes} bytes are writable from the
   * returned start offset. The producer then writes the rows' bytes into the data region and their
   * end offsets (entries {@code index + 1} onward) through a write view obtained after this call,
   * and publishes them with {@link #commitUtf8}. Unlike per-row {@link #appendUtf8} calls, the
   * terminal offset is extended over the following rows once per commit.
   *
   * @return the data offset at which row {@code index}'s bytes start
   */
  public long reserveUtf8(int index, long bytes) {
    ensureOpen();
    requireUtf8();
    requireAppendableRow(index);
    if (bytes < 0) {
      throw new IllegalArgumentException("negative UTF-8 reservation: " + bytes);
    }
    long end = MemorySizes.checkedAdd(utf8Cursor, bytes);
    if (end > Integer.MAX_VALUE) {
      throw new IllegalArgumentException("UTF-8 data exceeds the int32 offset range");
    }
    ensureDataCapacity(end);
    utf8ReservedEnd = end;
    return utf8Cursor;
  }

  /**
   * Publishes rows {@code [index, index + rows)} written after {@link #reserveUtf8}: checks that
   * their end offsets ascend from the append cursor and stay inside the reservation, advances the
   * cursor to the last end offset, and extends it over every later row so the offsets stay
   * monotonic.
   *
   * @throws IllegalStateException if no reservation is open or an offset leaves it
   */
  public void commitUtf8(int index, int rows) {
    ensureOpen();
    requireUtf8();
    requireAppendableRow(index);
    if (utf8ReservedEnd < 0) {
      throw new IllegalStateException("commitUtf8 without an open reserveUtf8");
    }
    if (rows < 0 || (long) index + rows > capacity) {
      throw new IndexOutOfBoundsException(
          "UTF-8 commit of rows ["
              + index
              + ", "
              + ((long) index + rows)
              + ") outside "
              + capacity);
    }
    long previous = utf8Cursor;
    for (int row = 1; row <= rows; row++) {
      long end = readOffset((long) index + row);
      if (end < previous || end > utf8ReservedEnd) {
        throw new IllegalStateException(
            "UTF-8 end offset "
                + end
                + " of row "
                + (index + row - 1)
                + " is outside ["
                + previous
                + ", "
                + utf8ReservedEnd
                + "]");
      }
      previous = end;
    }
    utf8Cursor = previous;
    utf8ReservedEnd = -1;
    for (long row = (long) index + rows + 1; row <= capacity; row++) {
      writeOffset(row, (int) utf8Cursor);
    }
  }

  /** Byte-array variant of {@link #appendUtf8(int, MemorySegment, long, long)}. */
  public void appendUtf8(int index, byte[] bytes) {
    appendUtf8(index, MemorySegment.ofArray(bytes), 0, bytes.length);
  }

  private void requireUtf8() {
    if (layout.form() != VectorLayout.Form.UTF8) {
      throw new IllegalStateException("UTF-8 access requires UTF8, got " + layout.form());
    }
  }

  private void requireAppendableRow(int index) {
    if (slice || base != 0) {
      throw new IllegalStateException(
          "UTF-8 appends require the allocating vector at base zero, not a slice or shifted"
              + " window");
    }
    checkRowIndex(index);
    if (utf8Cursor != readOffset(index)) {
      throw new IllegalStateException(
          "non-sequential UTF-8 append at "
              + index
              + ": cursor "
              + utf8Cursor
              + " does not match offset "
              + readOffset(index));
    }
  }

  private void ensureDataCapacity(long needed) {
    if (needed <= value.byteSize()) {
      return;
    }
    long doubled = MemorySizes.checkedMultiply(value.byteSize(), 2);
    long grown = VectorAllocators.allocationBytes(Math.max(needed, doubled));
    if (grown > Integer.MAX_VALUE) {
      throw new IllegalArgumentException("UTF-8 data exceeds the int32 offset range");
    }
    // Transactional growth: the replacement owner, lease, and segment roll back on any failure
    // before the vector's fields are touched, so a failed append leaves the old buffer usable.
    MemoryOwner newOwner = null;
    BufferLease newLease = null;
    MemorySegment newSegment;
    try {
      newOwner =
          MemoryOwner.allocate(
              VectorAllocators.allocator(), grown, MemoryPurpose.AUXILIARY, governor, scope);
      newLease = newOwner.lease();
      newSegment = newLease.segment();
      MemorySegment.copy(value, 0, newSegment, 0, utf8Cursor);
      metrics.recordCopy(CopyReason.GROW, utf8Cursor);
    } catch (RuntimeException | Error failure) {
      if (newLease != null) {
        newLease.close();
      }
      if (newOwner != null) {
        newOwner.close();
      }
      throw failure;
    }
    metrics.recordResize();
    // UTF-8 data is never a group member, so its lease and owner are this buffer's alone.
    BufferLease previousLease = this.valueLease;
    MemoryOwner previousOwner = this.valueBuffer.owner();
    this.valueLease = newLease;
    this.valueBuffer = whole(newOwner);
    this.value = newSegment;
    previousLease.close();
    previousOwner.close();
  }

  private long readOffset(long index) {
    return offsets.get(NativeLayouts.LE_INT, MemorySizes.checkedMultiply(index, 4L)) & 0xFFFFFFFFL;
  }

  private void writeOffset(long index, int value) {
    offsets.set(NativeLayouts.LE_INT, MemorySizes.checkedMultiply(index, 4L), value);
  }

  /**
   * A zero-copy view over {@code [fromRow, fromRow + rowCount)} of this vector: fresh leases from
   * the same owners, an adjusted base, and no copied bytes. Slices of slices accumulate their bit
   * and byte offsets.
   */
  public ValueVector slice(int fromRow, int rowCount) {
    ensureOpen();
    if (fromRow < 0
        || rowCount < 0
        || MemorySizes.checkedAdd((long) fromRow, (long) rowCount) > capacity) {
      throw new IndexOutOfBoundsException(
          "slice [" + fromRow + ", " + (fromRow + rowCount) + ") outside the capacity " + capacity);
    }
    ValueVector sliced =
        new ValueVector(
            layout,
            rowCount,
            state,
            governor,
            scope,
            true,
            valueBuffer,
            validityBuffer,
            offsetBuffer,
            tableIdBuffer,
            idOffsetBuffer,
            nulls);
    try {
      sliced.leaseAndCache();
    } catch (RuntimeException | Error failure) {
      sliced.closeLeases();
      throw failure;
    }
    sliced.poolGuard = this.poolGuard;
    sliced.poolGeneration = this.poolGeneration;
    sliced.base = this.base + fromRow;
    sliced.count = rowCount;
    // The auxiliary view is a view: a sliced UTF-8 vector reports the live cursor of the shared
    // offsets it was sliced from, not a synthetic zero.
    sliced.utf8Cursor = this.utf8Cursor;
    return sliced;
  }

  /**
   * Restores the reusable output state: all-valid validity with a cleared publication tail, base
   * and count back to zero, and for UTF-8 a zero cursor with all offsets cleared. Data bytes are
   * not zeroed; lengths and validity make stale bytes unreachable. Only the allocating vector may
   * be reset: a slice is a shared read-side window, and resetting one would rewrite the parent's
   * validity and offsets.
   */
  public void resetForReuse() {
    ensureOpen();
    if (slice) {
      throw new IllegalStateException(
          "a sliced vector shares its parent's buffers; reset the allocating vector instead");
    }
    base = 0;
    count = 0;
    if (layout.nullable()) {
      Validity.fillRange(validity, 0, capacity, true);
      Validity.clearPublicationTail(validity, capacity, validity.byteSize() << 3);
    }
    nulls.mayHaveNulls = false;
    nulls.allValidEnd = capacity;
    if (layout.form() == VectorLayout.Form.UTF8) {
      // The whole offsets buffer covers capacity + 1 entries; zeroing all of it allocates nothing.
      offsets.fill((byte) 0);
      utf8Cursor = 0;
      utf8ReservedEnd = -1;
    }
  }

  /**
   * Closes the vector's own leases exactly once. The underlying owners stay with their scope or
   * pool (or, for adopted buffers, with the caller); a slice closes only its own leases and can
   * outlive the vector that produced it.
   */
  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    closeLeases();
  }

  /** Whether {@link #close()} has won; closed vectors reject every access. */
  public boolean isClosed() {
    return closed;
  }

  private void closeLeases() {
    if (valueLease != null) {
      valueLease.close();
      valueLease = null;
      value = null;
    }
    if (validityLease != null) {
      validityLease.close();
      validityLease = null;
      validity = null;
    }
    if (offsetLease != null) {
      offsetLease.close();
      offsetLease = null;
      offsets = null;
    }
    if (tableIdLease != null) {
      tableIdLease.close();
      tableIdLease = null;
      tableIds = null;
    }
    if (idOffsetLease != null) {
      idOffsetLease.close();
      idOffsetLease = null;
      idOffsets = null;
    }
  }

  /** Zeroes every freshly allocated buffer; Arrow does not zero-fill and callers expect zeros. */
  private void zeroFreshBuffers() {
    if (value != null) {
      VectorAllocators.zero(value);
    }
    if (offsets != null) {
      VectorAllocators.zero(offsets);
    }
    if (tableIds != null) {
      VectorAllocators.zero(tableIds);
    }
    if (idOffsets != null) {
      VectorAllocators.zero(idOffsets);
    }
  }

  /**
   * Leases every distinct owner once and caches the bounded member segments, so row access
   * allocates nothing. Buffers of one group share the group's lease.
   */
  private void leaseAndCache() {
    valueLease = leaseFor(valueBuffer);
    validityLease = leaseFor(validityBuffer);
    offsetLease = leaseFor(offsetBuffer);
    tableIdLease = leaseFor(tableIdBuffer);
    idOffsetLease = leaseFor(idOffsetBuffer);
    value = segmentOf(valueBuffer, valueLease);
    validity = segmentOf(validityBuffer, validityLease);
    offsets = segmentOf(offsetBuffer, offsetLease);
    tableIds = segmentOf(tableIdBuffer, tableIdLease);
    idOffsets = segmentOf(idOffsetBuffer, idOffsetLease);
  }

  /** The lease already taken on {@code member}'s owner by this vector, or a new one. */
  private BufferLease leaseFor(MemoryOwner.Member member) {
    if (member == null) {
      return null;
    }
    MemoryOwner owner = member.owner();
    if (valueLease != null && valueBuffer.owner() == owner) {
      return valueLease;
    }
    if (validityLease != null && validityBuffer.owner() == owner) {
      return validityLease;
    }
    if (offsetLease != null && offsetBuffer.owner() == owner) {
      return offsetLease;
    }
    if (tableIdLease != null && tableIdBuffer.owner() == owner) {
      return tableIdLease;
    }
    if (idOffsetLease != null && idOffsetBuffer.owner() == owner) {
      return idOffsetLease;
    }
    return owner.lease();
  }

  private static MemorySegment segmentOf(MemoryOwner.Member member, BufferLease lease) {
    if (member == null) {
      return null;
    }
    return member.offset() == 0 && member.bytes() == member.owner().size()
        ? lease.segment()
        : member.segment(lease);
  }

  private static MemoryOwner.Member whole(MemoryOwner owner) {
    return new MemoryOwner.Member(owner, 0, owner.size());
  }

  /** One owner per buffer of {@code sizes}, each a whole-allocation member. */
  private static MemoryOwner.Member[] separate(
      long[] sizes,
      MemoryPurpose purpose,
      MemoryGovernor governor,
      MemoryScope scope,
      List<MemoryOwner> created) {
    MemoryOwner.Member[] members = new MemoryOwner.Member[sizes.length];
    for (int i = 0; i < sizes.length; i++) {
      MemoryOwner owner = newOwner(purpose, sizes[i], governor, scope);
      created.add(owner);
      members[i] = whole(owner);
    }
    return members;
  }

  /** One owner for all buffers of {@code sizes}, laid out by {@link MemorySizes#groupOffsets}. */
  private static MemoryOwner.Member[] group(
      long[] sizes,
      MemoryPurpose purpose,
      MemoryGovernor governor,
      MemoryScope scope,
      List<MemoryOwner> created) {
    long[] offsets = MemorySizes.groupOffsets(sizes);
    MemoryOwner owner = newOwner(purpose, offsets[sizes.length], governor, scope);
    created.add(owner);
    MemoryOwner.Member[] members = new MemoryOwner.Member[sizes.length];
    for (int i = 0; i < sizes.length; i++) {
      members[i] = new MemoryOwner.Member(owner, offsets[i], sizes[i]);
    }
    return members;
  }

  private void ensureOpen() {
    if (closed) {
      throw new IllegalStateException("value vector is closed");
    }
    if (poolGuard != null && poolGuard.generation() != poolGeneration) {
      throw new IllegalStateException(
          "value vector belongs to pool generation "
              + poolGeneration
              + " but the slot is at generation "
              + poolGuard.generation()
              + "; the pooled batch was returned or the slot was reacquired");
    }
  }

  /** Package-private pool wiring: the slot's shared acquisition guard and expected generation. */
  void attachPoolGuard(PoolGuard guard, long generation) {
    this.poolGuard = guard;
    this.poolGeneration = generation;
  }

  /**
   * The per-borrow shell the pool hands out at each acquisition: a new metadata object sharing this
   * shell's owners, leases, and cached segments (no new lease is taken, so stable-shape loops
   * allocate no native authority), with a clean logical window and the borrow's immutable expected
   * generation. References saved from an earlier borrow hold the earlier shell and fail every
   * accessor against the advanced guard.
   */
  ValueVector freshBorrowShell(PoolGuard guard, long generation) {
    return new ValueVector(this, guard, generation);
  }

  /** Callers hold a live slot shell; the copy shares buffers and carries no logical window. */
  private ValueVector(ValueVector source, PoolGuard guard, long generation) {
    this.layout = source.layout;
    this.capacity = source.capacity;
    this.state = source.state;
    this.governor = source.governor;
    this.metrics = source.metrics;
    this.scope = source.scope;
    this.slice = source.slice;
    this.valueBuffer = source.valueBuffer;
    this.validityBuffer = source.validityBuffer;
    this.offsetBuffer = source.offsetBuffer;
    this.tableIdBuffer = source.tableIdBuffer;
    this.idOffsetBuffer = source.idOffsetBuffer;
    this.valueLease = source.valueLease;
    this.validityLease = source.validityLease;
    this.offsetLease = source.offsetLease;
    this.tableIdLease = source.tableIdLease;
    this.idOffsetLease = source.idOffsetLease;
    this.value = source.value;
    this.validity = source.validity;
    this.offsets = source.offsets;
    this.tableIds = source.tableIds;
    this.idOffsets = source.idOffsets;
    this.nulls = source.nulls;
    this.poolGuard = guard;
    this.poolGeneration = generation;
  }

  /**
   * Whether any of this vector's owners carries authority beyond this shell's own single lease per
   * owner - a publication retain, a consumer lease, or a slice taken during the batch. The pool's
   * return path uses this to discard a slot instead of reusing storage that foreign authority still
   * aliases.
   */
  boolean hasExtraAuthority() {
    return extraAuthority(valueBuffer)
        || extraAuthority(validityBuffer)
        || extraAuthority(offsetBuffer)
        || extraAuthority(tableIdBuffer)
        || extraAuthority(idOffsetBuffer);
  }

  // The shell holds one lease per distinct owner, shared by the buffers of a group.
  private static boolean extraAuthority(MemoryOwner.Member member) {
    return member != null && member.owner().activeLeases() > 1;
  }

  /** The governor this vector allocates growth under; package-private for the memory layer. */
  MemoryGovernor governor() {
    return governor;
  }

  /** The scope responsible for this vector's owners; package-private for the memory layer. */
  MemoryScope memoryScope() {
    return scope;
  }

  private static void rejectUnsupported(VectorLayout layout) {
    if (!layout.isSupported()) {
      NestedVectors.reject(layout.unsupportedKind());
    }
  }

  private static void validateState(DataChunkState state, int capacity) {
    if (state == null) {
      throw new IllegalArgumentException("state");
    }
    if (state.capacity() != capacity) {
      throw new IllegalArgumentException(
          "vector capacity "
              + capacity
              + " does not match the batch state capacity "
              + state.capacity());
    }
  }

  private static void requireRuntime(MemoryGovernor governor, MemoryScope scope) {
    if (governor == null) {
      throw new IllegalArgumentException("governor");
    }
    if (scope == null) {
      throw new IllegalArgumentException("scope");
    }
  }

  private static MemoryOwner newOwner(
      MemoryPurpose purpose, long bytes, MemoryGovernor governor, MemoryScope scope) {
    return MemoryOwner.allocate(
        VectorAllocators.allocator(),
        VectorAllocators.allocationBytes(bytes),
        purpose,
        governor,
        scope);
  }

  private static boolean getBit(MemorySegment bitmap, long bitIndex) {
    return (bitmap.get(ValueLayout.JAVA_BYTE, bitIndex >>> 3) >>> (int) (bitIndex & 7) & 1) != 0;
  }

  private static void setBit(MemorySegment bitmap, long bitIndex) {
    int byteIndex = (int) (bitIndex >>> 3);
    byte bits = bitmap.get(ValueLayout.JAVA_BYTE, byteIndex);
    bitmap.set(ValueLayout.JAVA_BYTE, byteIndex, (byte) (bits | (1 << (bitIndex & 7))));
  }

  private static void clearBit(MemorySegment bitmap, long bitIndex) {
    int byteIndex = (int) (bitIndex >>> 3);
    byte bits = bitmap.get(ValueLayout.JAVA_BYTE, byteIndex);
    bitmap.set(ValueLayout.JAVA_BYTE, byteIndex, (byte) (bits & ~(1 << (bitIndex & 7))));
  }
}
