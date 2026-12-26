package io.github.semyonsinchenko.ladybug4j.common.memory;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * The one sanctioned publication channel between the memory layer and the Arrow C Data producer
 * ({@link ArrowCData}): one retained native reference over an owner's buffer. No other path hands
 * an owner's bytes to a consumer, and no public API probes an arbitrary buffer.
 *
 * <p>Contract: the receiver closes this retain exactly once via {@link #close()}, never persists
 * the buffer or its address beyond the wrapper's lifetime, and never uses the address to form
 * segments. The retain participates in the owner's lease state machine: it counts toward the
 * owner's outstanding authority, so owner close defers physical release and the governor's byte
 * accounting until this retain closes. Everything above the memory layer keeps working through
 * {@link BufferLease}.
 *
 * <p>Lifetime: bounded by the owning {@link MemoryOwner}; a closed owner refuses new publication
 * retains, and the retained buffer stays readable until this retain is closed.
 */
public final class PublicationRetain {

  private final MemoryOwner owner;
  private final long allocationId;
  private final NativeBuffer buffer;
  private boolean closed;

  PublicationRetain(MemoryOwner owner, long allocationId, NativeBuffer buffer) {
    this.owner = owner;
    this.allocationId = allocationId;
    this.buffer = buffer;
  }

  /** The stable allocation identifier of the underlying owner; diagnostics only. */
  public long allocationId() {
    return allocationId;
  }

  /** The retained buffer; its bytes stay allocated until {@link #close()} wins. */
  public NativeBuffer buffer() {
    return buffer;
  }

  /**
   * The address of byte {@code offset} of the retained buffer, for one pointer of an exported C
   * Data array, written to native memory and never stored on the heap. The receiver keeps this
   * retain open until the consumer released the array.
   *
   * @throws IndexOutOfBoundsException if {@code [offset, offset + length)} is not inside the buffer
   * @throws IllegalStateException if this retain has closed
   */
  long exportAddress(long offset, long length) {
    long capacity = buffer.capacity();
    if (offset < 0 || length < 0 || offset > capacity - length) {
      throw new IndexOutOfBoundsException(
          "export range ["
              + offset
              + ", +"
              + length
              + ") out of bounds for allocation "
              + allocationId
              + " of "
              + capacity
              + " bytes");
    }
    synchronized (owner) {
      if (closed) {
        throw new IllegalStateException(
            "publication retain of allocation " + allocationId + " is closed");
      }
      return buffer.addressForDiagnostics() + offset;
    }
  }

  /**
   * Releases this retain's native reference and its claim on the owner, exactly once. The owner's
   * physical release and the governor's byte accounting complete when this was the last outstanding
   * authority. A failed owner-arena close is rethrown with the reference deliberately leaked.
   */
  public void close() {
    synchronized (owner) {
      if (closed) {
        return;
      }
      closed = true;
      // The owner's shared arena closes before the final native reference drops. If that close
      // fails, it throws before the reference drops: the retain deliberately leaks its reference
      // and its authority on the owner, so the bytes stay alive and accounted.
      owner.authorityClosing();
      try {
        buffer.close();
      } finally {
        owner.publicationClosed();
      }
    }
  }

  /**
   * Copies {@code dest.length} bytes from {@code offset} of the retained range into {@code dest},
   * through a segment that exists only during the call; diagnostics and tests.
   *
   * @throws IndexOutOfBoundsException if the range is not inside the retained buffer
   * @throws IllegalStateException if this retain has closed
   */
  public void readBytes(long offset, byte[] dest) {
    synchronized (owner) {
      try (Arena arena = Arena.ofConfined()) {
        MemorySegment.copy(
            openSegment(arena, offset, dest.length),
            ValueLayout.JAVA_BYTE,
            0,
            dest,
            0,
            dest.length);
      }
    }
  }

  /**
   * Copies {@code src} into the retained range at {@code offset}, through a segment that exists
   * only during the call; tests that build edge-case values in published buffers.
   *
   * @throws IndexOutOfBoundsException if the range is not inside the retained buffer
   * @throws IllegalStateException if this retain has closed
   */
  public void writeBytes(long offset, byte[] src) {
    synchronized (owner) {
      try (Arena arena = Arena.ofConfined()) {
        MemorySegment.copy(
            src, 0, openSegment(arena, offset, src.length), ValueLayout.JAVA_BYTE, 0, src.length);
      }
    }
  }

  private MemorySegment openSegment(Arena arena, long offset, long length) {
    if (closed) {
      throw new IllegalStateException(
          "publication retain of allocation " + allocationId + " is closed");
    }
    long capacity = buffer.capacity();
    if (offset < 0 || offset > capacity - length) {
      throw new IndexOutOfBoundsException(
          "[" + offset + ", +" + length + ") out of bounds for " + capacity + " retained bytes");
    }
    return buffer.segment(arena).asSlice(offset, length);
  }

  /**
   * The raw address of {@link #buffer()}'s first byte, extracted inside the audited package on
   * every read and never stored. For boundary identity tests only: never persisted, never used to
   * form segments.
   */
  public long addressForDiagnostics() {
    return buffer.addressForDiagnostics();
  }
}
