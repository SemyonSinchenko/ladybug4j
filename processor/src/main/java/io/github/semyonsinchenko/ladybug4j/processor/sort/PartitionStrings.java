package io.github.semyonsinchenko.ladybug4j.processor.sort;

import io.github.semyonsinchenko.ladybug4j.common.memory.BufferLease;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryOwner;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.PublicationRetain;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillBatch;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillException;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillFile;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillReader;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillSchema;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillVectors;
import io.github.semyonsinchenko.ladybug4j.common.vector.ScratchBuffers;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.ByteStore;
import io.github.semyonsinchenko.ladybug4j.processor.Cleanup;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The out-of-line string state of one hash-table worker partition: the Arrow {@code Utf8View} data
 * buffers that {@code MIN} and {@code MAX} string views reference. Buffers are leased from the
 * query governor in the worker's scope, double in size up to {@value #MAX_BUFFER_BYTES} bytes (a
 * longer value gets a buffer of its own), and never move, so stored views stay valid until the
 * partition is released.
 *
 * <p>Spilling: a store is written as its own stream of the run it belongs to, one record batch per
 * buffer holding the buffer's used bytes as {@code uint8} values ({@link #SPILL_SCHEMA}), so the
 * buffer indexes and offsets in the stored views stay valid when it is restored ({@link #restore}).
 *
 * <p>Lifetime: owned by its worker partition and released with it, or by the sealed run it belongs
 * to; used by one thread at a time (the worker while it aggregates, then the thread that spills it,
 * then the result-source worker that merges the partition).
 */
public final class PartitionStrings implements ByteStore, AutoCloseable {

  static final long FIRST_BUFFER_BYTES = 4096;
  static final long MAX_BUFFER_BYTES = 1L << 24;

  /**
   * The largest buffer of a spillable store: a run's store doubles up to here, so one buffer never
   * takes a large share of a small grant.
   */
  static final long MAX_SPILLABLE_BUFFER_BYTES = 1L << 20;

  private final MemoryGovernor governor;
  private final MemoryScope scope;
  private final long maxBufferBytes;
  private final List<MemoryOwner> owners = new ArrayList<>();
  private final List<BufferLease> leases = new ArrayList<>();
  private final List<MemorySegment> buffers = new ArrayList<>();
  // The used bytes of every buffer before the last; the last one's is `used`.
  private long[] usedBefore = new long[4];
  private long used;
  private long allocated;
  private long garbage;
  private boolean closed;

  public PartitionStrings(MemoryGovernor governor, MemoryScope scope) {
    this.governor = governor;
    this.scope = scope;
    this.maxBufferBytes =
        scope != null && scope.isSpillable() ? MAX_SPILLABLE_BUFFER_BYTES : MAX_BUFFER_BYTES;
  }

  /** The bytes the next buffer would take: double the last one, at most the maximum. */
  public long nextBufferBytes() {
    return buffers.isEmpty()
        ? FIRST_BUFFER_BYTES
        : Math.min(2 * buffers.getLast().byteSize(), maxBufferBytes);
  }

  @Override
  public MemorySegment buffer(int index) {
    return buffers.get(index);
  }

  @Override
  public long append(MemorySegment source, long offset, int length) {
    long location = allocate(length);
    MemorySegment.copy(source, offset, buffers.getLast(), location & 0xFFFFFFFFL, length);
    return location;
  }

  @Override
  public long allocate(int length) {
    if (buffers.isEmpty() || used + length > buffers.getLast().byteSize()) {
      long previous = buffers.isEmpty() ? FIRST_BUFFER_BYTES / 2 : buffers.getLast().byteSize();
      grow(Math.max(Math.min(previous * 2, maxBufferBytes), length));
    }
    int index = buffers.size() - 1;
    long location = ((long) index << 32) | used;
    used += length;
    return location;
  }

  private void grow(long bytes) {
    if (bytes > Integer.MAX_VALUE) {
      throw new IllegalArgumentException("a string of " + bytes + " bytes exceeds the view range");
    }
    ScratchBuffers.Allocation allocation = ScratchBuffers.allocate(bytes, governor, scope);
    add(allocation.owner(), allocation.lease(), 0, bytes);
  }

  private void add(MemoryOwner owner, BufferLease lease, long usedBytes, long bytes) {
    if (!buffers.isEmpty()) {
      if (usedBefore.length < buffers.size()) {
        usedBefore = Arrays.copyOf(usedBefore, 2 * buffers.size());
      }
      usedBefore[buffers.size() - 1] = used;
    }
    owners.add(owner);
    leases.add(lease);
    buffers.add(lease.segment());
    allocated += bytes;
    used = usedBytes;
  }

  /** The schema of a spilled store: one {@code uint8} column, one batch per buffer. */
  public static final SpillSchema SPILL_SCHEMA =
      SpillSchema.builder().unsignedBytes("bytes").build();

  private static final MemorySegment NO_VALIDITY = MemorySegment.NULL;

  /** The record batch of buffer {@code index}: its used bytes, borrowed. */
  public SpillBatch spillBatch(int index) {
    long length = index == buffers.size() - 1 ? used : usedBefore[index];
    return new SpillBatch(
        length,
        List.of(new SpillBatch.FieldNode(length, 0)),
        List.of(NO_VALIDITY, buffers.get(index).asSlice(0, length)));
  }

  /**
   * A store restored from {@code file}, written batch by batch with {@link #spillBatch}: each
   * buffer is copied into a spillable owner leased from {@code governor} in {@code scope}.
   *
   * @throws SpillException if the file cannot be read or fails its checks
   */
  public static PartitionStrings restore(
      SpillFile file, MemoryGovernor governor, MemoryScope scope) {
    PartitionStrings store = new PartitionStrings(governor, scope);
    try (SpillReader reader = SpillReader.open(file)) {
      for (int b = 0; b < file.batchCount(); b++) {
        try (SpillReader.Batch batch = reader.read(b, governor, scope)) {
          MemorySegment bytes = batch.buffers().get(1).asSlice(0, batch.rows());
          MemoryOwner owner = SpillVectors.copy(bytes, governor, scope);
          BufferLease lease;
          try {
            lease = owner.lease();
          } catch (RuntimeException | Error failure) {
            owner.close();
            throw failure;
          }
          store.add(owner, lease, batch.rows(), owner.size());
        }
      }
      return store;
    } catch (IndexOutOfBoundsException malformed) {
      store.close();
      throw new SpillException("spill file " + file.path() + " holds a malformed string store");
    } catch (RuntimeException | Error failure) {
      store.close();
      throw failure;
    }
  }

  @Override
  public void addGarbage(long bytes) {
    garbage += bytes;
  }

  /** The buffers' native bytes. */
  public long allocatedBytes() {
    return closed ? 0 : allocated;
  }

  /** Stored bytes that replaced values left unreachable. */
  public long garbageBytes() {
    return garbage;
  }

  /** The number of buffers, for wrapping them as Arrow {@code Utf8View} data buffers. */
  public int bufferCount() {
    return buffers.size();
  }

  /** One publication retain of buffer {@code index}, for an Arrow view; the caller closes it. */
  public PublicationRetain retainForPublication(int index) {
    return leases.get(index).retainForPublication();
  }

  /** Releases every buffer, once. */
  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    RuntimeException failure = null;
    for (BufferLease lease : leases) {
      failure = Cleanup.close(lease, failure);
    }
    for (MemoryOwner owner : owners) {
      failure = Cleanup.close(owner, failure);
    }
    buffers.clear();
    if (failure != null) {
      throw failure;
    }
  }
}
