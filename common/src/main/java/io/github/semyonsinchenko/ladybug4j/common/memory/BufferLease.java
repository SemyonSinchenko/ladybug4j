package io.github.semyonsinchenko.ladybug4j.common.memory;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import org.apache.arrow.memory.ArrowBuf;

/**
 * A retained, bounded authority to access one allocation of its {@link MemoryOwner}. The lease
 * carries its own Arrow reference and its own FFM arena; {@link #close()} is idempotent, first
 * invalidates every segment it ever handed out, and then releases the Arrow reference. Access
 * through a closed lease, or through a segment obtained from it, fails deterministically.
 *
 * <p>The authority of a handed-out {@link MemorySegment} never exceeds the lease: saving a segment
 * and using it after {@link #close()} is rejected by the closed arena, never reads released memory.
 * A lease is independently retainable through {@link #retain()}; resettable generation handles stay
 * inside the pooled implementations.
 *
 * <p>Lifetime: registered in exactly one {@link MemoryScope} at creation.
 */
public final class BufferLease implements AutoCloseable {

  private final MemoryOwner owner;
  private final ArrowBuf retainedBuffer;
  private final Arena arena;
  private final MemorySegment segment;
  private final long size;
  volatile MemoryScope registrationScope;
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
        return MemorySegment.ofArray(new byte[0]);
      }
      return segment.asSlice(offset, length);
    }
  }

  @Override
  public void close() {
    MemoryScope scopeToUnregister;
    synchronized (owner) {
      if (closed) {
        return;
      }
      closed = true;
      scopeToUnregister = registrationScope;
      registrationScope = null;
      try {
        // Invalidate handed-out segments before dropping the Arrow reference.
        arena.close();
      } finally {
        try {
          retainedBuffer.close();
        } finally {
          // Accounting and physical release must survive a failed close step; otherwise the
          // lease stays marked closed while its authority is never decremented.
          owner.leaseClosed(this);
        }
      }
    }
    // Unregister outside the owner lock: scope close takes scope locks before owner locks.
    if (scopeToUnregister != null) {
      scopeToUnregister.unregister(this);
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
