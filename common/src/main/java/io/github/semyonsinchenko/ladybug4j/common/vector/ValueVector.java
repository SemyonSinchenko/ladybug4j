package io.github.semyonsinchenko.ladybug4j.common.vector;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.BufferLease;
import io.github.semyonsinchenko.ladybug4j.common.memory.CopyReason;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryOwner;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPurpose;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.accounting.MemorySizes;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.NestedVectors;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.Validity;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The column/buffer-view role of the single runtime hierarchy: one concrete closeable metadata
 * shell over layout-specific Arrow-compatible buffers, with no subclass hierarchy. Behavior
 * switches on the physical {@link VectorLayout} form: bit-packed Boolean, fixed-width little-endian
 * values, int32-offset UTF-8, named internal-ID components, and the nested Arrow forms list,
 * fixed-size list, struct, and dense union; extension layouts are rejected before any allocation.
 *
 * <p>Nested vectors own an ordered array of child vectors over the same owner/lease machinery, so
 * there is still exactly one vector type. Struct children cover the parent's row window and
 * fixed-list children {@code size} rows per parent row; both follow the parent's base and count.
 * List and dense-union children are independent child domains: their capacity and count are their
 * own, may be zero, and grow geometrically through {@link #ensureChildCapacity}, and parent int32
 * offsets address child window rows. A parent selection never compacts a child. List, fixed-list,
 * struct, and dense-union parents have a parent validity that masks, but never rewrites, the
 * children; a null union row references a null member-zero value, so a valid union may still have a
 * null active member. Child vectors have no {@link DataChunkState}: only the root belongs to a
 * batch.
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
  // Final for every vector except independent child domains, which grow in place.
  private int capacity;
  private final DataChunkState state;

  /** A batch vector's reused view shells; null until first requested. */
  private VectorView readShell;

  private VectorView writeShell;
  private final MemoryGovernor governor;
  private final MemoryMetrics metrics;
  private final MemoryScope scope;
  // While a statement-retained vector serves an execution, every buffer it grows
  // comes from that execution's governor, so statement-owned memory never waits; the chunk's
  // ownership check at the end of the execution then refuses to retain it. Null otherwise.
  private MemoryGovernor growthGovernor;
  private final boolean slice;

  // Each buffer is a member of an owner's allocation: the whole allocation of an owner of its own,
  // or a range of a buffer group that allocate() formed where rounding costs nothing. The vector
  // holds one lease per distinct owner.
  // Replaced only by UTF-8 data growth and by in-place growth of independent child domains.
  private MemoryOwner.Member valueBuffer;
  private MemoryOwner.Member validityBuffer;
  private MemoryOwner.Member offsetBuffer;
  private MemoryOwner.Member tableIdBuffer;
  private MemoryOwner.Member idOffsetBuffer;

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

  // The row end every scalar buffer of a fixed-width, boolean or internal-ID layout covers,
  // validity included, recomputed whenever a buffer segment changes; 0 for other layouts, whose
  // views check their buffers each time. A view within it needs no storage check.
  private long coveredRows;

  private final NullTracking nulls;

  private static final ValueVector[] NO_CHILDREN = new ValueVector[0];

  // Ordered child vectors of nested forms, closed with this vector; empty for scalar forms.
  private final ValueVector[] children;
  // Per-member scratch of the dense-union offset validation, allocated once with the vector.
  private final int[] unionScratch;
  // The child-view array every view of this nested vector carries, allocated once.
  private final VectorView[] viewChildren;
  // Whether this child-domain vector belongs to a parent, by allocation or adoption; a child
  // belongs to at most one parent.
  private boolean adoptedAsChild;
  // Whether this vector's fixed-size buffers are borrowed members of a caller's allocation (a
  // hash-table chunk); its own UTF-8 data region and its growable children stay its own.
  private boolean borrowedBuffers;

  private int base;
  private int count;
  private long utf8Cursor;
  // UTF-8 offset entries [0, utf8Ready) hold their values in the offsets segment; every entry
  // above reads as utf8Cursor (an empty row after the last appended one) and is written there
  // only when something exposes it (materializeUtf8), so resets and appends cost what they write
  // rather than the capacity. A slice reads every entry from the shared segment.
  private long utf8Ready;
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
      NullTracking nulls,
      ValueVector[] children) {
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
    this.children = children;
    this.unionScratch =
        layout.form() == VectorLayout.Form.DENSE_UNION ? new int[layout.childCount()] : null;
    this.viewChildren =
        children.length == 0 ? VectorView.NO_CHILDREN : new VectorView[children.length];
  }

  /**
   * Allocates the buffers of {@code layout} for {@code capacity} rows under {@code governor} and
   * registers their owners with {@code scope}. Nullable layouts start all-valid with publication
   * tails cleared; UTF-8 vectors start with a zero cursor and an empty data region. Unsupported
   * extension layouts are rejected before any reservation, metric, or registration. Nested layouts
   * allocate their whole child tree, with independent child domains (list children and union
   * members) starting at {@code capacity} rows; see {@link #allocate(VectorLayout, int,
   * DataChunkState, MemoryGovernor, MemoryScope, int)}.
   *
   * @throws IllegalStateException if {@code state.capacity()} differs from {@code capacity}
   */
  public static ValueVector allocate(
      VectorLayout layout,
      int capacity,
      DataChunkState state,
      MemoryGovernor governor,
      MemoryScope scope) {
    return allocate(layout, capacity, state, governor, scope, capacity);
  }

  /**
   * Allocates like {@link #allocate(VectorLayout, int, DataChunkState, MemoryGovernor,
   * MemoryScope)}, with every independent child domain (list children and union members, at every
   * level) starting at {@code initialChildCapacity} rows, which may be zero. The complete shape is
   * sized with checked arithmetic before the first reservation; a failure while allocating any
   * descendant closes every owner and lease acquired so far.
   */
  public static ValueVector allocate(
      VectorLayout layout,
      int capacity,
      DataChunkState state,
      MemoryGovernor governor,
      MemoryScope scope,
      int initialChildCapacity) {
    rejectUnsupported(layout);
    VectorLayout.checkCapacity(capacity);
    VectorLayout.checkChildCapacity(initialChildCapacity);
    validateState(state, capacity);
    requireRuntime(governor, scope);
    treeAllocationBytes(layout, capacity, initialChildCapacity);
    return allocate(layout, capacity, state, governor, scope, null, initialChildCapacity);
  }

  /**
   * The checked allocation bytes of {@code layout}'s whole vector tree for {@code capacity} rows,
   * with independent child domains at {@code initialChildCapacity} rows; UTF-8 data regions start
   * empty and count zero. Used to preflight a shape before any reservation.
   *
   * @throws IllegalArgumentException if any size or child capacity overflows
   */
  public static long treeAllocationBytes(
      VectorLayout layout, int capacity, int initialChildCapacity) {
    rejectUnsupported(layout);
    VectorLayout.checkChildCapacity(capacity);
    long total = 0;
    for (long bytes : mainBytes(layout, capacity)) {
      total = MemorySizes.checkedAdd(total, bytes);
    }
    if (layout.nullable()) {
      total = MemorySizes.checkedAdd(total, validityBytes(layout, capacity));
    }
    for (int i = 0; i < layout.childCount(); i++) {
      int childCapacity = layout.childCapacity(i, capacity, initialChildCapacity);
      total =
          MemorySizes.checkedAdd(
              total, treeAllocationBytes(layout.child(i), childCapacity, initialChildCapacity));
    }
    return total;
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
      treeAllocationBytes(layout, capacity, capacity);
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
              group(sizes, MemoryPurpose.VALIDITY, governor, scope, created, false);
          for (int i = 0, n = 0; i < count; i++) {
            if (validitySizes[i] >= 0) {
              validity[i] = members[n++];
            }
          }
        }
      }
      for (int i = 0; i < count; i++) {
        vectors[i] =
            allocate(layouts.get(i), capacity, state, governor, scope, validity[i], capacity);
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
    if (borrowedBuffers) {
      // Only the UTF-8 data region is this vector's own; the lender closes the rest.
      if (layout.form() == VectorLayout.Form.UTF8) {
        valueBuffer.owner().close();
      }
    } else {
      for (MemoryOwner.Member member :
          new MemoryOwner.Member[] {
            valueBuffer, validityBuffer, offsetBuffer, tableIdBuffer, idOffsetBuffer
          }) {
        if (member != null) {
          member.owner().close();
        }
      }
    }
    for (ValueVector child : children) {
      child.closeOwners();
    }
  }

  /**
   * The rounded sizes of {@code layout}'s buffers other than validity and UTF-8 data, in the order
   * values, offsets, table IDs, ID offsets as the form has them.
   */
  private static long[] mainBytes(VectorLayout layout, int capacity) {
    return switch (layout.form()) {
      case FIXED_WIDTH, BOOLEAN ->
          new long[] {VectorAllocators.allocationBytes(layout.domainDataAllocationBytes(capacity))};
      case UTF8, LIST ->
          new long[] {VectorAllocators.allocationBytes(layout.domainOffsetBytes(capacity))};
      case INTERNAL_ID ->
          new long[] {
            VectorAllocators.allocationBytes(layout.domainIdBytes(capacity)),
            VectorAllocators.allocationBytes(layout.domainIdBytes(capacity))
          };
      case DENSE_UNION ->
          new long[] {
            VectorAllocators.allocationBytes(layout.domainDataBytes(capacity)),
            VectorAllocators.allocationBytes(layout.domainOffsetBytes(capacity))
          };
      case FIXED_LIST, STRUCT -> new long[0];
      case UNSUPPORTED -> throw new AssertionError("unsupported layouts are rejected earlier");
    };
  }

  private static MemoryPurpose mainPurpose(VectorLayout layout) {
    return switch (layout.form()) {
      case FIXED_WIDTH, BOOLEAN, DENSE_UNION -> MemoryPurpose.DATA;
      case UTF8, LIST -> MemoryPurpose.OFFSET;
      case INTERNAL_ID -> MemoryPurpose.TABLE_ID;
      case FIXED_LIST, STRUCT -> MemoryPurpose.VALIDITY;
      case UNSUPPORTED -> throw new AssertionError("unsupported layouts are rejected earlier");
    };
  }

  private static long validityBytes(VectorLayout layout, int capacity) {
    return VectorAllocators.allocationBytes(layout.domainValidityAllocationBytes(capacity));
  }

  private static long[] append(long[] sizes, long last) {
    long[] all = Arrays.copyOf(sizes, sizes.length + 1);
    all[sizes.length] = last;
    return all;
  }

  /**
   * Allocates one vector and its child tree; a non-null {@code sharedValidity} is the vector's
   * validity bitmap, a member of a group the caller already registered in {@code scope}. A null
   * {@code state} marks a child domain.
   */
  private static ValueVector allocate(
      VectorLayout layout,
      int capacity,
      DataChunkState state,
      MemoryGovernor governor,
      MemoryScope scope,
      MemoryOwner.Member sharedValidity,
      int initialChildCapacity) {
    return allocate(
        layout, capacity, state, governor, scope, sharedValidity, initialChildCapacity, null);
  }

  /** Borrowed fixed-size buffers for {@link #allocateChunkTree}: members consumed in tree order. */
  private static final class BorrowedMembers {
    private final MemoryOwner.Member[] members;
    private int next;

    BorrowedMembers(MemoryOwner.Member[] members, int first) {
      this.members = members;
      this.next = first;
    }

    MemoryOwner.Member take(long bytes) {
      if (next >= members.length) {
        throw new IllegalArgumentException("chunk tree needs more borrowed members");
      }
      MemoryOwner.Member member = members[next++];
      if (member.bytes() < bytes) {
        throw new IllegalArgumentException(
            "borrowed member of " + member.bytes() + " bytes cannot hold " + bytes);
      }
      return member;
    }
  }

  private static ValueVector allocate(
      VectorLayout layout,
      int capacity,
      DataChunkState state,
      MemoryGovernor governor,
      MemoryScope scope,
      MemoryOwner.Member sharedValidity,
      int initialChildCapacity,
      BorrowedMembers borrowed) {
    MemoryOwner.Member valueBuffer = null;
    MemoryOwner.Member validityBuffer = null;
    MemoryOwner.Member offsetBuffer = null;
    MemoryOwner.Member tableIdBuffer = null;
    MemoryOwner.Member idOffsetBuffer = null;
    List<MemoryOwner> created = new ArrayList<>(3);
    // The main buffers in layout order, then validity when nullable; UTF-8 data is separate.
    long validityBytes = layout.nullable() ? validityBytes(layout, capacity) : -1;
    long[] main = mainBytes(layout, capacity);
    MemoryPurpose mainPurpose = mainPurpose(layout);
    ValueVector[] children =
        layout.childCount() == 0 ? NO_CHILDREN : new ValueVector[layout.childCount()];
    try {
      MemoryOwner.Member[] members;
      long[] all = validityBytes >= 0 ? append(main, validityBytes) : main;
      if (borrowed != null) {
        long[] logical = chunkNodeBytes(layout, capacity);
        members = new MemoryOwner.Member[logical.length];
        for (int i = 0; i < logical.length; i++) {
          members[i] = borrowed.take(logical[i]);
        }
      } else if (all.length > 1 && MemorySizes.groupFits(all)) {
        members = group(all, mainPurpose, governor, scope, created, false);
      } else {
        MemoryOwner.Member[] mainMembers =
            main.length > 1 && MemorySizes.groupFits(main)
                ? group(main, mainPurpose, governor, scope, created, false)
                : separate(main, mainPurpose, governor, scope, created, false);
        members = Arrays.copyOf(mainMembers, all.length);
        if (sharedValidity != null) {
          members[main.length] = sharedValidity;
        } else if (validityBytes >= 0) {
          members[main.length] =
              separate(
                  new long[] {validityBytes},
                  MemoryPurpose.VALIDITY,
                  governor,
                  scope,
                  created,
                  false)[0];
        }
      }
      validityBuffer = validityBytes >= 0 ? members[main.length] : null;
      switch (layout.form()) {
        case FIXED_WIDTH, BOOLEAN -> valueBuffer = members[0];
        case UTF8 -> {
          offsetBuffer = members[0];
          MemoryOwner data = newOwner(MemoryPurpose.AUXILIARY, 0, governor, scope, false);
          created.add(data);
          valueBuffer = whole(data);
        }
        case INTERNAL_ID -> {
          tableIdBuffer = members[0];
          idOffsetBuffer = members[1];
        }
        case LIST -> offsetBuffer = members[0];
        case DENSE_UNION -> {
          valueBuffer = members[0];
          offsetBuffer = members[1];
        }
        case FIXED_LIST, STRUCT -> {}
        case UNSUPPORTED -> throw new AssertionError("unsupported layouts are rejected earlier");
      }
      for (int i = 0; i < children.length; i++) {
        // Struct fields and fixed-list children are tied to the parent rows and keep borrowing;
        // list children and union members are growable domains with owners of their own.
        boolean tied =
            layout.form() == VectorLayout.Form.STRUCT
                || layout.form() == VectorLayout.Form.FIXED_LIST;
        children[i] =
            allocate(
                layout.child(i),
                layout.childCapacity(i, capacity, initialChildCapacity),
                null,
                governor,
                scope,
                null,
                initialChildCapacity,
                tied ? borrowed : null);
        children[i].adoptedAsChild = true;
      }
    } catch (RuntimeException | Error failure) {
      closeChildTrees(children);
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
            new NullTracking(layout, false),
            children);
    vector.borrowedBuffers = borrowed != null;
    try {
      vector.leaseAndCache();
    } catch (RuntimeException | Error failure) {
      vector.closeLeases();
      closeChildTrees(children);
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
      vector.nulls.dirtyEnd = capacity;
    }
    return vector;
  }

  /** Closes the leases and owners of every already allocated child tree, in reverse order. */
  private static void closeChildTrees(ValueVector[] children) {
    for (int i = children.length - 1; i >= 0; i--) {
      if (children[i] != null) {
        children[i].close();
        children[i].closeOwners();
      }
    }
  }

  /**
   * Takes ownership of already-allocated {@code buffers} and leases them for this vector.
   * Construction validates every buffer size against the layout once, and UTF-8 offsets for a zero
   * start, monotonicity, and a terminal offset inside the data region; any violation is rejected
   * before the vector is exposed. The pinned buffer order is: fixed-width/Boolean data (or value
   * bitmap) then validity; UTF-8 offsets then data; internal-ID table IDs then ID offsets, then
   * validity when nullable. The owners stay with the caller. Nested layouts adopt their children
   * through {@link #adoptBuffers(VectorLayout, int, DataChunkState, List, List, MemoryGovernor,
   * MemoryScope)}.
   */
  public static ValueVector adoptBuffers(
      VectorLayout layout,
      int capacity,
      DataChunkState state,
      List<MemoryOwner> buffers,
      MemoryGovernor governor,
      MemoryScope scope) {
    return adoptBuffers(layout, capacity, state, buffers, List.of(), governor, scope);
  }

  /**
   * Adopts a root vector of any supported layout: its own {@code buffers} as for {@link
   * #adoptBuffers(VectorLayout, int, DataChunkState, List, MemoryGovernor, MemoryScope)}, plus the
   * ordered {@code children} built with {@link #adoptChild} or {@link #allocateChild}. Nested
   * buffer order: list offsets then validity when nullable; fixed-list, struct and dense-union
   * validity when nullable, after a dense union's int8 type IDs and int32 offsets. The parent takes
   * the children over and closes them with itself; on failure they stay the caller's.
   *
   * <p>Validation before the vector is exposed: every child layout and capacity matches the shape
   * (struct children cover {@code capacity} rows, a fixed-list child {@code capacity * size} rows),
   * list offsets of all {@code capacity + 1} entries are nonnegative, monotonic, and at most the
   * child's count, and every union row names a declared member through an offset inside the
   * member's count, increasing within the member for non-null rows.
   */
  public static ValueVector adoptBuffers(
      VectorLayout layout,
      int capacity,
      DataChunkState state,
      List<MemoryOwner> buffers,
      List<ValueVector> children,
      MemoryGovernor governor,
      MemoryScope scope) {
    rejectUnsupported(layout);
    VectorLayout.checkCapacity(capacity);
    validateState(state, capacity);
    return adopt(layout, capacity, state, buffers, children, governor, scope);
  }

  /**
   * Adopts a child-domain vector, which has no batch state and may have zero capacity, for a later
   * {@link #adoptBuffers(VectorLayout, int, DataChunkState, List, List, MemoryGovernor,
   * MemoryScope)} or {@code adoptChild} parent. Buffers and children follow the same rules; its row
   * count is set with {@link #setBaseAndCount} before its parent adopts it.
   */
  public static ValueVector adoptChild(
      VectorLayout layout,
      int capacity,
      List<MemoryOwner> buffers,
      List<ValueVector> children,
      MemoryGovernor governor,
      MemoryScope scope) {
    rejectUnsupported(layout);
    VectorLayout.checkChildCapacity(capacity);
    return adopt(layout, capacity, null, buffers, children, governor, scope);
  }

  /**
   * Allocates a child-domain vector of {@code capacity} rows (zero allowed) and its own child tree,
   * for adoption by a parent built with {@link #adoptBuffers(VectorLayout, int, DataChunkState,
   * List, List, MemoryGovernor, MemoryScope)} or {@link #adoptChild}.
   */
  public static ValueVector allocateChild(
      VectorLayout layout,
      int capacity,
      MemoryGovernor governor,
      MemoryScope scope,
      int initialChildCapacity) {
    rejectUnsupported(layout);
    VectorLayout.checkChildCapacity(capacity);
    VectorLayout.checkChildCapacity(initialChildCapacity);
    requireRuntime(governor, scope);
    treeAllocationBytes(layout, capacity, initialChildCapacity);
    return allocate(layout, capacity, null, governor, scope, null, initialChildCapacity);
  }

  /**
   * The logical byte sizes of the fixed-size buffers that {@link #allocateChunkTree} borrows for
   * {@code layout} at {@code rows} rows, in consumption order: a preorder walk over the root and
   * every struct field and fixed-list child reachable without crossing a list child or union
   * member, each node's buffers in {@link #adoptBuffers} order (values or offsets or type IDs, then
   * validity when nullable; a UTF-8 node contributes its int32 offsets, while its data region stays
   * growable and owned).
   */
  public static long[] chunkTreeBytes(VectorLayout layout, int rows) {
    rejectUnsupported(layout);
    VectorLayout.checkChildCapacity(rows);
    List<Long> sizes = new ArrayList<>();
    chunkTreeBytes(layout, rows, sizes);
    long[] out = new long[sizes.size()];
    for (int i = 0; i < out.length; i++) {
      out[i] = sizes.get(i);
    }
    return out;
  }

  private static void chunkTreeBytes(VectorLayout layout, int rows, List<Long> sizes) {
    for (long bytes : chunkNodeBytes(layout, rows)) {
      sizes.add(bytes);
    }
    switch (layout.form()) {
      case STRUCT, FIXED_LIST -> {
        for (int i = 0; i < layout.childCount(); i++) {
          chunkTreeBytes(layout.child(i), layout.childCapacity(i, rows, 0), sizes);
        }
      }
      case BOOLEAN, FIXED_WIDTH, UTF8, INTERNAL_ID, LIST, DENSE_UNION, UNSUPPORTED -> {}
    }
  }

  /** One node's borrowed buffer sizes: its fixed main buffers, then validity when nullable. */
  private static long[] chunkNodeBytes(VectorLayout layout, int rows) {
    long[] main =
        switch (layout.form()) {
          case FIXED_WIDTH, BOOLEAN -> new long[] {layout.domainDataAllocationBytes(rows)};
          case UTF8, LIST -> new long[] {layout.domainOffsetBytes(rows)};
          case INTERNAL_ID -> new long[] {layout.domainIdBytes(rows), layout.domainIdBytes(rows)};
          case DENSE_UNION ->
              new long[] {layout.domainDataBytes(rows), layout.domainOffsetBytes(rows)};
          case FIXED_LIST, STRUCT -> new long[0];
          case UNSUPPORTED -> throw new AssertionError("unsupported layouts are rejected earlier");
        };
    return layout.nullable() ? append(main, layout.domainValidityAllocationBytes(rows)) : main;
  }

  /**
   * A parentless store of {@code rows} fixed rows whose fixed-size buffers - see {@link
   * #chunkTreeBytes} - are the borrowed {@code members} starting at {@code firstMember}, slices of
   * one caller-owned allocation such as a hash-table chunk; list children and union members are
   * allocated as growable child domains of {@code initialChildRows} rows with owners of their own,
   * as is every UTF-8 data region. The store never grows its rows and never closes a borrowed
   * owner: {@link #closeAndReleaseStorage()} releases only what it owns, and the lender's owner
   * must outlive the store's leases. The members are zeroed and initialized like a fresh vector.
   *
   * @throws IllegalArgumentException if the members are too few or too small
   */
  public static ValueVector allocateChunkTree(
      VectorLayout layout,
      int rows,
      MemoryOwner.Member[] members,
      int firstMember,
      MemoryGovernor governor,
      MemoryScope scope,
      int initialChildRows) {
    rejectUnsupported(layout);
    VectorLayout.checkChildCapacity(rows);
    VectorLayout.checkChildCapacity(initialChildRows);
    requireRuntime(governor, scope);
    if (members == null) {
      throw new IllegalArgumentException("members");
    }
    return allocate(
        layout,
        rows,
        null,
        governor,
        scope,
        null,
        initialChildRows,
        new BorrowedMembers(members, firstMember));
  }

  private static ValueVector adopt(
      VectorLayout layout,
      int capacity,
      DataChunkState state,
      List<MemoryOwner> buffers,
      List<ValueVector> children,
      MemoryGovernor governor,
      MemoryScope scope) {
    requireRuntime(governor, scope);
    if (buffers == null) {
      throw new IllegalArgumentException("buffers");
    }
    if (children == null) {
      throw new IllegalArgumentException("children");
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
    validateAdoptedChildren(layout, capacity, children);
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
      case LIST -> {
        offsetBuffer = whole(buffers.get(0));
        validityBuffer = expected.length > 1 ? whole(buffers.get(1)) : null;
      }
      case FIXED_LIST, STRUCT ->
          validityBuffer = expected.length > 0 ? whole(buffers.get(0)) : null;
      case DENSE_UNION -> {
        valueBuffer = whole(buffers.get(0));
        offsetBuffer = whole(buffers.get(1));
        validityBuffer = whole(buffers.get(2));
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
            new NullTracking(layout, layout.nullable()),
            children.isEmpty() ? NO_CHILDREN : children.toArray(new ValueVector[0]));
    try {
      vector.leaseAndCache();
      vector.validateAdoptedContent();
    } catch (RuntimeException | Error failure) {
      vector.closeLeases();
      throw failure;
    }
    for (ValueVector child : vector.children) {
      child.adoptedAsChild = true;
    }
    return vector;
  }

  private static void validateAdoptedChildren(
      VectorLayout layout, int capacity, List<ValueVector> children) {
    if (children.size() != layout.childCount()) {
      throw new IllegalArgumentException(
          layout.form()
              + " layout needs "
              + layout.childCount()
              + " child vector(s), got "
              + children.size());
    }
    for (int i = 0; i < children.size(); i++) {
      ValueVector child = children.get(i);
      if (child == null) {
        throw new IllegalArgumentException("child " + i + " is missing");
      }
      child.ensureOpen();
      if (child.state != null || child.slice || child.adoptedAsChild) {
        throw new IllegalArgumentException(
            "child "
                + i
                + " must be an unadopted child-domain vector, not a batch vector or slice");
      }
      for (int j = 0; j < i; j++) {
        if (children.get(j) == child) {
          throw new IllegalArgumentException("child " + i + " repeats an earlier child");
        }
      }
      if (!child.layout.equals(layout.child(i))) {
        throw new IllegalArgumentException(
            "child " + i + " has layout " + child.layout + ", expected " + layout.child(i));
      }
      switch (layout.form()) {
        case STRUCT, FIXED_LIST -> {
          int rows = layout.childCapacity(i, capacity, 0);
          if (child.capacity != rows || child.base != 0) {
            throw new IllegalArgumentException(
                "child "
                    + i
                    + " of capacity "
                    + child.capacity
                    + " at base "
                    + child.base
                    + " does not cover the "
                    + rows
                    + " rows of its "
                    + layout.form()
                    + " parent");
          }
        }
        case LIST, DENSE_UNION -> {}
        case BOOLEAN, FIXED_WIDTH, UTF8, INTERNAL_ID, UNSUPPORTED ->
            throw new AssertionError("scalar layouts have no children");
      }
    }
  }

  private static long[] adoptExpectedSizes(VectorLayout layout, int capacity) {
    long validityBytes = layout.domainValidityBytes(capacity);
    long[] main =
        switch (layout.form()) {
          case FIXED_WIDTH, BOOLEAN -> new long[] {layout.domainDataBytes(capacity)};
          // The UTF-8 data extent is validated through the offsets.
          case UTF8 -> new long[] {layout.domainOffsetBytes(capacity), 0};
          case INTERNAL_ID ->
              new long[] {layout.domainIdBytes(capacity), layout.domainIdBytes(capacity)};
          case LIST -> new long[] {layout.domainOffsetBytes(capacity)};
          case FIXED_LIST, STRUCT -> new long[0];
          case DENSE_UNION ->
              new long[] {layout.domainDataBytes(capacity), layout.domainOffsetBytes(capacity)};
          case UNSUPPORTED -> throw new AssertionError("unsupported layouts are rejected earlier");
        };
    return layout.nullable() ? append(main, validityBytes) : main;
  }

  private void validateAdoptedContent() {
    switch (layout.form()) {
      case UTF8 -> validateAdoptedUtf8();
      case LIST -> validateListOffsets(0, capacity, children[0].count);
      case DENSE_UNION -> validateUnionRows(0, capacity, null);
      case BOOLEAN, FIXED_WIDTH, INTERNAL_ID, FIXED_LIST, STRUCT -> {}
      case UNSUPPORTED -> throw new AssertionError("unsupported layouts are rejected earlier");
    }
  }

  private void validateAdoptedUtf8() {
    utf8Ready = capacity + 1L;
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

  /**
   * Validates the list offset entries {@code [fromRow, toRow]} as nonnegative, monotonic, and at
   * most {@code childCount}, the row count of the child window they address. Runs once per batch or
   * adoption, never per value access; a null parent row does not exempt its offsets.
   */
  private void validateListOffsets(long fromRow, long toRow, int childCount) {
    long bytes = MemorySizes.checkedMultiply(toRow + 1, 4L);
    if (offsets.byteSize() < bytes) {
      throw new IllegalArgumentException(
          "list offsets of " + offsets.byteSize() + " bytes cannot cover entry " + toRow);
    }
    int previous = 0;
    for (long entry = fromRow; entry <= toRow; entry++) {
      int current = offsets.get(NativeLayouts.LE_INT, entry << 2);
      if (current < 0 || current > childCount || (entry > fromRow && current < previous)) {
        throw new IllegalArgumentException(
            "list offset "
                + current
                + " at entry "
                + entry
                + " is negative, decreasing from "
                + previous
                + ", or beyond the child count "
                + childCount);
      }
      previous = current;
    }
  }

  /**
   * Validates dense-union rows {@code [fromRow, toRow)}: every int8 type ID names a declared
   * member, and every offset lies inside that member's count. Offsets of non-null rows strictly
   * increase within the member; offsets need not be globally monotonic. Null rows reference the
   * null value of member zero and are not ordered, so a null row between two member-zero values
   * does not break the sequence. Member counts come from {@code memberViews} when given, otherwise
   * from the member vectors.
   */
  private void validateUnionRows(long fromRow, long toRow, VectorView[] memberViews) {
    long typeBytes = toRow;
    long offsetBytes = MemorySizes.checkedMultiply(toRow, 4L);
    if (value.byteSize() < typeBytes || offsets.byteSize() < offsetBytes) {
      throw new IllegalArgumentException(
          "union type IDs or offsets cannot cover rows up to " + toRow);
    }
    int[] last = unionScratch;
    Arrays.fill(last, -1);
    int members = children.length;
    boolean nullable = layout.nullable();
    for (long row = fromRow; row < toRow; row++) {
      int typeId = value.get(ValueLayout.JAVA_BYTE, row);
      if (typeId < 0 || typeId >= members) {
        throw new IllegalArgumentException(
            "union type ID " + typeId + " at row " + row + " names no member of " + members);
      }
      int offset = offsets.get(NativeLayouts.LE_INT, row << 2);
      int memberCount = memberViews != null ? memberViews[typeId].count() : children[typeId].count;
      if (offset < 0 || offset >= memberCount) {
        throw new IllegalArgumentException(
            "union offset "
                + offset
                + " at row "
                + row
                + " of member "
                + typeId
                + " is outside [0, "
                + memberCount
                + ")");
      }
      boolean nullRow = nullable && !Validity.isValid(validity, row);
      if (nullRow) {
        continue;
      }
      if (offset <= last[typeId]) {
        throw new IllegalArgumentException(
            "union offset "
                + offset
                + " at row "
                + row
                + " of member "
                + typeId
                + " does not increase from "
                + last[typeId]);
      }
      last[typeId] = offset;
    }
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

  /** The shared batch state this vector participates in; {@code null} for child domains. */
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
      case LIST -> MemoryPurpose.OFFSET;
      case FIXED_LIST, STRUCT -> MemoryPurpose.VALIDITY;
      case DENSE_UNION -> MemoryPurpose.DATA;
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
   * "no nulls". Struct children follow the same window and a fixed-list child the window scaled by
   * the list size; list and union children keep their own windows.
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
    switch (layout.form()) {
      case STRUCT -> {
        for (ValueVector child : children) {
          child.setBaseAndCount(base, count);
        }
      }
      case FIXED_LIST -> {
        int size = layout.listSize();
        children[0].setBaseAndCount(base * size, count * size);
      }
      case BOOLEAN, FIXED_WIDTH, UTF8, INTERNAL_ID, LIST, DENSE_UNION, UNSUPPORTED -> {}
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

  /**
   * The data or Boolean value bitmap segment; UTF-8 vectors expose their grown data region and
   * dense unions their int8 type IDs.
   *
   * @throws IllegalStateException for internal IDs, lists, fixed lists, and structs
   */
  public MemorySegment dataSnapshot() {
    ensureOpen();
    if (value == null) {
      throw new IllegalStateException(layout.form() + " vectors have no data buffer");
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

  /**
   * The raw validity segment for a copy owner that writes every validity bit of the rows it fills,
   * at absolute buffer rows: unlike {@link #validityData()} it leaves the may-have-nulls flag
   * alone, so the owner calls {@link #declareMayHaveNulls()} when it wrote a null bit. Allocates
   * nothing.
   *
   * @throws IllegalStateException for non-nullable layouts
   */
  public MemorySegment validityForCopy() {
    return validitySegment();
  }

  /** Declares that this vector may have nulls, after a raw write of a null validity bit. */
  public void declareMayHaveNulls() {
    ensureOpen();
    nulls.mayHaveNulls = true;
  }

  /** The validity segment for read-only or tail-clearing internal use; leaves the flag alone. */
  MemorySegment validitySegment() {
    ensureOpen();
    if (!layout.nullable()) {
      throw new IllegalStateException("non-nullable layouts have no validity buffer");
    }
    // A raw segment may be written anywhere; the next reset rewrites the whole buffer.
    nulls.markWritten(Long.MAX_VALUE);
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
    return checkedView(base, count, true, true);
  }

  /**
   * The read view of a materialized child-domain store, such as a nested store written only by the
   * shared nested copy operations: like {@link #view()}, with every storage bound checked, but
   * without rescanning list offsets and union rows, which those operations produce canonical when
   * they write them. The cost is proportional to the schema, not to the stored rows, so random
   * gathers from a large store stay linear in the gathered rows.
   *
   * @throws IllegalStateException for batch vectors, which use {@link #view()}
   */
  public VectorView storeView() {
    ensureOpen();
    if (state != null) {
      throw new IllegalStateException("batch vectors validate their content through view()");
    }
    return checkedView(base, count, false, true);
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
    return checkedView(base + fromRow, toRowExclusive - fromRow, false, false);
  }

  /**
   * The checked view of buffer rows {@code [viewBase, viewBase + rows)} with prepared child views.
   * Read views validate nested offsets and union type IDs once here; write views only check that
   * storage covers the rows, because their producer has not written the content yet.
   */
  private VectorView checkedView(
      int viewBase, int rows, boolean validateContent, boolean readWindow) {
    ensureOpen();
    long end = (long) viewBase + rows;
    boolean covered = end <= coveredRows;
    if (layout.nullable() && !covered) {
      requireCovered("validity", validity, (end + 7) >>> 3);
    }
    switch (layout.form()) {
      case FIXED_WIDTH -> {
        if (!covered) {
          requireCovered("data", value, MemorySizes.checkedMultiply(end, layout.byteWidth()));
        }
      }
      case BOOLEAN -> {
        if (!covered) {
          requireCovered("data", value, (end + 7) >>> 3);
        }
      }
      case UTF8 -> {
        requireCovered("offsets", offsets, MemorySizes.checkedMultiply(end + 1, 4L));
        materializeUtf8(end + 1);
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
        if (!covered) {
          requireCovered("table IDs", tableIds, end << 3);
          requireCovered("ID offsets", idOffsets, end << 3);
        }
      }
      case LIST, FIXED_LIST, STRUCT, DENSE_UNION -> {
        return checkedNestedView(viewBase, rows, end, validateContent, readWindow);
      }
      case UNSUPPORTED -> throw new AssertionError("unsupported layouts are never constructed");
    }
    if (state == null) {
      // Stores and child domains may be read by several workers: a fresh view each time.
      return new VectorView(
          viewBase,
          rows,
          value,
          validity,
          offsets,
          tableIds,
          idOffsets,
          nulls,
          VectorView.NO_CHILDREN);
    }
    VectorView shell = readWindow ? readShell : writeShell;
    if (shell == null) {
      shell =
          new VectorView(
              viewBase,
              rows,
              value,
              validity,
              offsets,
              tableIds,
              idOffsets,
              nulls,
              VectorView.NO_CHILDREN);
      if (readWindow) {
        readShell = shell;
      } else {
        writeShell = shell;
      }
    } else {
      shell.refill(viewBase, rows, value, validity, offsets, tableIds, idOffsets);
    }
    return shell;
  }

  private VectorView checkedNestedView(
      int viewBase, int rows, long end, boolean validateContent, boolean readWindow) {
    // The vector's own child-view array, refilled per view: no heap array per batch.
    VectorView[] childViews = viewChildren;
    switch (layout.form()) {
      case STRUCT -> {
        for (int i = 0; i < children.length; i++) {
          childViews[i] = children[i].checkedView(viewBase, rows, validateContent, readWindow);
        }
      }
      case FIXED_LIST -> {
        long size = layout.listSize();
        long childBase = MemorySizes.checkedMultiply(viewBase, size);
        long childRows = MemorySizes.checkedMultiply(rows, size);
        if (MemorySizes.checkedAdd(childBase, childRows) > Integer.MAX_VALUE) {
          throw new IllegalStateException("fixed-list child window overflows the int32 row range");
        }
        childViews[0] =
            children[0].checkedView((int) childBase, (int) childRows, validateContent, readWindow);
      }
      case LIST -> {
        requireCovered("list offsets", offsets, MemorySizes.checkedMultiply(end + 1, 4L));
        childViews[0] = children[0].independentChildView(validateContent, readWindow);
        if (validateContent) {
          try {
            validateListOffsets(viewBase, end, childViews[0].count());
          } catch (IllegalArgumentException invalid) {
            throw new IllegalStateException(invalid.getMessage(), invalid);
          }
        }
      }
      case DENSE_UNION -> {
        requireCovered("union type IDs", value, end);
        requireCovered("union offsets", offsets, MemorySizes.checkedMultiply(end, 4L));
        for (int i = 0; i < children.length; i++) {
          childViews[i] = children[i].independentChildView(validateContent, readWindow);
        }
        if (validateContent) {
          try {
            validateUnionRows(viewBase, end, childViews);
          } catch (IllegalArgumentException invalid) {
            throw new IllegalStateException(invalid.getMessage(), invalid);
          }
        }
      }
      case BOOLEAN, FIXED_WIDTH, UTF8, INTERNAL_ID, UNSUPPORTED ->
          throw new AssertionError("scalar layouts have no children");
    }
    return new VectorView(
        viewBase, rows, value, validity, offsets, tableIds, idOffsets, nulls, childViews);
  }

  /**
   * The view of an independent child domain (a list child or union member): its own window for read
   * views; for write views its whole capacity, so producers can fill child rows before publishing
   * the child count.
   */
  private VectorView independentChildView(boolean validateContent, boolean readWindow) {
    return readWindow
        ? checkedView(base, count, validateContent, true)
        : checkedView(base, capacity, false, false);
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
   * window are untouched. This is the producer-side repair a zero-copy publisher requires before it
   * publishes a sliced window; vectors reset through {@link #resetForReuse()} already satisfy the
   * tail contract. A count of zero exposes no validity bytes at all, and an absolute window end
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
   * Clears the publication tail of every published nullable node of this vector tree: this vector's
   * own tail as {@link #clearPublicationTail()} when it is nullable, then each child's tail over
   * the child's own window. Non-nullable nodes are skipped.
   */
  public void clearPublicationTails() {
    ensureOpen();
    if (layout.nullable()) {
      clearPublicationTail();
    }
    for (ValueVector child : children) {
      child.clearPublicationTails();
    }
  }

  /**
   * Batch-reset support: zeroes every validity bit from window row {@code rowCount} upward, so the
   * next batch's publication tail is clean, and records that those rows are no longer known valid.
   * Struct and fixed-list children, which share the row window, are cleared from the matching row;
   * independent child domains keep the all-valid state of their reset.
   */
  void clearValidityFrom(int rowCount) {
    if (layout.nullable()) {
      long fromBit = (long) base + rowCount;
      clearValidityBits(fromBit);
      nulls.truncateValid(fromBit);
    }
    switch (layout.form()) {
      case STRUCT -> {
        for (ValueVector child : children) {
          child.clearValidityFrom(rowCount);
        }
      }
      case FIXED_LIST -> children[0].clearValidityFrom(rowCount * layout.listSize());
      case BOOLEAN, FIXED_WIDTH, UTF8, INTERNAL_ID, LIST, DENSE_UNION, UNSUPPORTED -> {}
    }
  }

  /**
   * The int32 offset segment of a UTF-8 vector for an appender that writes the end offsets of rows
   * below {@code endRow} after {@link #reserveUtf8} and publishes them with {@link #commitUtf8}:
   * entries {@code [0, endRow]} hold their values, and the entries above stay unwritten until
   * something exposes them, so the append costs the rows it writes rather than the capacity.
   *
   * @throws IndexOutOfBoundsException if {@code endRow} is outside {@code [0, capacity]}
   */
  public MemorySegment utf8AppendOffsets(int endRow) {
    ensureOpen();
    requireUtf8();
    if (endRow < 0 || endRow > capacity) {
      throw new IndexOutOfBoundsException(
          "UTF-8 append end row " + endRow + " outside [0, " + capacity + "]");
    }
    materializeUtf8(endRow + 1L);
    return offsets;
  }

  /**
   * The int32 offset segment of UTF-8 and list layouts ({@code capacity + 1} entries) and of dense
   * unions ({@code capacity} entries).
   */
  public MemorySegment offsetData() {
    ensureOpen();
    if (offsets == null) {
      throw new IllegalStateException(
          "offsets are only defined for UTF8, LIST, and DENSE_UNION, got " + layout.form());
    }
    if (layout.form() == VectorLayout.Form.UTF8) {
      materializeUtf8(capacity + 1L);
    }
    return offsets;
  }

  /**
   * The child vector at {@code index}: a struct field, the list or fixed-list child, or a union
   * member in declaration order. The parent owns its children and closes them with itself.
   *
   * @throws IndexOutOfBoundsException if {@code index} names no child
   */
  public ValueVector child(int index) {
    ensureOpen();
    return children[java.util.Objects.checkIndex(index, children.length)];
  }

  /** The number of child vectors; zero for scalar forms. */
  public int childCount() {
    ensureOpen();
    return children.length;
  }

  /**
   * Grows the independent child domain {@code index} of a list or dense union, in place and
   * geometrically under the governor, so it can hold at least {@code rows} rows. Existing child
   * values, validity, and offsets are copied (recorded as growth, not as a data copy) and new rows
   * start valid; a struct or fixed-list grandchild grows with its parent. A denied growth leaves
   * the previous child storage usable. Views taken before the growth must not be used after it.
   *
   * @throws IllegalStateException for other forms, slices, or a closed or stale vector
   * @throws IllegalArgumentException if {@code rows} is outside the child capacity range
   */
  public void ensureChildCapacity(int index, int rows) {
    ensureOpen();
    if (layout.form() != VectorLayout.Form.LIST && layout.form() != VectorLayout.Form.DENSE_UNION) {
      throw new IllegalStateException(
          "only list and union children have growable domains, got " + layout.form());
    }
    if (slice) {
      throw new IllegalStateException("a slice cannot grow its retained child domain");
    }
    VectorLayout.checkChildCapacity(rows);
    ValueVector child = children[java.util.Objects.checkIndex(index, children.length)];
    if (rows <= child.capacity) {
      return;
    }
    long doubled = Math.min(2L * child.capacity, Limits.MAX_VECTOR_CAPACITY);
    child.growTo((int) Math.max(rows, doubled));
  }

  /**
   * Grows a parentless child-domain vector, such as a materialized nested store from {@link
   * #allocateChild}, in place and geometrically under the governor so it can hold at least {@code
   * rows} rows; see {@link #ensureChildCapacity} for the growth contract. Batch vectors keep their
   * fixed capacity, and a child grows only through its parent.
   *
   * @throws IllegalStateException for batch vectors, slices, children, or a closed or stale vector
   */
  public void ensureDomainCapacity(int rows) {
    ensureOpen();
    if (state != null || slice || adoptedAsChild) {
      throw new IllegalStateException(
          "only a parentless child-domain vector grows in place; batch vectors, slices, and"
              + " children do not");
    }
    VectorLayout.checkChildCapacity(rows);
    if (rows <= capacity) {
      return;
    }
    long doubled = Math.min(2L * capacity, Limits.MAX_VECTOR_CAPACITY);
    growTo((int) Math.max(rows, doubled));
  }

  /** The int32 list offset entry {@code entry} of the window, {@code 0 <= entry <= capacity}. */
  public int listOffset(int entry) {
    ensureOpen();
    requireForm(VectorLayout.Form.LIST);
    if (entry < 0 || entry > capacity) {
      throw new IndexOutOfBoundsException(
          "list offset entry " + entry + " outside [0, " + capacity + "]");
    }
    return offsets.get(NativeLayouts.LE_INT, ((long) base + entry) << 2);
  }

  /** Writes the int32 list offset entry {@code entry} of the window. */
  public void setListOffset(int entry, int offset) {
    ensureOpen();
    requireForm(VectorLayout.Form.LIST);
    if (entry < 0 || entry > capacity) {
      throw new IndexOutOfBoundsException(
          "list offset entry " + entry + " outside [0, " + capacity + "]");
    }
    offsets.set(NativeLayouts.LE_INT, ((long) base + entry) << 2, offset);
  }

  /** The int8 dense-union type ID of row {@code index}. */
  public byte typeIdAt(int index) {
    ensureOpen();
    requireForm(VectorLayout.Form.DENSE_UNION);
    return value.get(ValueLayout.JAVA_BYTE, (long) base + checkRowIndex(index));
  }

  /** The int32 dense-union offset of row {@code index} into its member. */
  public int unionOffsetAt(int index) {
    ensureOpen();
    requireForm(VectorLayout.Form.DENSE_UNION);
    return offsets.get(NativeLayouts.LE_INT, ((long) base + checkRowIndex(index)) << 2);
  }

  /** Writes the type ID and member offset of dense-union row {@code index}. */
  public void setUnionRow(int index, byte typeId, int memberOffset) {
    ensureOpen();
    requireForm(VectorLayout.Form.DENSE_UNION);
    long row = (long) base + checkRowIndex(index);
    value.set(ValueLayout.JAVA_BYTE, row, typeId);
    offsets.set(NativeLayouts.LE_INT, row << 2, memberOffset);
  }

  /**
   * Writes dense-union row {@code index} as a null union: clears the parent validity bit, writes
   * type ID zero and points the offset at {@code memberZeroOffset}, a null value of member zero.
   * The writer appends that member-zero null first. This is the one writer of a null union row, so
   * the invariant export relies on (a null union references a null member-zero value, and the union
   * publishes no validity buffer) cannot be skipped.
   */
  public void setNullUnionRow(int index, int memberZeroOffset) {
    setUnionRow(index, (byte) 0, memberZeroOffset);
    setNull(index);
  }

  private void requireForm(VectorLayout.Form expected) {
    if (layout.form() != expected) {
      throw new IllegalStateException("access requires " + expected + ", got " + layout.form());
    }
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
      case UTF8 -> {
        materializeUtf8(capacity + 1L);
        yield new AuxiliaryBuffer.Utf8Aux(offsets, value, utf8Cursor);
      }
      case INTERNAL_ID -> new AuxiliaryBuffer.IdAux(tableIds, idOffsets);
      case FIXED_WIDTH, BOOLEAN, LIST, FIXED_LIST, STRUCT, DENSE_UNION, UNSUPPORTED ->
          throw new IllegalStateException("no auxiliary storage for " + layout.form() + " layouts");
    };
  }

  /**
   * Publication-boundary access for a zero-copy publisher, which retains the underlying owner
   * without copying and publishes the member's range. Not part of the public vector API.
   */
  MemoryOwner.Member valueBufferForPublication() {
    ensureOpen();
    return valueBuffer;
  }

  /**
   * Publication-boundary access for a zero-copy publisher; null for non-nullable layouts. Not part
   * of the public vector API.
   */
  MemoryOwner.Member validityBufferForPublication() {
    ensureOpen();
    return validityBuffer;
  }

  /**
   * Publication-boundary access to the int32 offset member of UTF-8, list, and dense-union vectors;
   * null for every other form. Not part of the public vector API.
   */
  MemoryOwner.Member offsetBufferForPublication() {
    ensureOpen();
    return offsetBuffer;
  }

  /**
   * Publication-boundary access to the table-ID member of internal-ID vectors; null for every other
   * form. Not part of the public vector API.
   */
  MemoryOwner.Member tableIdBufferForPublication() {
    ensureOpen();
    return tableIdBuffer;
  }

  /**
   * Publication-boundary access to the ID-offset member of internal-ID vectors; null for every
   * other form. Not part of the public vector API.
   */
  MemoryOwner.Member idOffsetBufferForPublication() {
    ensureOpen();
    return idOffsetBuffer;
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
   * little-endian bytes, low word first, as native {@code int128_t} and Arrow {@code decimal128}. A
   * {@code UINT128} value uses the same words, with an unsigned high word ({@code uint128_t}). An
   * {@code INTERVAL} value uses them too: the low word holds {@code months} and {@code days}, the
   * high word {@code micros}.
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

  /**
   * Whether the row is null; non-nullable layouts report no nulls. A dense-union row is null
   * exactly when the value it references in its active member is null.
   */
  public boolean isNull(int index) {
    ensureOpen();
    checkRowIndex(index);
    // A union's nullness is its parent validity bit; a valid union may reference a null member.
    return layout.nullable() && !Validity.isValid(validity, (long) base + index);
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
    nulls.markWritten(bit + 1);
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
    if (id == null) {
      throw new IllegalArgumentException("id");
    }
    setId(index, id.tableId(), id.offset());
  }

  /** {@link #setId(int, InternalId)} from its two components, without an object. */
  public void setId(int index, long tableId, long offset) {
    ensureOpen();
    requireInternalId();
    long row = base + checkRowIndex(index);
    tableIds.set(NativeLayouts.LE_LONG, row << 3, tableId);
    idOffsets.set(NativeLayouts.LE_LONG, row << 3, offset);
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
    nulls.markWritten(firstBit + rowCount);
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
    materializeUtf8(index + 1L);
    utf8Cursor = cursorEnd;
    // Keep the offsets monotonic: every row after the appended one reads as empty until it is
    // appended itself; entries already written past it are raised to the new cursor.
    writeOffset(index + 1, (int) utf8Cursor);
    raiseUtf8Tail(index + 2L);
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
    // index + rows <= capacity was checked above, so every offset entry read or written below is
    // inside the offsets segment; the loops use a local copy of it, and the JIT checks it once.
    MemorySegment ends = offsets;
    long reservedEnd = utf8ReservedEnd;
    long previous = utf8Cursor;
    for (int row = 1; row <= rows; row++) {
      long end = ends.get(NativeLayouts.LE_INT, ((long) index + row) << 2) & 0xFFFFFFFFL;
      if (end < previous || end > reservedEnd) {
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
    raiseUtf8Tail((long) index + rows + 1);
  }

  /**
   * Publishes the rows {@code [0, window)} of a sparse bulk append from row 0 after {@link
   * #reserveUtf8}: the producer wrote the bytes and end offsets of the {@code count} rows at the
   * ascending, unique {@code positions} only; every other row of the window becomes an empty value
   * here. Checks each written end offset against the one before and the reservation, then advances
   * the cursor as {@link #commitUtf8} does. One pass writes the gaps and reads only the written
   * entries, so a window with few written rows costs its row count in plain stores.
   *
   * @throws IllegalStateException if no reservation is open, a position is out of order, or an
   *     offset leaves the reservation
   */
  public void commitUtf8Sparse(int window, int[] positions, int count) {
    commitUtf8Sparse(0, window, positions, count);
  }

  /**
   * {@link #commitUtf8Sparse(int, int[], int)} for a reservation opened at the appendable row
   * {@code from} (see {@link #utf8AppendableAt}): publishes the rows {@code [from, window)}, every
   * position at or above {@code from}; the rows below {@code from} keep what earlier commits left.
   * The cost follows {@code window - from}, not the window.
   *
   * @throws IllegalStateException if no reservation is open, {@code from} is not appendable, a
   *     position is out of order or below {@code from}, or an offset leaves the reservation
   */
  public void commitUtf8Sparse(int from, int window, int[] positions, int count) {
    ensureOpen();
    requireUtf8();
    requireAppendableRow(from);
    if (utf8ReservedEnd < 0) {
      throw new IllegalStateException("commitUtf8Sparse without an open reserveUtf8");
    }
    if (from < 0 || window < from || window > capacity || count < 0 || count > window - from) {
      throw new IndexOutOfBoundsException(
          "UTF-8 sparse commit of "
              + count
              + " rows in the window ["
              + from
              + ", "
              + window
              + ") outside "
              + capacity);
    }
    MemorySegment ends = offsets;
    long reservedEnd = utf8ReservedEnd;
    long previous = utf8Cursor;
    int row = from;
    for (int i = 0; i < count; i++) {
      int position = positions[i];
      if (position < row || position >= window) {
        throw new IllegalStateException(
            "UTF-8 sparse position "
                + position
                + " is not ascending inside ["
                + row
                + ", "
                + window
                + ")");
      }
      int empty = (int) previous;
      for (; row < position; row++) {
        ends.set(NativeLayouts.LE_INT, ((long) row + 1) << 2, empty);
      }
      long end = ends.get(NativeLayouts.LE_INT, ((long) position + 1) << 2) & 0xFFFFFFFFL;
      if (end < previous || end > reservedEnd) {
        throw new IllegalStateException(
            "UTF-8 end offset "
                + end
                + " of row "
                + position
                + " is outside ["
                + previous
                + ", "
                + reservedEnd
                + "]");
      }
      previous = end;
      row = position + 1;
    }
    int last = (int) previous;
    for (; row < window; row++) {
      ends.set(NativeLayouts.LE_INT, ((long) row + 1) << 2, last);
    }
    utf8Cursor = previous;
    utf8ReservedEnd = -1;
    raiseUtf8Tail(window + 1L);
  }

  /**
   * After the entries below {@code from} were written up to the cursor: raises the written entries
   * from {@code from} on to the cursor and marks everything below {@code from} written.
   */
  private void raiseUtf8Tail(long from) {
    MemorySegment ends = offsets;
    int cursor = (int) utf8Cursor;
    long ready = Math.min(utf8Ready, capacity + 1L);
    for (long entry = from; entry < ready; entry++) {
      ends.set(NativeLayouts.LE_INT, entry << 2, cursor);
    }
    utf8Ready = Math.max(utf8Ready, from);
  }

  /** Writes the cursor into every unwritten UTF-8 offset entry below {@code entries}. */
  private void materializeUtf8(long entries) {
    long end = Math.min(entries, capacity + 1L);
    if (end <= utf8Ready) {
      return;
    }
    MemorySegment ends = offsets;
    int cursor = (int) utf8Cursor;
    for (long entry = utf8Ready; entry < end; entry++) {
      ends.set(NativeLayouts.LE_INT, entry << 2, cursor);
    }
    utf8Ready = end;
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

  /**
   * Whether a UTF-8 bulk append may start at {@code row}: the allocating vector at base zero with
   * no open reservation, where {@code row} and every row after it are empty at the append cursor.
   * The rows below keep their values, so a producer whose positions ascend across batches may
   * append after the previous batch instead of resetting and rewriting the window from row 0.
   */
  public boolean utf8AppendableAt(int row) {
    ensureOpen();
    requireUtf8();
    return !slice
        && base == 0
        && utf8ReservedEnd < 0
        && row >= 0
        && row <= capacity
        && readOffset(row) == utf8Cursor;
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
      // The data region starts empty, so its first allocation replaces nothing and is no growth.
      newOwner =
          value.byteSize() == 0
              ? MemoryOwner.allocate(
                  VectorAllocators.allocator(),
                  grown,
                  MemoryPurpose.AUXILIARY,
                  growthGovernor(),
                  scope)
              : MemoryOwner.allocateGrown(
                  VectorAllocators.allocator(),
                  grown,
                  MemoryPurpose.AUXILIARY,
                  growthGovernor(),
                  scope);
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
    this.coveredRows = scalarCoveredRows();
    previousLease.close();
    previousOwner.close();
  }

  /**
   * Grows this child-domain vector in place to {@code newCapacity} rows: tied struct and fixed-list
   * children first, then this vector's own fixed buffers, transactionally. Existing rows are
   * copied, new validity rows start valid, and new list and UTF-8 offset entries repeat the
   * terminal offset, so every new row reads as empty. The UTF-8 data region is kept as is. Old
   * owners close after the swap, deferring physical release while a slice still leases them.
   */
  private void growTo(int newCapacity) {
    if (newCapacity <= capacity) {
      return;
    }
    if (borrowedBuffers) {
      throw new IllegalStateException(
          "a vector over borrowed chunk members keeps its fixed row capacity " + capacity);
    }
    switch (layout.form()) {
      case STRUCT -> {
        for (ValueVector child : children) {
          child.growTo(newCapacity);
        }
      }
      case FIXED_LIST -> children[0].growTo(layout.childCapacity(0, newCapacity, 0));
      case BOOLEAN, FIXED_WIDTH, UTF8, INTERNAL_ID, LIST, DENSE_UNION, UNSUPPORTED -> {}
    }
    long[] main = mainBytes(layout, newCapacity);
    long newValidityBytes = layout.nullable() ? validityBytes(layout, newCapacity) : -1;
    long[] all = newValidityBytes >= 0 ? append(main, newValidityBytes) : main;
    if (all.length == 0) {
      capacity = newCapacity;
      return;
    }
    List<MemoryOwner> created = new ArrayList<>(3);
    List<BufferLease> newLeases = new ArrayList<>(3);
    MemoryOwner.Member[] members;
    MemorySegment[] segments = new MemorySegment[all.length];
    try {
      members =
          all.length > 1 && MemorySizes.groupFits(all)
              ? group(all, mainPurpose(layout), growthGovernor(), scope, created, true)
              : separateWithValidity(main, newValidityBytes, created);
      for (int i = 0; i < members.length; i++) {
        BufferLease lease = null;
        for (int j = 0; j < i; j++) {
          if (members[j].owner() == members[i].owner()) {
            lease = newLeases.get(j);
          }
        }
        if (lease == null) {
          lease = members[i].owner().lease();
        }
        newLeases.add(lease);
        segments[i] = segmentOf(members[i], lease);
        VectorAllocators.zero(segments[i]);
      }
    } catch (RuntimeException | Error failure) {
      closeDistinct(newLeases);
      for (int i = created.size() - 1; i >= 0; i--) {
        created.get(i).close();
      }
      throw failure;
    }
    int oldCapacity = capacity;
    long copied = 0;
    List<BufferLease> oldLeases = new ArrayList<>(4);
    List<MemoryOwner> oldOwners = new ArrayList<>(4);
    switch (layout.form()) {
      case FIXED_WIDTH, BOOLEAN -> {
        copied += copyPrefix(value, segments[0], layout.domainDataBytes(oldCapacity));
        retire(valueBuffer, valueLease, oldLeases, oldOwners);
        valueBuffer = members[0];
        valueLease = newLeases.get(0);
        value = segments[0];
      }
      case UTF8, LIST -> {
        copied += copyPrefix(offsets, segments[0], layout.domainOffsetBytes(oldCapacity));
        int terminal = segments[0].get(NativeLayouts.LE_INT, (long) oldCapacity << 2);
        for (long entry = oldCapacity + 1L; entry <= newCapacity; entry++) {
          segments[0].set(NativeLayouts.LE_INT, entry << 2, terminal);
        }
        retire(offsetBuffer, offsetLease, oldLeases, oldOwners);
        offsetBuffer = members[0];
        offsetLease = newLeases.get(0);
        offsets = segments[0];
      }
      case INTERNAL_ID -> {
        copied += copyPrefix(tableIds, segments[0], layout.domainIdBytes(oldCapacity));
        copied += copyPrefix(idOffsets, segments[1], layout.domainIdBytes(oldCapacity));
        retire(tableIdBuffer, tableIdLease, oldLeases, oldOwners);
        retire(idOffsetBuffer, idOffsetLease, oldLeases, oldOwners);
        tableIdBuffer = members[0];
        tableIdLease = newLeases.get(0);
        tableIds = segments[0];
        idOffsetBuffer = members[1];
        idOffsetLease = newLeases.get(1);
        idOffsets = segments[1];
      }
      case DENSE_UNION -> {
        copied += copyPrefix(value, segments[0], layout.domainDataBytes(oldCapacity));
        copied += copyPrefix(offsets, segments[1], layout.domainOffsetBytes(oldCapacity));
        retire(valueBuffer, valueLease, oldLeases, oldOwners);
        retire(offsetBuffer, offsetLease, oldLeases, oldOwners);
        valueBuffer = members[0];
        valueLease = newLeases.get(0);
        value = segments[0];
        offsetBuffer = members[1];
        offsetLease = newLeases.get(1);
        offsets = segments[1];
      }
      case FIXED_LIST, STRUCT -> {}
      case UNSUPPORTED -> throw new AssertionError("unsupported layouts are never constructed");
    }
    if (newValidityBytes >= 0) {
      MemorySegment grown = segments[main.length];
      copied += copyPrefix(validity, grown, layout.domainValidityBytes(oldCapacity));
      Validity.fillRange(grown, oldCapacity, newCapacity, true);
      Validity.clearPublicationTail(grown, newCapacity, grown.byteSize() << 3);
      retire(validityBuffer, validityLease, oldLeases, oldOwners);
      validityBuffer = members[main.length];
      validityLease = newLeases.get(main.length);
      validity = grown;
      nulls.markValid(oldCapacity, newCapacity);
      nulls.markWritten(newCapacity);
    }
    capacity = newCapacity;
    coveredRows = scalarCoveredRows();
    metrics.recordCopy(CopyReason.GROW, copied);
    metrics.recordResize();
    closeDistinct(oldLeases);
    for (MemoryOwner owner : oldOwners) {
      owner.close();
    }
  }

  private MemoryOwner.Member[] separateWithValidity(
      long[] main, long validityBytes, List<MemoryOwner> created) {
    MemoryOwner.Member[] mainMembers =
        main.length > 1 && MemorySizes.groupFits(main)
            ? group(main, mainPurpose(layout), growthGovernor(), scope, created, true)
            : separate(main, mainPurpose(layout), growthGovernor(), scope, created, true);
    if (validityBytes < 0) {
      return mainMembers;
    }
    MemoryOwner.Member[] members = Arrays.copyOf(mainMembers, main.length + 1);
    members[main.length] =
        separate(
            new long[] {validityBytes},
            MemoryPurpose.VALIDITY,
            growthGovernor(),
            scope,
            created,
            true)[0];
    return members;
  }

  private static long copyPrefix(MemorySegment from, MemorySegment to, long bytes) {
    long length = Math.min(bytes, Math.min(from.byteSize(), to.byteSize()));
    MemorySegment.copy(from, 0, to, 0, length);
    return length;
  }

  private static void retire(
      MemoryOwner.Member member,
      BufferLease lease,
      List<BufferLease> leases,
      List<MemoryOwner> owners) {
    if (lease != null && !leases.contains(lease)) {
      leases.add(lease);
    }
    if (member != null && !owners.contains(member.owner())) {
      owners.add(member.owner());
    }
  }

  private static void closeDistinct(List<BufferLease> leases) {
    for (int i = 0; i < leases.size(); i++) {
      BufferLease lease = leases.get(i);
      boolean earlier = false;
      for (int j = 0; j < i; j++) {
        earlier |= leases.get(j) == lease;
      }
      if (!earlier) {
        lease.close();
      }
    }
  }

  private long readOffset(long index) {
    if (index >= utf8Ready) {
      return utf8Cursor;
    }
    return offsets.get(NativeLayouts.LE_INT, MemorySizes.checkedMultiply(index, 4L)) & 0xFFFFFFFFL;
  }

  private void writeOffset(long index, int value) {
    offsets.set(NativeLayouts.LE_INT, MemorySizes.checkedMultiply(index, 4L), value);
  }

  /**
   * A zero-copy view over {@code [fromRow, fromRow + rowCount)} of this vector: fresh leases from
   * the same owners, an adjusted base, and no copied bytes. Slices of slices accumulate their bit
   * and byte offsets. A nested slice retains its children: struct children are sliced at the same
   * rows, a fixed-list child at the rows scaled by the list size, and list and union children keep
   * their whole retained domains, so parent offsets stay valid. Closing the original leaves the
   * slice readable until it closes.
   */
  public ValueVector slice(int fromRow, int rowCount) {
    ensureOpen();
    if (fromRow < 0
        || rowCount < 0
        || MemorySizes.checkedAdd((long) fromRow, (long) rowCount) > capacity) {
      throw new IndexOutOfBoundsException(
          "slice [" + fromRow + ", " + (fromRow + rowCount) + ") outside the capacity " + capacity);
    }
    if (layout.form() == VectorLayout.Form.UTF8) {
      // The slice reads the shared segment directly, so every entry is written first.
      materializeUtf8(capacity + 1L);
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
            nulls,
            children.length == 0 ? NO_CHILDREN : new ValueVector[children.length]);
    try {
      sliced.leaseAndCache();
      for (int i = 0; i < children.length; i++) {
        ValueVector child = children[i];
        sliced.children[i] =
            switch (layout.form()) {
              case STRUCT -> child.slice(fromRow, rowCount);
              case FIXED_LIST ->
                  child.slice(fromRow * layout.listSize(), rowCount * layout.listSize());
              case LIST, DENSE_UNION -> child.retainedDomain();
              case BOOLEAN, FIXED_WIDTH, UTF8, INTERNAL_ID, UNSUPPORTED ->
                  throw new AssertionError("scalar layouts have no children");
            };
      }
    } catch (RuntimeException | Error failure) {
      sliced.closeLeases();
      for (ValueVector child : sliced.children) {
        if (child != null) {
          child.close();
        }
      }
      throw failure;
    }
    sliced.poolGuard = this.poolGuard;
    sliced.poolGeneration = this.poolGeneration;
    sliced.base = this.base + fromRow;
    sliced.count = rowCount;
    // The auxiliary view is a view: a sliced UTF-8 vector reports the live cursor of the shared
    // offsets it was sliced from, not a synthetic zero.
    sliced.utf8Cursor = this.utf8Cursor;
    sliced.utf8Ready = Long.MAX_VALUE;
    return sliced;
  }

  /**
   * A zero-copy slice of this independent child domain that keeps its exact window, so the parent's
   * offsets address the same rows.
   */
  private ValueVector retainedDomain() {
    ValueVector retained = slice(0, capacity);
    retained.base = base;
    retained.count = count;
    return retained;
  }

  /**
   * Restores the reusable output state: all-valid validity with a cleared publication tail, base
   * and count back to zero, for UTF-8 a zero cursor with all offsets cleared, for lists zero
   * offsets (every row an empty list), and for unions zero type IDs and offsets; every child is
   * reset the same way, so no level exposes the previous batch. Data bytes are not zeroed; lengths
   * and validity make stale bytes unreachable. Only the allocating vector may be reset: a slice is
   * a shared read-side window, and resetting one would rewrite the parent's validity and offsets.
   */
  public void resetForReuse() {
    ensureOpen();
    if (slice) {
      throw new IllegalStateException(
          "a sliced vector shares its parent's buffers; reset the allocating vector instead");
    }
    resetRows(capacity);
    for (ValueVector child : children) {
      child.resetForReuse();
    }
  }

  /**
   * The batch reset of {@link DataChunk#reset(int)}: like {@link #resetForReuse()} followed by
   * clearing validity from {@code rowCount}, in time proportional to {@code rowCount} and to the
   * validity bits written since the last reset rather than to the capacity: bits {@code [0,
   * rowCount)} become valid and every bit above is zero. Struct and fixed-list children are reset
   * at the same rows; list and union children as {@link #resetForReuse()} does.
   *
   * @throws IllegalStateException for a slice
   * @throws IndexOutOfBoundsException if {@code rowCount} is outside {@code [0, capacity]}
   */
  public void resetForBatch(int rowCount) {
    ensureOpen();
    if (rowCount < 0 || rowCount > capacity) {
      throw new IndexOutOfBoundsException(
          "batch reset of " + rowCount + " rows outside the capacity " + capacity);
    }
    if (slice) {
      throw new IllegalStateException(
          "a sliced vector shares its parent's buffers; reset the allocating vector instead");
    }
    resetRows(rowCount);
    switch (layout.form()) {
      case STRUCT -> {
        for (ValueVector child : children) {
          child.resetForBatch(rowCount);
        }
      }
      case FIXED_LIST -> children[0].resetForBatch(rowCount * layout.listSize());
      case LIST, DENSE_UNION -> {
        for (ValueVector child : children) {
          child.resetForReuse();
        }
      }
      case BOOLEAN, FIXED_WIDTH, UTF8, INTERNAL_ID, UNSUPPORTED -> {}
    }
  }

  /**
   * Resets this vector's own window, validity and offsets: validity bits {@code [0, validRows)}
   * valid and every bit above zero, the window empty. Only bits below the dirty end can be one, so
   * the bits from {@code validRows} up to it are cleared and nothing above.
   */
  private void resetRows(int validRows) {
    base = 0;
    count = 0;
    if (layout.nullable()) {
      Validity.fillRange(validity, 0, validRows, true);
      clearValidityBits(validRows);
      nulls.dirtyEnd = validRows;
    }
    nulls.mayHaveNulls = false;
    nulls.allValidEnd = validRows;
    switch (layout.form()) {
      case UTF8 -> {
        // Every entry now reads as the zero cursor; materializeUtf8 writes them when exposed.
        utf8Cursor = 0;
        utf8Ready = 0;
        utf8ReservedEnd = -1;
      }
      case LIST -> offsets.fill((byte) 0);
      case DENSE_UNION -> {
        value.fill((byte) 0);
        offsets.fill((byte) 0);
      }
      case BOOLEAN, FIXED_WIDTH, INTERNAL_ID, FIXED_LIST, STRUCT, UNSUPPORTED -> {}
    }
  }

  /** Zeroes validity bits from {@code fromBit} up to the dirty end and lowers the dirty end. */
  private void clearValidityBits(long fromBit) {
    long end = Math.min(nulls.dirtyEnd, validity.byteSize() << 3);
    if (fromBit < end) {
      Validity.fillRange(validity, fromBit, end, false);
      nulls.dirtyEnd = fromBit;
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
    for (int i = children.length - 1; i >= 0; i--) {
      if (children[i] != null) {
        children[i].close();
      }
    }
  }

  /**
   * Closes a parentless child-domain vector, such as a materialized nested store, and releases its
   * whole tree's owners now instead of at scope close: a store discarded mid-query (a top-k
   * reduction, a released partition) returns its bytes immediately. Physical release still waits
   * for any foreign lease or publication retain. Idempotent.
   *
   * @throws IllegalStateException for batch vectors, slices, and children
   */
  public void closeAndReleaseStorage() {
    if (state != null || slice || adoptedAsChild) {
      throw new IllegalStateException(
          "only a parentless child-domain vector releases its own storage");
    }
    close();
    closeOwners();
  }

  /**
   * The allocated bytes of this vector tree's buffers: every validity, value, offset, internal-ID,
   * and grown UTF-8 data region of every node. Diagnostics and memory accounting only.
   */
  public long allocatedTreeBytes() {
    ensureOpen();
    long total = 0;
    for (MemorySegment segment :
        new MemorySegment[] {value, validity, offsets, tableIds, idOffsets}) {
      if (segment != null) {
        total = MemorySizes.checkedAdd(total, segment.byteSize());
      }
    }
    for (ValueVector child : children) {
      total = MemorySizes.checkedAdd(total, child.allocatedTreeBytes());
    }
    return total;
  }

  /**
   * The governed bytes of the owners this vector tree holds, each distinct owner once at its
   * allocated size: unlike {@link #allocatedTreeBytes}, this includes an owner's rounding beyond
   * its members and excludes members borrowed from a lender, such as a hash-table chunk's slices. A
   * retired owner whose release a slice still defers is not counted. Memory accounting only.
   */
  public long ownedTreeBytes() {
    ensureOpen();
    long total = 0;
    if (borrowedBuffers) {
      // Over borrowed members only the UTF-8 data region is this vector's own; see closeOwners.
      if (layout.form() == VectorLayout.Form.UTF8) {
        total = valueBuffer.owner().size();
      }
    } else {
      // Buffers of one vector may share a group owner; vectors never share one.
      total = ownerBytes(valueBuffer, total, null, null, null, null);
      total = ownerBytes(validityBuffer, total, valueBuffer, null, null, null);
      total = ownerBytes(offsetBuffer, total, valueBuffer, validityBuffer, null, null);
      total = ownerBytes(tableIdBuffer, total, valueBuffer, validityBuffer, offsetBuffer, null);
      total =
          ownerBytes(
              idOffsetBuffer, total, valueBuffer, validityBuffer, offsetBuffer, tableIdBuffer);
    }
    for (ValueVector child : children) {
      total = MemorySizes.checkedAdd(total, child.ownedTreeBytes());
    }
    return total;
  }

  private static long ownerBytes(
      MemoryOwner.Member member,
      long total,
      MemoryOwner.Member a,
      MemoryOwner.Member b,
      MemoryOwner.Member c,
      MemoryOwner.Member d) {
    if (member == null
        || sameOwner(member, a)
        || sameOwner(member, b)
        || sameOwner(member, c)
        || sameOwner(member, d)) {
      return total;
    }
    return MemorySizes.checkedAdd(total, member.owner().size());
  }

  private static boolean sameOwner(MemoryOwner.Member member, MemoryOwner.Member other) {
    return other != null && other.owner() == member.owner();
  }

  /** Whether {@link #close()} has won; closed vectors reject every access. */
  public boolean isClosed() {
    return closed;
  }

  private void closeLeases() {
    coveredRows = 0;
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
    zeroUnlessRegionZeroed(value, valueBuffer);
    zeroUnlessRegionZeroed(offsets, offsetBuffer);
    zeroUnlessRegionZeroed(tableIds, tableIdBuffer);
    zeroUnlessRegionZeroed(idOffsets, idOffsetBuffer);
  }

  /**
   * Zeroes a fresh buffer, except one this vector allocated as an execution-region member: the
   * region zeroes every member when it hands it out, so a second fill only repeats it. Borrowed
   * members come from the caller and are always zeroed.
   */
  private void zeroUnlessRegionZeroed(MemorySegment segment, MemoryOwner.Member buffer) {
    if (segment == null) {
      return;
    }
    if (!borrowedBuffers && buffer.owner().isRegionMember()) {
      return;
    }
    VectorAllocators.zero(segment);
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
    coveredRows = scalarCoveredRows();
  }

  /** The row end the scalar buffers of this layout cover; 0 for UTF-8 and nested layouts. */
  private long scalarCoveredRows() {
    long rows =
        switch (layout.form()) {
          case FIXED_WIDTH -> value == null ? 0 : value.byteSize() / layout.byteWidth();
          case BOOLEAN -> value == null ? 0 : value.byteSize() << 3;
          case INTERNAL_ID ->
              tableIds == null || idOffsets == null
                  ? 0
                  : Math.min(tableIds.byteSize(), idOffsets.byteSize()) >>> 3;
          case UTF8, LIST, FIXED_LIST, STRUCT, DENSE_UNION, UNSUPPORTED -> 0;
        };
    if (layout.nullable()) {
      rows = validity == null ? 0 : Math.min(rows, validity.byteSize() << 3);
    }
    return rows;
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

  private MemoryGovernor growthGovernor() {
    return growthGovernor != null ? growthGovernor : governor;
  }

  /**
   * Makes this vector and its children allocate every buffer they grow from {@code
   * executionGovernor} until the next call; {@code null} returns growth to the vector's own
   * governor. Used for vectors of statement-retained chunks only.
   */
  public void growThrough(MemoryGovernor executionGovernor) {
    growthGovernor = executionGovernor;
    for (ValueVector child : children) {
      child.growThrough(executionGovernor);
    }
  }

  /**
   * Whether every buffer of this vector and its children is reserved under {@code owner}: false
   * once a buffer grew through another governor, or when it was allocated under one.
   */
  public boolean ownedBy(MemoryGovernor owner) {
    MemoryOwner.Member[] buffers = {
      valueBuffer, validityBuffer, offsetBuffer, tableIdBuffer, idOffsetBuffer
    };
    for (MemoryOwner.Member buffer : buffers) {
      if (buffer != null && buffer.owner().governor() != owner) {
        return false;
      }
    }
    for (ValueVector child : children) {
      if (!child.ownedBy(owner)) {
        return false;
      }
    }
    return true;
  }

  /**
   * Allocates {@code bytes} of UTF-8 data under the vector's own governor while its data region is
   * still empty, so a statement-retained vector serves small strings without growing (change
   * 135.9). Does nothing for other layouts or a data region that is already allocated.
   */
  public void presizeUtf8Data(long bytes) {
    ensureOpen();
    if (layout.form() != VectorLayout.Form.UTF8 || value.byteSize() != 0 || slice) {
      return;
    }
    ensureDataCapacity(bytes);
  }

  private static MemoryOwner.Member whole(MemoryOwner owner) {
    return new MemoryOwner.Member(owner, 0, owner.size());
  }

  /**
   * One owner per buffer of {@code sizes}, each a whole-allocation member; {@code grown} marks the
   * replacement of buffers that grew (see {@link MemoryOwner#allocateGrown}).
   */
  private static MemoryOwner.Member[] separate(
      long[] sizes,
      MemoryPurpose purpose,
      MemoryGovernor governor,
      MemoryScope scope,
      List<MemoryOwner> created,
      boolean grown) {
    MemoryOwner.Member[] members = new MemoryOwner.Member[sizes.length];
    for (int i = 0; i < sizes.length; i++) {
      MemoryOwner owner = newOwner(purpose, sizes[i], governor, scope, grown);
      created.add(owner);
      members[i] = whole(owner);
    }
    return members;
  }

  /**
   * One owner for all buffers of {@code sizes}, laid out by {@link MemorySizes#groupOffsets};
   * {@code grown} marks the replacement of buffers that grew.
   */
  private static MemoryOwner.Member[] group(
      long[] sizes,
      MemoryPurpose purpose,
      MemoryGovernor governor,
      MemoryScope scope,
      List<MemoryOwner> created,
      boolean grown) {
    long[] offsets = MemorySizes.groupOffsets(sizes);
    MemoryOwner owner = newOwner(purpose, offsets[sizes.length], governor, scope, grown);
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
    for (ValueVector child : children) {
      child.attachPoolGuard(guard, generation);
    }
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
    this.coveredRows = source.coveredRows;
    this.nulls = source.nulls;
    this.utf8Cursor = source.utf8Cursor;
    this.utf8Ready = source.utf8Ready;
    this.unionScratch = source.unionScratch;
    // Shared: the source shell is stale once this borrow shell exists.
    this.viewChildren = source.viewChildren;
    this.adoptedAsChild = source.adoptedAsChild;
    this.borrowedBuffers = source.borrowedBuffers;
    this.poolGuard = guard;
    this.poolGeneration = generation;
    // The slot's schema-sized child container is reused across borrows: each borrow refills it
    // with fresh generation-checked child shells, so no array is allocated per acquisition. The
    // stale source shell fails every accessor before it could reach the refilled container, and
    // child references saved from an earlier borrow keep their own stale shells.
    this.children = source.children;
    for (int i = 0; i < children.length; i++) {
      ValueVector previous = children[i];
      ValueVector shell = new ValueVector(previous, guard, generation);
      // Child shells keep their window: an independent child domain's base and count are its own
      // state, reset by the pool like every other level.
      shell.base = previous.base;
      shell.count = previous.count;
      children[i] = shell;
    }
  }

  /** The child container itself, for pool reuse checks in tests; not a public accessor. */
  ValueVector[] childContainer() {
    return children;
  }

  /**
   * Whether any of this vector's owners carries authority beyond this shell's own single lease per
   * owner - a publication retain, a consumer lease, or a slice taken during the batch. The pool's
   * return path uses this to discard a slot instead of reusing storage that foreign authority still
   * aliases.
   */
  boolean hasExtraAuthority() {
    if (extraAuthority(valueBuffer)
        || extraAuthority(validityBuffer)
        || extraAuthority(offsetBuffer)
        || extraAuthority(tableIdBuffer)
        || extraAuthority(idOffsetBuffer)) {
      return true;
    }
    for (ValueVector child : children) {
      if (child.hasExtraAuthority()) {
        return true;
      }
    }
    return false;
  }

  /**
   * The bytes this vector tree currently holds in data regions that can grow or that a pool retains
   * per slot: fixed data, Boolean bitmaps, the grown UTF-8 data region, union type IDs, and the
   * offsets of lists and unions, summed over every descendant. Used for pool retention ceilings, so
   * an oversized child store discards its slot.
   */
  long retainedDataBytes() {
    if (closed) {
      return 0;
    }
    long total =
        switch (layout.form()) {
          case FIXED_WIDTH, BOOLEAN, UTF8, DENSE_UNION -> value.byteSize();
          case INTERNAL_ID, FIXED_LIST, STRUCT -> 0L;
          case LIST -> offsets.byteSize();
          case UNSUPPORTED -> throw new AssertionError("unsupported layouts are never constructed");
        };
    if (layout.form() == VectorLayout.Form.DENSE_UNION) {
      total = MemorySizes.checkedAdd(total, offsets.byteSize());
    }
    for (ValueVector child : children) {
      total = MemorySizes.checkedAdd(total, child.retainedDataBytes());
    }
    return total;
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
      MemoryPurpose purpose,
      long bytes,
      MemoryGovernor governor,
      MemoryScope scope,
      boolean grown) {
    long allocationBytes = VectorAllocators.allocationBytes(bytes);
    return grown
        ? MemoryOwner.allocateGrown(
            VectorAllocators.allocator(), allocationBytes, purpose, governor, scope)
        : MemoryOwner.allocate(
            VectorAllocators.allocator(), allocationBytes, purpose, governor, scope);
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
