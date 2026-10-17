package io.github.semyonsinchenko.ladybug4j.common.vector;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemorySizes;
import java.lang.foreign.MemorySegment;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;

/**
 * The process-wide allocation pool behind {@link ValueVector} and {@link SelectionVector} factories
 * that allocate their own buffers. The pinned factory signatures carry a {@link
 * io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor} and a {@link
 * io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope} but no allocator: owners must
 * outlive individual vectors (scopes close them), so a per-vector allocator would die while its
 * bytes are still owned by the scope. One shared allocator keeps owner lifetime correct; the
 * governor remains the hard-limit authority, exactly as for any allocator/governor pair.
 *
 * <p>Callers that need allocator-side probes allocate buffers themselves and hand the owners to
 * {@link ValueVector#adoptBuffers}, or close the pools introduced by the reuse stage.
 */
final class VectorAllocators {

  private static final BufferAllocator ALLOCATOR = new RootAllocator(Long.MAX_VALUE);

  private VectorAllocators() {}

  static BufferAllocator allocator() {
    return ALLOCATOR;
  }

  /**
   * The granularity the Arrow allocator actually hands out. Delegates to the memory-layer mirror so
   * reservation and allocation share one source of truth.
   */
  static long allocationBytes(long logicalBytes) {
    return MemorySizes.roundedAllocationBytes(logicalBytes);
  }

  /** Fills {@code segment} with zero bytes; fresh Arrow allocations contain garbage. */
  static void zero(MemorySegment segment) {
    segment.fill((byte) 0);
  }
}
