package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.BufferLease;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryOwner;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.vector.ScratchBuffers;
import java.lang.foreign.MemorySegment;

/**
 * Reusable governed native decode scratch of one scan state: a few named slots (CSR header windows,
 * dictionary indexes and offsets, masked-count neighbor offsets, string preflight validity, dense
 * span values and validity, and list sizes, end offsets, and preflight validity per nesting depth)
 * that grow geometrically under the governor and are reused across batches, so steady-state decode
 * allocates nothing. Slot contents are not preserved across growth. It also holds the small heap
 * staging arrays of bit-packed block decode ({@link UnpackScratch}).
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

  /** The validity of one string element batch checked by a list preflight. */
  static final int STRING_VALIDITY = 6;

  /** The decoded values of one dense span of selected fixed-width positions. */
  static final int SPAN_VALUES = 7;

  /** The validity of one dense span of selected fixed-width positions. */
  static final int SPAN_VALIDITY = 8;

  /** The bytes of one string value that crosses a dictionary data page, evaluated in place. */
  static final int STRING_CROSSING = 9;

  /**
   * The first slot of the list size, end-offset, and preflight validity slots, three per list
   * nesting depth.
   */
  private static final int LIST_SLOTS = 10;

  private static final int UNION_SLOTS = LIST_SLOTS + 3 * (Limits.MAX_NESTING_DEPTH + 1);

  private static final int SLOTS = UNION_SLOTS + (Limits.MAX_NESTING_DEPTH + 1);

  /** The native sizes of one list morsel's rows at nesting depth {@code depth}. */
  static int listSizes(int depth) {
    return LIST_SLOTS + 3 * depth;
  }

  /** The native end offsets of one list morsel's rows at nesting depth {@code depth}. */
  static int listEnds(int depth) {
    return LIST_SLOTS + 3 * depth + 1;
  }

  /** The validity of one preflighted child batch of list rows at nesting depth {@code depth}. */
  static int listValidity(int depth) {
    return LIST_SLOTS + 3 * depth + 2;
  }

  /** The {@code UINT16} tags of one union morsel at nesting depth {@code depth}. */
  static int unionTags(int depth) {
    return UNION_SLOTS + depth;
  }

  private static final long MIN_BYTES = 4096;

  private final MemoryGovernor governor;
  private final MemoryScope scope;
  private final MemoryOwner[] owners = new MemoryOwner[SLOTS];
  private final BufferLease[] leases = new BufferLease[SLOTS];
  private final MemorySegment[] segments = new MemorySegment[SLOTS];
  private boolean closed;
  private UnpackScratch unpack;

  DecodeScratch(MemoryGovernor governor, MemoryScope scope) {
    this.governor = governor;
    this.scope = scope;
  }

  /** The scan state's heap staging for bit-packed block decode, created on first use. */
  UnpackScratch unpack() {
    UnpackScratch scratch = unpack;
    if (scratch == null) {
      scratch = new UnpackScratch();
      unpack = scratch;
    }
    return scratch;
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
    ScratchBuffers.Allocation allocation =
        current == 0
            ? ScratchBuffers.allocate(target, governor, scope)
            : ScratchBuffers.allocateGrown(target, governor, scope);
    MemoryOwner owner = allocation.owner();
    BufferLease lease = allocation.lease();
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
