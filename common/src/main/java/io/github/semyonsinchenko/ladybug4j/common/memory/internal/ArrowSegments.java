package io.github.semyonsinchenko.ladybug4j.common.memory.internal;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import org.apache.arrow.memory.ArrowBuf;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.ForeignAllocation;

/**
 * The audited Arrow-address boundary, relocated from the stage-01 spike by stage 05 and reduced to
 * the smallest possible surface: this class contains the repository's only {@code ArrowBuf
 * .memoryAddress()} call and only raw-address {@code MemorySegment} construction. Source and
 * bytecode checks reject use or reference from anywhere else, and generated code must not reference
 * this package at all. Everything above the memory layer receives only bounded segments and lease
 * handles.
 */
public final class ArrowSegments {

  private ArrowSegments() {}

  /** Takes one additional Arrow reference on {@code buffer}. */
  public static ArrowBuf retain(ArrowBuf buffer) {
    return buffer.getReferenceManager().retain(buffer, buffer.getReferenceManager().getAllocator());
  }

  /**
   * Takes one additional Arrow reference on {@code buffer} and returns it as the derived buffer of
   * exactly {@code [offset, offset + length)}; closing the returned buffer drops that reference.
   * The caller has checked the range. One derived buffer per call: the reference is taken on the
   * buffer's own reference manager and the slice shares it, so a result batch that publishes
   * several buffers per batch creates one wrapper per buffer, as an owner's retain does.
   */
  public static ArrowBuf retainSlice(ArrowBuf buffer, long offset, long length) {
    buffer.getReferenceManager().retain();
    try {
      return buffer.slice(offset, length);
    } catch (RuntimeException | Error failure) {
      buffer.getReferenceManager().release();
      throw failure;
    }
  }

  /**
   * Forms one bounded native segment over {@code buffer}'s live allocation for {@code arena}. The
   * extracted address is never persisted. A zero-length allocation produces the native zero-length
   * {@link MemorySegment#NULL} and never touches an address.
   */
  public static MemorySegment boundedSegment(ArrowBuf buffer, Arena arena) {
    if (buffer.capacity() == 0) {
      return MemorySegment.NULL;
    }
    return MemorySegment.ofAddress(buffer.memoryAddress())
        .reinterpret(buffer.capacity(), arena, null);
  }

  /**
   * Wraps {@code [offset, offset + length)} of {@code buffer} as a foreign allocation of {@code
   * allocator}: Arrow accounts and reference-counts the view but never frees its bytes, which stay
   * owned by whoever keeps {@code buffer} alive. The caller has checked the range. {@code
   * onRelease} runs exactly once, when the last reference to the returned view drops, and never if
   * this method throws.
   */
  public static ArrowBuf foreignView(
      BufferAllocator allocator, ArrowBuf buffer, long offset, long length, Runnable onRelease) {
    View view = new View(length, buffer.memoryAddress() + offset, onRelease);
    ArrowBuf wrapped = allocator.wrapForeignAllocation(view);
    view.published = true;
    return wrapped;
  }

  /** A borrowed range whose release only signals its owner. */
  private static final class View extends ForeignAllocation {

    private final Runnable onRelease;

    /** Set once the view is handed out; a wrap failure releases the allocation before it is set. */
    private volatile boolean published;

    View(long size, long address, Runnable onRelease) {
      super(size, address);
      this.onRelease = onRelease;
    }

    @Override
    protected void release0() {
      if (published) {
        onRelease.run();
      }
    }
  }

  /**
   * Extracts one raw buffer address for boundary diagnostics: the Arrow publication wrapper and the
   * round-trip acceptance tests compare it against lease segment addresses to pin buffer identity.
   * The address is extracted only here and never persisted; every other boundary stays on leases
   * and bounded segments.
   */
  public static long addressForDiagnostics(ArrowBuf buffer) {
    return buffer.memoryAddress();
  }
}
