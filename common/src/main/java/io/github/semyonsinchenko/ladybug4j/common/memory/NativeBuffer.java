package io.github.semyonsinchenko.ladybug4j.common.memory;

import io.github.semyonsinchenko.ladybug4j.common.memory.internal.NativeMemory;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;

/**
 * One reference to a native allocation of a {@link NativeAllocator}, or to a range of it. Every
 * reference is closed exactly once; the allocation is freed when its last reference closes, on the
 * closing thread. References to one allocation share its reference count, so a slice keeps the
 * whole allocation alive.
 *
 * <p>Callers above the memory layer see only bounded segments, formed by {@link #segment(Arena)}
 * and scoped to an arena that closes before the reference keeping the bytes alive is dropped.
 *
 * <p>Threading: {@link #close()} and {@link #retain()} may run on any thread.
 */
public final class NativeBuffer implements AutoCloseable {

  private final NativeAllocator allocator;
  private final NativeMemory.Block block;
  private final long offset;
  private final long capacity;

  private NativeBuffer(
      NativeAllocator allocator, NativeMemory.Block block, long offset, long capacity) {
    this.allocator = allocator;
    this.block = block;
    this.offset = offset;
    this.capacity = capacity;
  }

  /** The first reference to a fresh allocation. */
  static NativeBuffer allocated(NativeAllocator allocator, NativeMemory.Block block) {
    return new NativeBuffer(allocator, block, 0, block.capacity());
  }

  /** The referenced bytes. */
  public long capacity() {
    return capacity;
  }

  /** The allocation's live references; diagnostics and tests. */
  public int referenceCount() {
    return block.references();
  }

  /**
   * Takes one more reference to the same range; the returned reference is closed on its own.
   *
   * @throws IllegalStateException if the allocation was already freed
   */
  public NativeBuffer retain() {
    block.retain();
    return new NativeBuffer(allocator, block, offset, capacity);
  }

  /**
   * Takes one more reference, to {@code [sliceOffset, sliceOffset + length)} of this range. The
   * caller has checked the range.
   *
   * @throws IllegalStateException if the allocation was already freed
   */
  NativeBuffer retainSlice(long sliceOffset, long length) {
    block.retain();
    return new NativeBuffer(allocator, block, offset + sliceOffset, length);
  }

  /** One bounded segment over this range for {@code arena}; {@code NULL} for an empty range. */
  MemorySegment segment(Arena arena) {
    return block.segment(offset, capacity, arena);
  }

  /** The raw address of this range's first byte, for boundary identity checks only. */
  long addressForDiagnostics() {
    return block.addressOf(offset);
  }

  /** Drops this reference; the last reference frees the allocation. */
  @Override
  public void close() {
    if (block.release()) {
      allocator.freed(block.capacity());
    }
  }
}
