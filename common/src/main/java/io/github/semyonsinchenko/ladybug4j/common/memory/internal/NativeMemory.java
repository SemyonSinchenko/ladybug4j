package io.github.semyonsinchenko.ladybug4j.common.memory.internal;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The audited native-memory boundary: the repository's only raw native addresses and only
 * raw-address segment construction. It allocates through C library {@code aligned_alloc} and frees
 * through {@code free}, both FFM downcalls bound once per process (no bundled native code). Source
 * checks reject the raw-address APIs anywhere else, and generated code must not reference this
 * package. Everything above the memory layer receives only bounded segments and lease handles.
 */
public final class NativeMemory {

  /** The alignment of every allocation, Arrow's recommended buffer alignment. */
  public static final long ALIGNMENT = 64;

  private static final MethodHandle ALIGNED_ALLOC;
  private static final MethodHandle FREE;

  static {
    Linker linker = Linker.nativeLinker();
    ALIGNED_ALLOC =
        linker.downcallHandle(
            linker.defaultLookup().findOrThrow("aligned_alloc"),
            FunctionDescriptor.of(
                ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG));
    FREE =
        linker.downcallHandle(
            linker.defaultLookup().findOrThrow("free"),
            FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));
  }

  private NativeMemory() {}

  /**
   * One allocation and its reference count, starting at one. The address is a private field read
   * only by this class.
   */
  public static final class Block {

    private final long address;
    private final long capacity;
    private final AtomicInteger references = new AtomicInteger(1);

    private Block(long address, long capacity) {
      this.address = address;
      this.capacity = capacity;
    }

    /** The allocated bytes. */
    public long capacity() {
      return capacity;
    }

    /** The live references; diagnostics and tests. */
    public int references() {
      return references.get();
    }

    /**
     * Takes one more reference.
     *
     * @throws IllegalStateException if the allocation was already freed
     */
    public void retain() {
      while (true) {
        int current = references.get();
        if (current <= 0) {
          throw new IllegalStateException("native allocation of " + capacity + " bytes is freed");
        }
        if (references.compareAndSet(current, current + 1)) {
          return;
        }
      }
    }

    /**
     * Drops one reference, freeing the allocation when it was the last.
     *
     * @return whether this call freed the allocation
     * @throws IllegalStateException if it was released more often than retained
     */
    public boolean release() {
      int left = references.decrementAndGet();
      if (left > 0) {
        return false;
      }
      if (left < 0) {
        references.incrementAndGet();
        throw new IllegalStateException(
            "native allocation of " + capacity + " bytes released more often than retained");
      }
      if (capacity > 0) {
        try {
          FREE.invokeExact(MemorySegment.ofAddress(address));
        } catch (Throwable unexpected) {
          throw new IllegalStateException("free downcall failed", unexpected);
        }
      }
      return true;
    }

    /**
     * One bounded segment over {@code [offset, offset + length)} for {@code arena}, or {@link
     * MemorySegment#NULL} for an empty range. The caller has checked the range.
     */
    public MemorySegment segment(long offset, long length, Arena arena) {
      if (length == 0) {
        return MemorySegment.NULL;
      }
      return MemorySegment.ofAddress(address + offset).reinterpret(length, arena, null);
    }

    /**
     * The raw address of byte {@code offset}, for boundary identity checks and for the pointers of
     * an exported C Data struct only: never stored on the heap, never used to form segments.
     */
    public long addressOf(long offset) {
      return address + offset;
    }
  }

  /**
   * A bounded view of {@code size} bytes at the foreign {@code address}, such as a C Data Interface
   * struct a consumer allocated or a child struct a pointer field names. The caller vouches for the
   * size; the view is never retained past the call that received the address.
   *
   * @throws IllegalArgumentException for address zero
   */
  public static MemorySegment foreign(long address, long size) {
    if (address == 0) {
      throw new IllegalArgumentException("a foreign struct address is zero");
    }
    return MemorySegment.ofAddress(address).reinterpret(size);
  }

  /**
   * {@code pointer}, a zero-length segment an upcall received, as a bounded view of {@code size}
   * bytes; see {@link #foreign(long, long)}.
   */
  public static MemorySegment foreign(MemorySegment pointer, long size) {
    return foreign(pointer.address(), size);
  }

  /**
   * An upcall stub of {@code target} in the global arena: it lives as long as the process, so a
   * consumer may call it after every database closed.
   */
  public static MemorySegment upcall(MethodHandle target, FunctionDescriptor descriptor) {
    return Linker.nativeLinker().upcallStub(target, descriptor, Arena.global());
  }

  /**
   * Allocates {@code capacity} bytes, not zeroed, 64-byte aligned; an empty block for zero.
   *
   * @throws OutOfMemoryError if the C allocator refuses the request
   */
  public static Block allocate(long capacity) {
    if (capacity == 0) {
      return new Block(0, 0);
    }
    // aligned_alloc requires a multiple of the alignment.
    long request = (capacity + ALIGNMENT - 1) & -ALIGNMENT;
    if (request < capacity) {
      throw new OutOfMemoryError("native allocation of " + capacity + " bytes overflows");
    }
    long address;
    try {
      address = ((MemorySegment) ALIGNED_ALLOC.invokeExact(ALIGNMENT, request)).address();
    } catch (Throwable unexpected) {
      throw new IllegalStateException("aligned_alloc downcall failed", unexpected);
    }
    if (address == 0) {
      throw new OutOfMemoryError("native allocation of " + capacity + " bytes failed");
    }
    return new Block(address, capacity);
  }
}
