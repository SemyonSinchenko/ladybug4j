package io.github.semyonsinchenko.ladybug4j.common.memory;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import org.apache.arrow.memory.ArrowBuf;

/**
 * A retained, bounded authority to access one allocation of its {@link MemoryOwner}. The lease
 * carries its own Arrow reference; {@link #close()} is idempotent and fails every later request for
 * a segment, slice, or retain through this lease deterministically.
 *
 * <p>A handed-out {@link MemorySegment} must not be used after its lease closes. In the default
 * {@link SegmentLifetimeMode#OWNER} mode the segment is the owner's shared view and stays readable
 * while other authority keeps the allocation alive; it fails once the allocation is physically
 * released. In {@link SegmentLifetimeMode#CHECKED_LEASE} mode the lease has its own arena and the
 * segment fails as soon as the lease closes. In {@link SegmentLifetimeMode#EXECUTION_REGION} mode a
 * region member's segment is a slice scoped to the execution arena: it stays readable until the
 * execution ends, and its lease holds no Arrow reference of its own because the region's chunk
 * keeps the bytes alive. In no mode can a segment read released memory. A lease is independently
 * retainable through {@link #retain()}; resettable generation handles stay inside the pooled
 * implementations.
 *
 * <p>Lifetime: registered in exactly one {@link MemoryScope} at creation.
 */
public final class BufferLease implements AutoCloseable {

  private final MemoryOwner owner;

  /** This lease's Arrow reference; {@code null} for a lease on an execution-region member. */
  private final ArrowBuf retainedBuffer;

  /** The per-lease arena of {@code CHECKED_LEASE} mode; {@code null} in {@code OWNER} mode. */
  private final Arena arena;

  private final MemorySegment segment;
  private final long size;
  volatile MemoryScope registrationScope;

  /** This lease's slot in its registration scope's resident table; guarded by that scope. */
  int scopeSlot = -1;

  boolean closed;

  BufferLease(MemoryOwner owner, ArrowBuf retainedBuffer, Arena arena, MemorySegment segment) {
    this.owner = owner;
    this.retainedBuffer = retainedBuffer;
    this.arena = arena;
    this.segment = segment;
    this.size = owner.size();
  }

  /** The stable allocation identifier of the underlying allocation. */
  public long allocationId() {
    return owner.allocationId();
  }

  /** The allocation size in bytes. */
  public long size() {
    return size;
  }

  /** Whether {@link #close()} has won. */
  public boolean isClosed() {
    synchronized (owner) {
      return closed;
    }
  }

  /**
   * Retains this lease's allocation again from existing authority: the returned lease registers in
   * this lease's scope and keeps the bytes readable after this lease closes. The underlying owner
   * must still be open, since no retain succeeds after owner closure wins.
   *
   * @throws IllegalStateException if this lease or its owner has closed
   */
  public BufferLease retain() {
    return owner.retainLease(this);
  }

  /**
   * The publication retain of this lease's allocation, taken from this lease's authority, as {@link
   * MemoryOwner#retainForPublication()} describes. It keeps the bytes alive and accounted after
   * this lease and the owner close, until the retain itself closes.
   *
   * @throws IllegalStateException if this lease or its owner has closed
   */
  public PublicationRetain retainForPublication() {
    synchronized (owner) {
      ensureOpen();
      return owner.retainForPublication();
    }
  }

  /**
   * Returns a bounded view over the entire allocation.
   *
   * @throws IllegalStateException if the lease has closed
   */
  public MemorySegment segment() {
    synchronized (owner) {
      ensureOpen();
      owner.governorMetrics().recordSegmentView();
      return segment;
    }
  }

  /**
   * Returns a bounded view over {@code [offset, offset + length)}.
   *
   * @throws IllegalStateException if the lease has closed
   * @throws IndexOutOfBoundsException if the view is not inside the allocation
   */
  public MemorySegment slice(long offset, long length) {
    synchronized (owner) {
      ensureOpen();
      if (offset < 0 || length < 0 || offset > size - length) {
        throw new IndexOutOfBoundsException(
            "view [" + offset + ", " + (offset + length) + ") out of bounds for size " + size);
      }
      owner.governorMetrics().recordSegmentView();
      if (length == 0) {
        // The one native zero-length segment, so views stay native at every call site.
        return MemorySegment.NULL;
      }
      return segment.asSlice(offset, length);
    }
  }

  /**
   * Closes this lease exactly once. If closing the arena that scopes its segment fails, the lease
   * deliberately leaks its Arrow reference and its authority on the owner, so the bytes stay alive
   * and accounted under the still-open arena, and the failure is rethrown.
   */
  @Override
  public void close() {
    MemoryScope scopeToUnregister;
    Throwable arenaFailure = null;
    synchronized (owner) {
      if (closed) {
        return;
      }
      closed = true;
      scopeToUnregister = registrationScope;
      registrationScope = null;
      boolean segmentsInvalidated = false;
      try {
        // Invalidate handed-out segments before dropping the Arrow reference: the lease's own
        // arena in checked mode, and the owner's shared arena when this is the final authority.
        if (arena != null) {
          arena.close();
          owner.governorMetrics().recordArenaClosed();
          owner.governor().arenaCensus().closed(ArenaReason.CHECKED_LEASE, owner.purpose());
        }
        owner.authorityClosing();
        segmentsInvalidated = true;
      } catch (RuntimeException | Error failure) {
        arenaFailure = failure;
      }
      if (segmentsInvalidated) {
        try {
          if (retainedBuffer != null) {
            retainedBuffer.close();
          }
        } finally {
          owner.leaseClosed(this);
        }
      }
    }
    // Unregister outside the owner lock: scope close takes scope locks before owner locks.
    if (scopeToUnregister != null) {
      scopeToUnregister.unregister(this);
    }
    if (arenaFailure instanceof RuntimeException runtime) {
      throw runtime;
    }
    if (arenaFailure instanceof Error error) {
      throw error;
    }
  }

  private void ensureOpen() {
    if (closed) {
      throw new IllegalStateException(
          "buffer lease for allocation " + owner.allocationId() + " is closed");
    }
  }

  void registeredIn(MemoryScope scope) {
    this.registrationScope = scope;
  }
}
