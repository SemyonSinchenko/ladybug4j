package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.memory.BufferLease;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryOwner;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.PublicationRetain;
import io.github.semyonsinchenko.ladybug4j.common.vector.ScratchBuffers;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.ByteStore;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;

/**
 * The out-of-line string state of one hash-table worker partition: the Arrow {@code Utf8View} data
 * buffers that {@code MIN} and {@code MAX} string views reference. Buffers are leased from the
 * query governor in the worker's scope, double in size up to {@value #MAX_BUFFER_BYTES} bytes (a
 * longer value gets a buffer of its own), and never move, so stored views stay valid until the
 * partition is released.
 *
 * <p>Lifetime: owned by its worker partition and released with it; used by one thread at a time
 * (the worker while it aggregates, then the result-source worker that merges the partition).
 */
final class PartitionStrings implements ByteStore, AutoCloseable {

  static final long FIRST_BUFFER_BYTES = 4096;
  static final long MAX_BUFFER_BYTES = 1L << 24;

  private final MemoryGovernor governor;
  private final MemoryScope scope;
  private final List<MemoryOwner> owners = new ArrayList<>();
  private final List<BufferLease> leases = new ArrayList<>();
  private final List<MemorySegment> buffers = new ArrayList<>();
  private long used;
  private long allocated;
  private long garbage;
  private boolean closed;

  PartitionStrings(MemoryGovernor governor, MemoryScope scope) {
    this.governor = governor;
    this.scope = scope;
  }

  @Override
  public MemorySegment buffer(int index) {
    return buffers.get(index);
  }

  @Override
  public long append(MemorySegment source, long offset, int length) {
    if (buffers.isEmpty() || used + length > buffers.getLast().byteSize()) {
      long previous = buffers.isEmpty() ? FIRST_BUFFER_BYTES / 2 : buffers.getLast().byteSize();
      grow(Math.max(Math.min(previous * 2, MAX_BUFFER_BYTES), length));
    }
    int index = buffers.size() - 1;
    MemorySegment.copy(source, offset, buffers.getLast(), used, length);
    long location = ((long) index << 32) | used;
    used += length;
    return location;
  }

  private void grow(long bytes) {
    if (bytes > Integer.MAX_VALUE) {
      throw new IllegalArgumentException("a string of " + bytes + " bytes exceeds the view range");
    }
    MemoryOwner owner = ScratchBuffers.allocate(bytes, governor, scope);
    BufferLease lease;
    try {
      lease = owner.lease();
    } catch (RuntimeException | Error failure) {
      owner.close();
      throw failure;
    }
    owners.add(owner);
    leases.add(lease);
    buffers.add(lease.segment());
    allocated += bytes;
    used = 0;
  }

  @Override
  public void addGarbage(long bytes) {
    garbage += bytes;
  }

  /** The buffers' native bytes. */
  long allocatedBytes() {
    return closed ? 0 : allocated;
  }

  /** Stored bytes that replaced values left unreachable. */
  long garbageBytes() {
    return garbage;
  }

  /** The number of buffers, for wrapping them as Arrow {@code Utf8View} data buffers. */
  int bufferCount() {
    return buffers.size();
  }

  /** One publication retain of buffer {@code index}, for an Arrow view; the caller closes it. */
  PublicationRetain retainForPublication(int index) {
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
