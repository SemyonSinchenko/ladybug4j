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
 * hand out explicit empty segments.
 *
 * <p>Lifetime: owners live inside exactly one {@link MemoryScope}, for query, worker, batch, pool,
 * sink, page-pin, or result lifetimes.
 */
public final class MemoryOwner implements AutoCloseable {

  private static final AtomicLong NEXT_ALLOCATION_ID = new AtomicLong(1);

  private final long allocationId = NEXT_ALLOCATION_ID.getAndIncrement();
  private final MemoryPurpose purpose;
  private final long size;
  private final MemoryGovernor governor;

  private final ArrowBuf buffer;

  /** Outstanding {@link BufferLease} and {@link PublicationRetain} authority on this allocation. */
  private int activeLeases;

  private boolean closed;
  private boolean released;
  private volatile MemoryScope scope;

  private MemoryOwner(
      ArrowBuf buffer, MemoryPurpose purpose, MemoryGovernor governor, MemoryScope scope) {
    this.buffer = buffer;
    this.purpose = purpose;
    this.size = buffer.capacity();
    this.governor = governor;
    this.scope = scope;
    scope.register(this);
  }

  /**
   * Allocates {@code size} bytes from {@code allocator}, reserving the complete rounded target
   * ({@link MemorySizes#roundedAllocationBytes}) from the governor first, so Arrow's rounding
   * overhead can never push live bytes past the hard limit. A failed allocation or a scope
   * registration failure rolls the reservation, the accounting, and the buffer back and rethrows;
   * the caller keeps no bytes and no reservation.
   */
  public static MemoryOwner allocate(
      BufferAllocator allocator,
      long size,
      MemoryPurpose purpose,
      MemoryGovernor governor,
      MemoryScope scope) {
    if (size < 0) {
      throw new IllegalArgumentException("negative allocation size: " + size);
    }
    long target = MemorySizes.roundedAllocationBytes(size);
    governor.reserve(target);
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
              + "-byte request; expected the pinned rounded target "
              + target);
    }
    governor.commitReservation(target);
    MemoryOwner owner;
    try {
      owner = new MemoryOwner(buffer, purpose, governor, scope);
    } catch (RuntimeException | Error failure) {
      buffer.close();
      governor.releaseAllocation(target);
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
    MemoryOwner owner;
    try {
      owner = new MemoryOwner(buffer, purpose, governor, scope);
    } catch (RuntimeException | Error failure) {
      buffer.close();
      governor.releaseAllocation(capacity);
      throw failure;
    }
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

  /** The allocation size in bytes; zero for empty allocations. */
  public long size() {
    return size;
  }

  /** The scope currently responsible for this owner; moves on result transfer. */
  public MemoryScope scope() {
    return scope;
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
      ArrowBuf retained = ArrowSegments.retain(buffer);
      Arena arena = Arena.ofShared();
      MemorySegment segment;
      try {
        segment = ArrowSegments.boundedSegment(buffer, arena);
      } catch (RuntimeException | Error failure) {
        arena.close();
        retained.close();
        throw failure;
      }
      activeLeases++;
      governor.metrics().recordLeaseRetained();
      return new BufferLease(this, retained, arena, segment);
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
   * @throws IllegalStateException if the owner has closed
   */
  public PublicationRetain retainForPublication() {
    synchronized (this) {
      ensureOpen();
      ArrowBuf retained = ArrowSegments.retain(buffer);
      activeLeases++;
      return new PublicationRetain(this, allocationId, retained);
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

  @Override
  public void close() {
    MemoryScope registeredScope;
    synchronized (this) {
      if (closed) {
        return;
      }
      closed = true;
      buffer.close();
      if (activeLeases == 0 && !released) {
        physicallyRelease();
      }
      registeredScope = scope;
    }
    // Unregister outside the owner lock, matching the lease close order: scope locks are taken
    // after owner locks here, and scope close copies its owner list before closing, so a close
    // racing this unregister stays deterministic.
    if (registeredScope != null) {
      registeredScope.unregister(this);
    }
  }

  private void physicallyRelease() {
    // Callers hold the owner monitor.
    if (released) {
      return;
    }
    released = true;
    governor.releaseAllocation(size);
    governor.metrics().recordOwnerReleased();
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
