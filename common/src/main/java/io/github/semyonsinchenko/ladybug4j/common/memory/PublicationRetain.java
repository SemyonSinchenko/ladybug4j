package io.github.semyonsinchenko.ladybug4j.common.memory;

import io.github.semyonsinchenko.ladybug4j.common.memory.internal.ArrowSegments;
import org.apache.arrow.memory.ArrowBuf;

/**
 * The one sanctioned publication channel between the memory layer and an Arrow boundary wrapper:
 * one retained Arrow reference over an owner's buffer, with that buffer's raw address readable
 * through the audited {@code common.memory.internal} package. No other path hands out an Arrow
 * reference from an owner, and no public API probes an arbitrary buffer.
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
  private final ArrowBuf buffer;
  private boolean closed;

  PublicationRetain(MemoryOwner owner, long allocationId, ArrowBuf buffer) {
    this.owner = owner;
    this.allocationId = allocationId;
    this.buffer = buffer;
  }

  /** The stable allocation identifier of the underlying owner; diagnostics only. */
  public long allocationId() {
    return allocationId;
  }

  /** The retained Arrow buffer; readable until {@link #close()} wins. */
  public ArrowBuf buffer() {
    return buffer;
  }

  /**
   * Releases this retain's Arrow reference and its claim on the owner, exactly once. The owner's
   * physical release and the governor's byte accounting complete when this was the last outstanding
   * authority. A failed owner-arena close is rethrown with the reference deliberately leaked.
   */
  public void close() {
    synchronized (owner) {
      if (closed) {
        return;
      }
      closed = true;
      // The owner's shared arena closes before the final Arrow reference drops. If that close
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
   * The raw address of {@link #buffer()}'s first byte, extracted inside the audited package on
   * every read and never stored. For boundary identity tests only: never persisted, never used to
   * form segments.
   */
  public long addressForDiagnostics() {
    return ArrowSegments.addressForDiagnostics(buffer);
  }
}
