package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;

/**
 * Governor-admitted process-local storage for one rebuilt index. Java arrays are not native
 * buffers, but their complete byte target is reserved through the same hard limit before
 * allocation, so a denied rebuild publishes nothing and a successful rebuild can report exact
 * bytes. Growth allocates the larger array first, then releases the old allocation only after the
 * copy succeeds.
 */
final class RebuildMemory implements AutoCloseable {

  private final MemoryGovernor governor;
  private final List<Allocation> allocations = new ArrayList<>();
  private long nextId = 1;
  private boolean closed;

  RebuildMemory(MemoryGovernor governor) {
    if (governor == null) {
      throw new IllegalArgumentException("governor");
    }
    this.governor = governor;
  }

  Allocation allocateLongArray(int length, String what) {
    long bytes = IndexSizes.multiply(length, 8L, what);
    reserve(bytes, what);
    try {
      long[] array = new long[length];
      return commit(array, bytes, what);
    } catch (RuntimeException | Error failure) {
      governor.abandonReservation(bytes);
      throw failure;
    }
  }

  Allocation allocateIntArray(int length, String what) {
    long bytes = IndexSizes.multiply(length, 4L, what);
    reserve(bytes, what);
    try {
      int[] array = new int[length];
      return commit(array, bytes, what);
    } catch (RuntimeException | Error failure) {
      governor.abandonReservation(bytes);
      throw failure;
    }
  }

  Allocation allocateByteArray(int length, String what) {
    long bytes = IndexSizes.multiply(length, 1L, what);
    reserve(bytes, what);
    try {
      byte[] array = new byte[length];
      return commit(array, bytes, what);
    } catch (RuntimeException | Error failure) {
      governor.abandonReservation(bytes);
      throw failure;
    }
  }

  private void reserve(long bytes, String what) {
    ensureOpen();
    try {
      governor.reserve(bytes);
    } catch (IllegalStateException denied) {
      throw new IndexRebuildDeniedException(
          "memory governor denied " + what + ": " + denied.getMessage(), denied);
    }
  }

  private Allocation commit(Object array, long bytes, String what) {
    governor.commitReservation(bytes);
    Allocation allocation = new Allocation(nextId++, array, bytes, what);
    allocations.add(allocation);
    return allocation;
  }

  void release(Allocation allocation) {
    if (allocation == null || !allocations.remove(allocation)) {
      return;
    }
    governor.releaseAllocation(allocation.bytes());
  }

  long bytes() {
    long total = 0;
    for (Allocation allocation : allocations) {
      total += allocation.bytes();
    }
    return total;
  }

  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    for (int i = allocations.size() - 1; i >= 0; i--) {
      governor.releaseAllocation(allocations.get(i).bytes());
    }
    allocations.clear();
  }

  private void ensureOpen() {
    if (closed) {
      throw new IllegalStateException("rebuild memory is closed");
    }
  }

  /** One tracked heap allocation; the array is owned by the store that keeps this handle. */
  static final class Allocation {
    private final long id;
    private final Object array;
    private final long bytes;
    private final String what;

    private Allocation(long id, Object array, long bytes, String what) {
      this.id = id;
      this.array = array;
      this.bytes = bytes;
      this.what = what;
    }

    long id() {
      return id;
    }

    long bytes() {
      return bytes;
    }

    String what() {
      return what;
    }

    long[] longs() {
      return (long[]) array;
    }

    int[] ints() {
      return (int[]) array;
    }

    byte[] bytesArray() {
      return (byte[]) array;
    }
  }

  static final class LongStore implements AutoCloseable {
    private final RebuildMemory memory;
    private final String what;
    private Allocation allocation;
    private int size;

    LongStore(RebuildMemory memory, String what, int initialCapacity) {
      this.memory = memory;
      this.what = what;
      this.allocation = memory.allocateLongArray(Math.max(1, initialCapacity), what);
    }

    void add(long value) {
      if (size == allocation.longs().length) {
        grow();
      }
      allocation.longs()[size++] = value;
    }

    long get(int index) {
      if (index < 0 || index >= size) {
        throw new IndexOutOfBoundsException("index " + index + " outside " + size);
      }
      return allocation.longs()[index];
    }

    long[] data() {
      return allocation.longs();
    }

    int size() {
      return size;
    }

    private void grow() {
      int oldLength = allocation.longs().length;
      int newLength = IndexSizes.grownCapacity(oldLength, what);
      Allocation grown = memory.allocateLongArray(newLength, what);
      System.arraycopy(allocation.longs(), 0, grown.longs(), 0, size);
      memory.release(allocation);
      allocation = grown;
    }

    @Override
    public void close() {
      memory.release(allocation);
      allocation = null;
      size = 0;
    }
  }

  static final class IntStore implements AutoCloseable {
    private final RebuildMemory memory;
    private final String what;
    private Allocation allocation;
    private int size;

    IntStore(RebuildMemory memory, String what, int initialCapacity) {
      this.memory = memory;
      this.what = what;
      this.allocation = memory.allocateIntArray(Math.max(1, initialCapacity), what);
    }

    void add(int value) {
      if (size == allocation.ints().length) {
        grow();
      }
      allocation.ints()[size++] = value;
    }

    int get(int index) {
      if (index < 0 || index >= size) {
        throw new IndexOutOfBoundsException("index " + index + " outside " + size);
      }
      return allocation.ints()[index];
    }

    int[] data() {
      return allocation.ints();
    }

    int size() {
      return size;
    }

    private void grow() {
      int oldLength = allocation.ints().length;
      int newLength = IndexSizes.grownCapacity(oldLength, what);
      Allocation grown = memory.allocateIntArray(newLength, what);
      System.arraycopy(allocation.ints(), 0, grown.ints(), 0, size);
      memory.release(allocation);
      allocation = grown;
    }

    @Override
    public void close() {
      memory.release(allocation);
      allocation = null;
      size = 0;
    }
  }

  static final class ByteStore implements AutoCloseable {
    private final RebuildMemory memory;
    private final String what;
    private Allocation allocation;
    private int size;

    ByteStore(RebuildMemory memory, String what, int initialCapacity) {
      this.memory = memory;
      this.what = what;
      this.allocation = memory.allocateByteArray(Math.max(1, initialCapacity), what);
    }

    void add(byte value) {
      if (size == allocation.bytesArray().length) {
        grow();
      }
      allocation.bytesArray()[size++] = value;
    }

    /**
     * Appends {@code length} writable bytes, growing first if needed, and returns their offset in
     * {@link #data()}. The caller fills them before the next append.
     */
    int appendSpace(int length) {
      if (length < 0) {
        throw new IllegalArgumentException("negative append length");
      }
      while (allocation.bytesArray().length - size < length) {
        grow();
      }
      int offset = size;
      size += length;
      return offset;
    }

    void add(MemorySegment values) {
      for (long i = 0; i < values.byteSize(); i++) {
        add(values.get(ValueLayout.JAVA_BYTE, i));
      }
    }

    byte get(int index) {
      if (index < 0 || index >= size) {
        throw new IndexOutOfBoundsException("index " + index + " outside " + size);
      }
      return allocation.bytesArray()[index];
    }

    byte[] data() {
      return allocation.bytesArray();
    }

    int size() {
      return size;
    }

    private void grow() {
      int oldLength = allocation.bytesArray().length;
      int newLength = IndexSizes.grownCapacity(oldLength, what);
      Allocation grown = memory.allocateByteArray(newLength, what);
      System.arraycopy(allocation.bytesArray(), 0, grown.bytesArray(), 0, size);
      memory.release(allocation);
      allocation = grown;
    }

    @Override
    public void close() {
      memory.release(allocation);
      allocation = null;
      size = 0;
    }
  }
}
