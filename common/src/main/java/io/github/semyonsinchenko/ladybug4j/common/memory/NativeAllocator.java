package io.github.semyonsinchenko.ladybug4j.common.memory;

import io.github.semyonsinchenko.ladybug4j.common.memory.accounting.MemorySizes;
import io.github.semyonsinchenko.ladybug4j.common.memory.internal.NativeMemory;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The engine's source of native memory: 64-byte aligned, not zeroed allocations from the C library
 * through the audited {@code common.memory.internal} boundary; no bundled native code. Each
 * allocation's capacity is {@link MemorySizes#roundedAllocationBytes} of the request, which
 * governors reserve before allocating.
 *
 * <p>An allocator counts its allocated bytes; {@link #allocatedBytes()} returns to zero once every
 * {@link NativeBuffer} reference it handed out has closed. Allocators are cheap; one process-wide
 * instance serves the engine, and tests open their own to observe their bytes.
 *
 * <p>Threading: thread-safe.
 */
public final class NativeAllocator implements AutoCloseable {

  /** The alignment of every allocation, Arrow's recommended buffer alignment. */
  public static final long ALIGNMENT = NativeMemory.ALIGNMENT;

  private static final NativeAllocator ENGINE = new NativeAllocator();

  private final AtomicLong allocatedBytes = new AtomicLong();

  /** A new allocator with its own byte count. */
  public NativeAllocator() {}

  /** The process-wide allocator of the engine's buffers. */
  public static NativeAllocator engine() {
    return ENGINE;
  }

  /** The capacity an allocation of {@code size} bytes receives. */
  public long roundedSize(long size) {
    return MemorySizes.roundedAllocationBytes(size);
  }

  /** Bytes of allocations whose last reference has not closed yet. */
  public long allocatedBytes() {
    return allocatedBytes.get();
  }

  /**
   * Allocates {@link #roundedSize} of {@code size} bytes, not zeroed.
   *
   * @throws IllegalArgumentException if {@code size} is negative
   * @throws OutOfMemoryError if the C allocator refuses the request
   */
  public NativeBuffer buffer(long size) {
    if (size < 0) {
      throw new IllegalArgumentException("negative allocation size: " + size);
    }
    NativeMemory.Block block = NativeMemory.allocate(roundedSize(size));
    allocatedBytes.addAndGet(block.capacity());
    return NativeBuffer.allocated(this, block);
  }

  /**
   * Checks that every allocation was freed. The allocator stays usable; closing only reports.
   *
   * @throws IllegalStateException if bytes are still allocated
   */
  @Override
  public void close() {
    long left = allocatedBytes.get();
    if (left != 0) {
      throw new IllegalStateException("native memory leaked: " + left + " bytes still allocated");
    }
  }

  void freed(long capacity) {
    allocatedBytes.addAndGet(-capacity);
  }
}
