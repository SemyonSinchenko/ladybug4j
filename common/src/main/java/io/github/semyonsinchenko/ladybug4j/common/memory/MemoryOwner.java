package io.github.semyonsinchenko.ladybug4j.common.memory;

import io.github.semyonsinchenko.ladybug4j.common.memory.internal.ArrowSegments;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.arrow.memory.ArrowBuf;
import org.apache.arrow.memory.BufferAllocator;

/**
 * The one owning abstraction for every production native buffer. An owner holds the root Arrow
 * reference of exactly one allocation and hands out independently retainable {@link BufferLease}
 * handles; it never accepts an arbitrary public deallocator, so two libraries can never both
 * believe they own the same bytes. Additional backing kinds enter through audited factories in the
 * memory layer, not through this public surface.
 *
 * <p>State machine: {@code OPEN -> CLOSING -> RELEASED}. {@link #close()} is idempotent, rejects
 * new leases, and releases only the root reference; physical release is deferred until the final
 * retained lease or publication retain closes, whichever closes last. All transitions synchronize
 * on one owner state, so no lease or publication retain can be created after closure wins and every
 * allocation is physically released exactly once. Zero-length allocations are owned normally and
 * hand out the native zero-length {@link java.lang.foreign.MemorySegment#NULL}.
 *
 * <p>Segment scoping follows the governor's {@link SegmentLifetimeMode}. In {@code OWNER} mode the
 * owner creates one shared arena and one bounded segment at allocation or adoption, and every lease
 * shares that segment; in {@code CHECKED_LEASE} mode every lease gets its own arena. In both modes
 * the arena that scopes a segment closes before the last Arrow reference keeping the bytes alive is
 * dropped, so no saved segment can read released memory, and leases take their own Arrow reference,
 * so Arrow reference counts stay authoritative.
 *
 * <p>In {@code EXECUTION_REGION} mode most allocations become region members: the owner holds no
 * Arrow buffer, its segment is a slice of an {@link ExecutionRegion} chunk scoped to the execution
 * arena, and its leases take no Arrow reference, because the region's chunk keeps the bytes alive
 * until the execution ends. The owner's state machine, lease counts, leak reports and counters are
 * unchanged; "physical release" of a member only marks its bytes closed-but-unreleased, and the
 * region releases them after its arena closes. A region member cannot be published or transferred
 * to a result. Allocations the region excludes ({@link RegionFallback}) are ordinary owners with an
 * arena of their own.
 *
 * <p>Lifetime: owners live inside exactly one {@link MemoryScope}, for query, worker, batch, pool,
 * sink, page-pin, or result lifetimes.
 */
public final class MemoryOwner implements AutoCloseable {

  private static final AtomicLong NEXT_ALLOCATION_ID = new AtomicLong(1);

  /**
   * One member of a buffer group: the range {@code [offset, offset + bytes)} of {@code owner}'s
   * allocation, laid out by {@link MemorySizes#groupOffsets}. A group is an ordinary owner whose
   * members are allocated, scoped, and released together; the owner's lease count and Arrow's
   * reference count stay the only authorities. In an execution region the group's allocation is one
   * region slice. A member's user holds a lease on the group owner and reads and writes only
   * through {@link #segment}, so a saved member segment fails like any other segment of the owner:
   * after the group's physical release, or after the execution ends for a group in an execution
   * region.
   */
  public record Member(MemoryOwner owner, long offset, long bytes) {

    public Member {
      if (owner == null) {
        throw new IllegalArgumentException("owner");
      }
      if (offset < 0 || bytes < 0 || offset > owner.size() - bytes) {
        throw new IndexOutOfBoundsException(
            "group member ["
                + offset
                + ", +"
                + bytes
                + ") out of bounds for allocation "
                + owner.allocationId()
                + " of "
                + owner.size()
                + " bytes");
      }
    }

    /**
     * The member's bounded segment through {@code lease}, a lease on this member's owner.
     *
     * @throws IllegalArgumentException if {@code lease} belongs to another allocation
     * @throws IllegalStateException if the lease has closed
     */
    public MemorySegment segment(BufferLease lease) {
      if (lease.allocationId() != owner.allocationId()) {
        throw new IllegalArgumentException(
            "lease of allocation "
                + lease.allocationId()
                + " is not a lease on group allocation "
                + owner.allocationId());
      }
      return lease.slice(offset, bytes);
    }

    /**
     * A read-only Arrow view of exactly this member's range through {@code retain}, a publication
     * retain of this member's owner; see {@link PublicationRetain#exportView}. The group stays
     * alive and accounted until the retain closes.
     *
     * @throws IllegalArgumentException if {@code retain} belongs to another allocation
     */
    public ArrowBuf exportView(
        PublicationRetain retain, BufferAllocator allocator, Runnable onRelease) {
      if (retain.allocationId() != owner.allocationId()) {
        throw new IllegalArgumentException(
            "publication retain of allocation "
                + retain.allocationId()
                + " is not a retain on group allocation "
                + owner.allocationId());
      }
      return retain.exportView(allocator, offset, bytes, onRelease);
    }
  }

  private final long allocationId = NEXT_ALLOCATION_ID.getAndIncrement();
  private final MemoryPurpose purpose;
  private final long size;
  private final MemoryGovernor governor;

  /** The root Arrow reference; {@code null} for an execution-region member. */
  private final ArrowBuf buffer;

  /** The execution region this owner is a member of; {@code null} for an ordinary owner. */
  private final ExecutionRegion region;

  /** The shared arena of {@code OWNER} mode; {@code null} when closed, empty, or checked mode. */
  private Arena ownerArena;

  /**
   * The shared segment of {@code OWNER} mode, of region members, and of empty allocations; else
   * {@code null}.
   */
  private final MemorySegment sharedSegment;

  /** Outstanding {@link BufferLease} and {@link PublicationRetain} authority on this allocation. */
  private int activeLeases;

  private boolean closed;
  private boolean released;
  private volatile MemoryScope scope;

  /** This owner's slot in its scope's resident table; guarded by that scope's monitor. */
  int scopeSlot = -1;

  private MemoryOwner(
      ArrowBuf buffer,
      ExecutionRegion region,
      long size,
      MemoryPurpose purpose,
      MemoryGovernor governor,
      MemoryScope scope,
      Arena ownerArena,
      MemorySegment sharedSegment) {
    this.buffer = buffer;
    this.region = region;
    this.purpose = purpose;
    this.size = size;
    this.governor = governor;
    this.scope = scope;
    this.ownerArena = ownerArena;
    this.sharedSegment = sharedSegment;
  }

  /**
   * Creates the owner of {@code buffer}, whose {@code accountedBytes} the governor already counts
   * as live, and registers it in {@code scope}. On failure the buffer is closed and its bytes are
   * released before the failure is rethrown, except when the owner arena itself fails to close: the
   * buffer and its accounting are then deliberately leaked, because dropping the bytes under a
   * still-open arena would let a segment read released memory.
   */
  private static MemoryOwner open(
      ArrowBuf buffer,
      MemoryPurpose purpose,
      MemoryGovernor governor,
      MemoryScope scope,
      long accountedBytes) {
    Arena arena = null;
    try {
      MemorySegment sharedSegment = null;
      if (buffer.capacity() == 0) {
        sharedSegment = ArrowSegments.boundedSegment(buffer, null);
      } else if (governor.segmentLifetimeMode() != SegmentLifetimeMode.CHECKED_LEASE) {
        arena = Arena.ofShared();
        governor.metrics().recordArenaCreated();
        sharedSegment = ArrowSegments.boundedSegment(buffer, arena);
      }
      MemoryOwner owner =
          new MemoryOwner(
              buffer, null, buffer.capacity(), purpose, governor, scope, arena, sharedSegment);
      scope.register(owner);
      return owner;
    } catch (RuntimeException | Error failure) {
      if (arena != null) {
        try {
          arena.close();
          governor.metrics().recordArenaClosed();
        } catch (RuntimeException | Error arenaFailure) {
          failure.addSuppressed(arenaFailure);
          throw failure;
        }
      }
      try {
        buffer.close();
      } finally {
        governor.releaseAllocation(accountedBytes);
      }
      throw failure;
    }
  }

  /**
   * Allocates {@code size} bytes from {@code allocator}, reserving the complete rounded target from
   * the governor first, so Arrow's rounding overhead can never push live bytes past the hard limit.
   * The target is the capacity {@code allocator}'s own rounding policy returns for {@code size}: a
   * power of two below its chunk size, the request itself at or above it. A buffer whose capacity
   * differs from the target fails deterministically with {@link IllegalStateException}. A failed
   * allocation or a scope registration failure rolls the reservation, the accounting, and the
   * buffer back and rethrows; the caller keeps no bytes and no reservation.
   */
  public static MemoryOwner allocate(
      BufferAllocator allocator,
      long size,
      MemoryPurpose purpose,
      MemoryGovernor governor,
      MemoryScope scope) {
    return allocate(allocator, size, purpose, governor, null, scope);
  }

  /**
   * Allocates like {@link #allocate(BufferAllocator, long, MemoryPurpose, MemoryGovernor,
   * MemoryScope)}, admitting the reservation through the calling worker's {@code credit} instead of
   * the governor's shared total when {@code credit} is not {@code null}. The credit must draw on
   * {@code governor}. Rollback and physical release return bytes to the governor directly.
   */
  public static MemoryOwner allocate(
      BufferAllocator allocator,
      long size,
      MemoryPurpose purpose,
      MemoryGovernor governor,
      WorkerMemoryCredit credit,
      MemoryScope scope) {
    return allocate(allocator, size, purpose, governor, credit, scope, false);
  }

  /**
   * Allocates like {@link #allocate(BufferAllocator, long, MemoryPurpose, MemoryGovernor,
   * MemoryScope)} the replacement of a buffer that grew. Under an {@code EXECUTION_REGION} governor
   * a replacement of at least {@link ExecutionRegion#growthThresholdBytes()} gets an owner arena of
   * its own ({@link RegionFallback#GROWTH}), so geometric growth of a large buffer never pins its
   * replaced buffers until the execution ends; a smaller replacement is a region member.
   */
  public static MemoryOwner allocateGrown(
      BufferAllocator allocator,
      long size,
      MemoryPurpose purpose,
      MemoryGovernor governor,
      MemoryScope scope) {
    return allocate(allocator, size, purpose, governor, null, scope, true);
  }

  private static MemoryOwner allocate(
      BufferAllocator allocator,
      long size,
      MemoryPurpose purpose,
      MemoryGovernor governor,
      WorkerMemoryCredit credit,
      MemoryScope scope,
      boolean grown) {
    if (size < 0) {
      throw new IllegalArgumentException("negative allocation size: " + size);
    }
    if (credit != null && credit.governor() != governor) {
      throw new IllegalArgumentException("worker credit draws on a different governor");
    }
    long target = size == 0 ? 0 : allocator.getRoundingPolicy().getRoundedSize(size);
    ExecutionRegion region = governor.region();
    if (region != null && target > 0) {
      RegionFallback fallback = region.fallbackFor(target, grown);
      if (fallback == null) {
        try {
          return regionMember(allocator, target, purpose, governor, credit, scope, region);
        } catch (RegionChunkDenied denied) {
          fallback = RegionFallback.LIMIT;
        }
      }
      governor.metrics().recordRegionFallback(fallback);
    }
    if (credit != null) {
      credit.reserve(target);
    } else {
      governor.reserve(target);
    }
    ArrowBuf buffer;
    try {
      buffer = allocator.buffer(size);
    } catch (RuntimeException | Error failure) {
      governor.abandonReservation(target);
      throw failure;
    }
    if (buffer.capacity() != target) {
      buffer.close();
      governor.abandonReservation(target);
      throw new IllegalStateException(
          "allocator handed out "
              + buffer.capacity()
              + " bytes for a "
              + size
              + "-byte request; expected the allocator's rounded target "
              + target);
    }
    governor.commitReservation(target);
    MemoryOwner owner = open(buffer, purpose, governor, scope, target);
    governor.metrics().recordOwnerAllocated();
    return owner;
  }

  /**
   * A new member of {@code region}: a zeroed slice of {@code target} bytes whose bytes the region's
   * chunk already reserved. A scope registration failure marks the slice closed and rethrows.
   */
  private static MemoryOwner regionMember(
      BufferAllocator allocator,
      long target,
      MemoryPurpose purpose,
      MemoryGovernor governor,
      WorkerMemoryCredit credit,
      MemoryScope scope,
      ExecutionRegion region) {
    MemorySegment slice = region.allocate(allocator, target, credit);
    MemoryOwner owner =
        new MemoryOwner(null, region, target, purpose, governor, scope, null, slice);
    try {
      scope.register(owner);
    } catch (RuntimeException | Error failure) {
      region.memberReleased(target);
      throw failure;
    }
    governor.metrics().recordOwnerAllocated();
    return owner;
  }

  /**
   * Adopts an already allocated Arrow buffer, reserving its current capacity from the governor. If
   * the reservation is denied the buffer is rejected deterministically and its ownership stays with
   * the caller. A scope registration failure is transactional: the reservation, the accounting, and
   * the buffer itself are rolled back before the failure is rethrown, so a failed adoption closes
   * the caller's buffer.
   */
  public static MemoryOwner adopt(
      ArrowBuf buffer, MemoryPurpose purpose, MemoryGovernor governor, MemoryScope scope) {
    if (buffer == null) {
      throw new IllegalArgumentException("buffer");
    }
    long capacity = buffer.capacity();
    governor.reserve(capacity);
    governor.commitReservation(capacity);
    MemoryOwner owner = open(buffer, purpose, governor, scope, capacity);
    governor.metrics().recordOwnerAllocated();
    return owner;
  }

  /** The stable allocation identifier used in scope diagnostics. */
  public long allocationId() {
    return allocationId;
  }

  /** The recorded allocation purpose. */
  public MemoryPurpose purpose() {
    return purpose;
  }

  /** The governor this owner's bytes are reserved under. */
  public MemoryGovernor governor() {
    return governor;
  }

  /** The allocation size in bytes; zero for empty allocations. */
  public long size() {
    return size;
  }

  /** The scope currently responsible for this owner; moves on result transfer. */
  public MemoryScope scope() {
    return scope;
  }

  /** Whether this owner is a member of an execution region. */
  public boolean isRegionMember() {
    return region != null;
  }

  /** Whether {@link #close()} has won; closed owners reject new leases. */
  public synchronized boolean isClosed() {
    return closed;
  }

  /**
   * Retains the allocation and returns a new lease registered in the owner's scope.
   *
   * @throws IllegalStateException if the owner has closed
   */
  public BufferLease lease() {
    return lease(scope);
  }

  /**
   * Retains the allocation and returns a new lease registered in {@code registrationScope}, the
   * mechanism behind cross-thread publication: the producing thread retains into the consumer's
   * scope before handing the lease over.
   *
   * @throws IllegalStateException if the owner has closed
   */
  public BufferLease lease(MemoryScope registrationScope) {
    BufferLease lease = createLease(null);
    registerLease(lease, registrationScope);
    return lease;
  }

  /**
   * Retains the allocation again from an existing lease's authority: the returned lease registers
   * in the source lease's scope and keeps the bytes readable after the source closes. This is how a
   * consumer that holds only a lease retains before publication without touching its owner.
   *
   * @throws IllegalStateException if the owner or the source lease has closed
   */
  public BufferLease retainLease(BufferLease source) {
    if (source == null) {
      throw new IllegalArgumentException("source lease");
    }
    BufferLease lease = createLease(source);
    MemoryScope registrationScope =
        source.registrationScope != null ? source.registrationScope : scope;
    registerLease(lease, registrationScope);
    return lease;
  }

  /**
   * Callers hold the owner monitor; {@code authority} is checked for closure under the same lock.
   */
  private BufferLease createLease(BufferLease authority) {
    synchronized (this) {
      ensureOpen();
      if (authority != null && authority.closed) {
        throw new IllegalStateException(
            "buffer lease for allocation " + allocationId + " is closed");
      }
      // A region member's chunk keeps its bytes alive until the execution ends.
      ArrowBuf retained = region == null ? ArrowSegments.retain(buffer) : null;
      Arena leaseArena = null;
      MemorySegment segment = sharedSegment;
      if (segment == null) {
        leaseArena = Arena.ofShared();
        try {
          segment = ArrowSegments.boundedSegment(buffer, leaseArena);
        } catch (RuntimeException | Error failure) {
          leaseArena.close();
          retained.close();
          throw failure;
        }
        governor.metrics().recordArenaCreated();
      }
      activeLeases++;
      governor.metrics().recordLeaseRetained();
      return new BufferLease(this, retained, leaseArena, segment);
    }
  }

  // Register outside the owner lock: scope close takes the scope lock before owner locks.
  private void registerLease(BufferLease lease, MemoryScope registrationScope) {
    try {
      registrationScope.register(lease);
    } catch (RuntimeException | Error failure) {
      // Roll the whole retain back: the lease's idempotent close releases its Arrow reference and
      // arena, decrements the lease count, and physically releases the allocation when this owner
      // is already closed and this was the final authority.
      lease.close();
      throw failure;
    }
  }

  /**
   * The one sanctioned publication retain for Arrow boundary wrappers: takes one additional Arrow
   * reference over this owner's buffer and captures that buffer's raw address inside the audited
   * internal package. No other path may extract an Arrow reference or an address from an owner, and
   * no public API probes an arbitrary buffer; everything above the memory layer keeps working
   * through {@link BufferLease}.
   *
   * <p>The retain is deliberately not a scope resident (unlike leases): published authority
   * legitimately outlives a discarded pool slot's scope, and the owner's lease state machine is
   * what defers physical release until it closes. The receiver closes the returned retain exactly
   * once via {@link PublicationRetain#close()} and never persists the buffer or its address beyond
   * the wrapper's lifetime. The retain counts toward this owner's outstanding authority: owner
   * close defers physical release and the governor's release until it closes, so reported bytes
   * never drop while Arrow still holds a live reference. It is not an allocation, so no new bytes
   * are reserved.
   *
   * @throws IllegalStateException if the owner has closed, or is an execution-region member: a
   *     region member's bytes are released when its execution ends, so a result must copy it or be
   *     allocated outside the region
   */
  public PublicationRetain retainForPublication() {
    synchronized (this) {
      ensureOpen();
      ensureNotRegionMember("published");
      ArrowBuf retained = ArrowSegments.retain(buffer);
      activeLeases++;
      return new PublicationRetain(this, allocationId, retained);
    }
  }

  /**
   * Called by lease and publication-retain close under the owner monitor, before the closing
   * authority drops its Arrow reference: when that authority is the final one of a closed owner,
   * the shared arena closes now, while the bytes are still alive, so no saved segment can ever read
   * released memory.
   */
  void authorityClosing() {
    synchronized (this) {
      if (closed && activeLeases == 1) {
        closeOwnerArena();
      }
    }
  }

  /** Called by {@link PublicationRetain#close()}; callers hold the owner monitor. */
  void publicationClosed() {
    synchronized (this) {
      activeLeases--;
      if (closed && activeLeases == 0) {
        physicallyRelease();
      }
    }
  }

  /** The number of currently open leases; diagnostic only. */
  public synchronized int activeLeases() {
    return activeLeases;
  }

  /**
   * Closes the owner: rejects new leases and drops the root reference. When no other authority is
   * outstanding the owner arena closes first; if that arena close fails, the root reference and the
   * governor's accounting are deliberately leaked and the failure is rethrown, because the bytes
   * must not be released under a still-open arena.
   */
  @Override
  public void close() {
    MemoryScope registeredScope = null;
    try {
      synchronized (this) {
        if (closed) {
          return;
        }
        closed = true;
        registeredScope = scope;
        if (activeLeases == 0) {
          // The root reference is the last one: invalidate segments before the bytes go.
          closeOwnerArena();
        }
        try {
          if (buffer != null) {
            buffer.close();
          }
        } finally {
          if (activeLeases == 0) {
            physicallyRelease();
          }
        }
      }
    } finally {
      // Unregister outside the owner lock, matching the lease close order: scope locks are taken
      // after owner locks here, and scope close copies its owner list before closing, so a close
      // racing this unregister stays deterministic.
      if (registeredScope != null) {
        registeredScope.unregister(this);
      }
    }
  }

  private void physicallyRelease() {
    // Callers hold the owner monitor.
    if (released) {
      return;
    }
    released = true;
    if (region != null) {
      region.memberReleased(size);
    } else {
      governor.releaseAllocation(size);
    }
    governor.metrics().recordOwnerReleased();
  }

  /**
   * Closes the shared arena; callers hold the owner monitor. The field clears only after a
   * successful close, so a failed close leaves the arena recorded as open and the caller keeps the
   * Arrow reference that backs it.
   */
  private void closeOwnerArena() {
    if (ownerArena != null) {
      ownerArena.close();
      ownerArena = null;
      governor.metrics().recordArenaClosed();
    }
  }

  /** Callers hold the owner monitor. */
  void ensureNotRegionMember(String action) {
    if (region != null) {
      throw new IllegalStateException(
          "memory owner "
              + allocationId
              + " ("
              + purpose
              + ") is an execution-region member and cannot be "
              + action
              + "; copy it or allocate it outside the region");
    }
  }

  private void ensureOpen() {
    if (closed) {
      throw new IllegalStateException(
          "memory owner " + allocationId + " (" + purpose + ") is closed");
    }
  }

  MemoryMetrics governorMetrics() {
    return governor.metrics();
  }

  void leaseClosed(BufferLease lease) {
    synchronized (this) {
      activeLeases--;
      governor.metrics().recordLeaseReleased();
      if (closed && activeLeases == 0) {
        physicallyRelease();
      }
    }
  }

  void transferScope(MemoryScope resultScope) {
    this.scope = resultScope;
  }
}
