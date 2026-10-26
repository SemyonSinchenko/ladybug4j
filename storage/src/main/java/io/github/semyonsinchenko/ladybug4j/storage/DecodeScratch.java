package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.memory.BufferLease;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryOwner;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.vector.ScratchBuffers;
import java.lang.foreign.MemorySegment;

/**
 * Reusable governed native decode scratch of one scan state: a few named slots (CSR header windows,
 * dictionary indexes and offsets, masked-count neighbor offsets) that grow geometrically under the
 * governor and are reused across batches, so steady-state decode allocates nothing. Slot contents
 * are not preserved across growth.
 *
 * <p>Lifetime: one scan state ({@code WORKER_LOCAL}); not thread-safe.
 */
final class DecodeScratch implements AutoCloseable {

  /** CSR offset-header window values. */
  static final int HEADER_OFFSETS = 0;

  /** CSR length-header window values. */
  static final int HEADER_LENGTHS = 1;

  /** Dictionary indexes of one string morsel. */
  static final int DICTIONARY_INDEXES = 2;

  /** Dictionary offsets of one string morsel's referenced index range. */
  static final int DICTIONARY_OFFSETS = 3;

  /** Neighbor offsets examined by a masked CSR count. */
  static final int NEIGHBOR_OFFSETS = 4;

  /** Per-row dictionary byte ranges of one string morsel. */
  static final int DICTIONARY_RANGES = 5;

  private static final int SLOTS = 6;
  private static final long MIN_BYTES = 4096;

  private final MemoryGovernor governor;
  private final MemoryScope scope;
  private final MemoryOwner[] owners = new MemoryOwner[SLOTS];
  private final BufferLease[] leases = new BufferLease[SLOTS];
  private final MemorySegment[] segments = new MemorySegment[SLOTS];
  private boolean closed;

  DecodeScratch(MemoryGovernor governor, MemoryScope scope) {
    this.governor = governor;
    this.scope = scope;
  }

  /** Slot {@code slot} with at least {@code bytes} bytes, growing it when needed. */
  MemorySegment segment(int slot, long bytes) {
    MemorySegment segment = segments[slot];
    if (segment != null && segment.byteSize() >= bytes) {
      return segment;
    }
    return grow(slot, bytes);
  }

  private MemorySegment grow(int slot, long bytes) {
    if (closed) {
      throw new IllegalStateException("decode scratch is closed");
    }
    long current = segments[slot] == null ? 0 : segments[slot].byteSize();
    long target = Math.max(Math.max(bytes, MIN_BYTES), current * 2);
    MemoryOwner owner = ScratchBuffers.allocate(target, governor, scope);
    BufferLease lease;
    try {
      lease = owner.lease();
    } catch (RuntimeException | Error failure) {
      owner.close();
      throw failure;
    }
    release(slot);
    owners[slot] = owner;
    leases[slot] = lease;
    segments[slot] = lease.segment();
    return segments[slot];
  }

  private void release(int slot) {
    if (owners[slot] == null) {
      return;
    }
    try {
      leases[slot].close();
    } finally {
      owners[slot].close();
      owners[slot] = null;
      leases[slot] = null;
      segments[slot] = null;
    }
  }

  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    for (int slot = 0; slot < SLOTS; slot++) {
      release(slot);
    }
  }
}
