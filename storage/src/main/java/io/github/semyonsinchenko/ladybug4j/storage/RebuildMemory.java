package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.memory.BufferLease;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryLimitExceededException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryOwner;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.ScratchBuffers;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;

/**
 * Governor-admitted off-heap storage for one rebuilt index. Every allocation is one zeroed scratch
 * {@link MemoryOwner} in this index's own scope, plus one lease held for the allocation's life, so
 * the owner's rounded bytes are reserved through the hard limit before the allocation exists, a
 * denied rebuild publishes nothing, and a successful rebuild reports exact bytes. Growth allocates
 * the larger buffer first and releases the old one only after the copy succeeded.
 *
 * <p>Element access uses aligned {@link ValueLayout#JAVA_LONG}/{@link ValueLayout#JAVA_INT}
 * layouts: Arrow buffers are 64-byte aligned and every element sits at a multiple of its width.
 *
 * <p>Lifetime: owned by one builder and then by the published index; {@link #close()} releases
 * every allocation in reverse order and then closes the scope. Not thread-safe: one rebuild writes
 * it, and the published index only reads the segments.
 */
final class RebuildMemory implements AutoCloseable {

  private final MemoryGovernor governor;
  private final MemoryScope scope;
  private final List<Allocation> allocations = new ArrayList<>();
  private boolean closed;

  /**
   * Creates the storage of index {@code indexName} in a new root scope. The scope is not a child of
   * the store scope: closing that scope cancels loads and reads, and must not tear down a live or
   * pinned index's leases.
   */
  RebuildMemory(MemoryGovernor governor, String indexName) {
    if (governor == null) {
      throw new IllegalArgumentException("governor");
    }
    this.governor = governor;
    this.scope = MemoryScope.create("rebuilt index " + indexName, ScopeRole.WORKER);
  }

  Allocation allocateLongs(int length, String what) {
    return allocate(length, IndexSizes.multiply(length, 8L, what), what);
  }

  Allocation allocateInts(int length, String what) {
    return allocate(length, IndexSizes.multiply(length, 4L, what), what);
  }

  Allocation allocateBytes(int length, String what) {
    return allocate(length, IndexSizes.multiply(length, 1L, what), what);
  }

  /**
   * A fixed-size {@code long} array whose length may exceed the {@code int} range, for derived
   * structures sized from an exact count (temporal adjacency entries); it never grows.
   */
  Allocation allocateLongArray(long length, String what) {
    return allocate(length, IndexSizes.multiply(Math.max(1, length), 8L, what), what);
  }

  private Allocation allocate(long length, long bytes, String what) {
    ensureOpen();
    ScratchBuffers.Allocation scratch;
    try {
      scratch = ScratchBuffers.allocate(bytes, governor, scope);
    } catch (MemoryLimitExceededException denied) {
      throw IndexRebuildDeniedException.budget(
          "memory governor denied " + what + ": " + denied.getMessage(), denied);
    }
    Allocation allocation = new Allocation(scratch.owner(), scratch.lease(), length, what);
    allocations.add(allocation);
    return allocation;
  }

  /** Releases one allocation early, such as the buffer a growth step replaced. */
  void release(Allocation allocation) {
    if (allocation == null || !allocations.remove(allocation)) {
      return;
    }
    allocation.release();
  }

  /** The rounded bytes of every live allocation; what the governor holds for this index. */
  long bytes() {
    long total = 0;
    for (Allocation allocation : allocations) {
      total += allocation.bytes();
    }
    return total;
  }

  /** The number of live allocations. */
  int allocationCount() {
    return allocations.size();
  }

  /** The scope every allocation of this index is registered in. */
  MemoryScope scope() {
    return scope;
  }

  /** Releases every allocation in reverse order, then closes the scope; idempotent. */
  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    RuntimeException failure = null;
    for (int i = allocations.size() - 1; i >= 0; i--) {
      try {
        allocations.get(i).release();
      } catch (RuntimeException releaseFailure) {
        failure = attach(failure, releaseFailure);
      }
    }
    allocations.clear();
    try {
      scope.close();
    } catch (RuntimeException scopeFailure) {
      failure = attach(failure, scopeFailure);
    }
    if (failure != null) {
      throw failure;
    }
  }

  private static RuntimeException attach(RuntimeException primary, RuntimeException next) {
    if (primary == null) {
      return next;
    }
    primary.addSuppressed(next);
    return primary;
  }

  private void ensureOpen() {
    if (closed) {
      throw new IllegalStateException("rebuild memory is closed");
    }
  }

  /**
   * One off-heap allocation: its owner, the lease held for its life, the lease's bounded segment,
   * and its logical element count. The segment may be longer than {@code length} elements because
   * the owner holds the allocator's rounded size.
   */
  static final class Allocation {
    private final MemoryOwner owner;
    private final BufferLease lease;
    private final MemorySegment segment;
    private final long length;
    private final String what;

    private Allocation(MemoryOwner owner, BufferLease lease, long length, String what) {
      this.owner = owner;
      this.lease = lease;
      this.segment = lease.segment();
      this.length = length;
      this.what = what;
    }

    MemorySegment segment() {
      return segment;
    }

    /**
     * The logical element count the allocation was requested for; growable stores request {@code
     * int} counts only.
     */
    int length() {
      return Math.toIntExact(length);
    }

    long bytes() {
      return owner.size();
    }

    String what() {
      return what;
    }

    private void release() {
      try {
        lease.close();
      } finally {
        owner.close();
      }
    }
  }

  /** A growable off-heap {@code long} column. */
  static final class LongStore implements AutoCloseable {
    private final RebuildMemory memory;
    private final String what;
    private Allocation allocation;
    private MemorySegment segment;
    private int capacity;
    private int size;

    LongStore(RebuildMemory memory, String what, int initialCapacity) {
      this.memory = memory;
      this.what = what;
      replace(memory.allocateLongs(Math.max(1, initialCapacity), what));
    }

    void add(long value) {
      if (size == capacity) {
        grow();
      }
      segment.setAtIndex(ValueLayout.JAVA_LONG, size++, value);
    }

    long get(int index) {
      if (index < 0 || index >= size) {
        throw new IndexOutOfBoundsException("index " + index + " outside " + size);
      }
      return segment.getAtIndex(ValueLayout.JAVA_LONG, index);
    }

    MemorySegment segment() {
      return segment;
    }

    int capacity() {
      return capacity;
    }

    int size() {
      return size;
    }

    private void grow() {
      Allocation grown = memory.allocateLongs(IndexSizes.grownCapacity(capacity, what), what);
      MemorySegment.copy(segment, 0, grown.segment(), 0, (long) size * 8);
      memory.release(allocation);
      replace(grown);
    }

    private void replace(Allocation next) {
      allocation = next;
      segment = next.segment();
      capacity = next.length();
    }

    @Override
    public void close() {
      memory.release(allocation);
      allocation = null;
      segment = null;
      capacity = 0;
      size = 0;
    }
  }

  /** A growable off-heap {@code int} column. */
  static final class IntStore implements AutoCloseable {
    private final RebuildMemory memory;
    private final String what;
    private Allocation allocation;
    private MemorySegment segment;
    private int capacity;
    private int size;

    IntStore(RebuildMemory memory, String what, int initialCapacity) {
      this.memory = memory;
      this.what = what;
      replace(memory.allocateInts(Math.max(1, initialCapacity), what));
    }

    void add(int value) {
      if (size == capacity) {
        grow();
      }
      segment.setAtIndex(ValueLayout.JAVA_INT, size++, value);
    }

    int get(int index) {
      if (index < 0 || index >= size) {
        throw new IndexOutOfBoundsException("index " + index + " outside " + size);
      }
      return segment.getAtIndex(ValueLayout.JAVA_INT, index);
    }

    MemorySegment segment() {
      return segment;
    }

    int capacity() {
      return capacity;
    }

    int size() {
      return size;
    }

    private void grow() {
      Allocation grown = memory.allocateInts(IndexSizes.grownCapacity(capacity, what), what);
      MemorySegment.copy(segment, 0, grown.segment(), 0, (long) size * 4);
      memory.release(allocation);
      replace(grown);
    }

    private void replace(Allocation next) {
      allocation = next;
      segment = next.segment();
      capacity = next.length();
    }

    @Override
    public void close() {
      memory.release(allocation);
      allocation = null;
      segment = null;
      capacity = 0;
      size = 0;
    }
  }

  /** A growable off-heap byte arena. */
  static final class ByteStore implements AutoCloseable {
    private final RebuildMemory memory;
    private final String what;
    private Allocation allocation;
    private MemorySegment segment;
    private int capacity;
    private int size;

    ByteStore(RebuildMemory memory, String what, int initialCapacity) {
      this.memory = memory;
      this.what = what;
      replace(memory.allocateBytes(Math.max(1, initialCapacity), what));
    }

    /**
     * Appends {@code length} writable bytes, growing first if needed, and returns their offset in
     * {@link #segment()}. The caller fills them before the next append.
     */
    int appendSpace(int length) {
      if (length < 0) {
        throw new IllegalArgumentException("negative append length");
      }
      while (capacity - size < length) {
        grow();
      }
      int offset = size;
      size += length;
      return offset;
    }

    /** Appends {@code values} and returns their offset. */
    int add(MemorySegment values) {
      if (values.byteSize() > Integer.MAX_VALUE) {
        throw new IndexRebuildDeniedException(
            what + " value of " + values.byteSize() + " bytes exceeds the entry limit", null);
      }
      int length = (int) values.byteSize();
      int offset = appendSpace(length);
      MemorySegment.copy(values, 0, segment, offset, length);
      return offset;
    }

    /** Appends {@code length} bytes of {@code values} from index 0 and returns their offset. */
    int add(byte[] values, int length) {
      int offset = appendSpace(length);
      MemorySegment.copy(values, 0, segment, ValueLayout.JAVA_BYTE, offset, length);
      return offset;
    }

    byte get(int index) {
      if (index < 0 || index >= size) {
        throw new IndexOutOfBoundsException("index " + index + " outside " + size);
      }
      return segment.get(ValueLayout.JAVA_BYTE, index);
    }

    MemorySegment segment() {
      return segment;
    }

    int capacity() {
      return capacity;
    }

    int size() {
      return size;
    }

    private void grow() {
      Allocation grown = memory.allocateBytes(IndexSizes.grownCapacity(capacity, what), what);
      MemorySegment.copy(segment, 0, grown.segment(), 0, size);
      memory.release(allocation);
      replace(grown);
    }

    private void replace(Allocation next) {
      allocation = next;
      segment = next.segment();
      capacity = next.length();
    }

    @Override
    public void close() {
      memory.release(allocation);
      allocation = null;
      segment = null;
      capacity = 0;
      size = 0;
    }
  }
}
