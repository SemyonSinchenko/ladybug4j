package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexAccessMode;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexInfo;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexMetrics;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexStorageEntry;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.List;

/**
 * A process-local, primitive open-addressing primary index rebuilt from committed node scans.
 *
 * <p>Slots are struct-of-arrays off-heap buffers leased from the store's {@code DERIVED} governor:
 * hashes, row offsets, occupancy, and either fixed-width keys or string key offsets and lengths
 * into one off-heap UTF-8 arena. The heap holds a constant number of objects whatever the entry
 * count, and there is no boxed key or result record on the lookup path. Inserts detect duplicate
 * visible primary keys, and lookups apply cardinality and visibility before publishing an offset.
 *
 * <p>Lifetime: owned by one {@link IndexSlot}. Every lookup pins the index through its read
 * context's window; eviction and {@link #release()} free the memory only while it is unpinned, and
 * a lookup through a stale reference fails with {@link IllegalStateException}.
 */
final class RebuiltHashIndex implements OwnedIndex {

  private final IndexInfo info;
  private final IndexKeyEncoding keyType;
  private final long cardinality;
  private final MemoryScope scope;
  private final IndexMetrics metrics;
  private final RebuiltIndexResidency residency;
  private final MemorySegment hashes;
  private final MemorySegment rows;
  private final MemorySegment used;
  private final MemorySegment keys;
  private final MemorySegment keyOffsets;
  private final MemorySegment keyLengths;
  private final MemorySegment arena;
  private final int capacity;
  private final int size;

  private RebuiltHashIndex(Builder builder) {
    this.info = builder.info;
    this.keyType = builder.keyType;
    this.cardinality = builder.cardinality;
    this.scope = builder.scope;
    this.metrics = builder.metrics;
    this.hashes = builder.hashes.segment();
    this.rows = builder.rows.segment();
    this.used = builder.used.segment();
    this.keys = builder.keys == null ? null : builder.keys.segment();
    this.keyOffsets = builder.keyOffsets == null ? null : builder.keyOffsets.segment();
    this.keyLengths = builder.keyLengths == null ? null : builder.keyLengths.segment();
    this.arena = builder.arena == null ? null : builder.arena.segment();
    this.capacity = builder.capacity;
    this.size = builder.size;
    this.residency = new RebuiltIndexResidency(builder.memory);
    metrics.setMode(IndexAccessMode.REBUILT);
  }

  static Builder builder(
      IndexInfo info,
      IndexKeyEncoding keyType,
      long cardinality,
      MemoryScope scope,
      IndexMetrics metrics,
      RebuildMemory memory) {
    return new Builder(info, keyType, cardinality, scope, metrics, memory);
  }

  @Override
  public IndexInfo info() {
    return info;
  }

  @Override
  public boolean supportsEquality() {
    return true;
  }

  @Override
  public boolean supportsRange() {
    return false;
  }

  @Override
  public List<IndexStorageEntry> storageEntries() {
    return List.of();
  }

  @Override
  public long lookupPrimary(
      ValueVector keysVector, int position, Visibility visibility, IndexReadContext context) {
    begin(context);
    if (keysVector.isNull(position)) {
      return -1;
    }
    final MemorySegment usedSlots = used;
    final MemorySegment slotHashes = hashes;
    final int mask = capacity - 1;
    IndexMetrics readMetrics = context.metrics();
    long hash = IndexKeyCodec.hash(keysVector, position, keyType);
    int slot = (int) (hash & mask);
    int probes = 0;
    while (usedSlots.get(ValueLayout.JAVA_BYTE, slot) != 0) {
      if ((probes++ & 255) == 0) {
        IndexCancellation.check(scope);
      }
      readMetrics.recordSlotProbe();
      if (slotHashes.getAtIndex(ValueLayout.JAVA_LONG, slot) == hash) {
        readMetrics.recordKeyComparison();
        if (keyEquals(keysVector, position, slot)) {
          long offset = rows.getAtIndex(ValueLayout.JAVA_LONG, slot);
          if (offset < 0 || offset >= cardinality) {
            throw new FormatException(
                "rebuilt hash index "
                    + info.name()
                    + " points at row "
                    + offset
                    + " outside table cardinality "
                    + cardinality);
          }
          if (!visibility.isVisible(offset)) {
            readMetrics.recordEntryHidden();
            return -1;
          }
          readMetrics.recordEntryReturned();
          return offset;
        }
      }
      slot = (slot + 1) & mask;
    }
    return -1;
  }

  @Override
  public int lookupAll(
      ValueVector keysVector,
      int position,
      long[] out,
      int maxResults,
      Visibility visibility,
      IndexReadContext context) {
    HashIndex.IndexArguments.checkOutput(out, maxResults);
    long offset = lookupPrimary(keysVector, position, visibility, context);
    if (offset < 0) {
      return 0;
    }
    if (maxResults == 0) {
      context.markTruncated();
      return 0;
    }
    out[0] = offset;
    return 1;
  }

  @Override
  public int scanRange(
      ValueVector lowerBound,
      int lowerPosition,
      boolean lowerInclusive,
      ValueVector upperBound,
      int upperPosition,
      boolean upperInclusive,
      long[] out,
      int maxResults,
      Visibility visibility,
      IndexReadContext context) {
    throw new UnsupportedFeatureException(
        StorageContracts.STORAGE_INDEX,
        "rebuilt primary hash index "
            + info.name()
            + " has equality lookup only; no range is emulated");
  }

  int entryCount() {
    return size;
  }

  @Override
  public IndexMetrics.Snapshot metrics() {
    return metrics.snapshot();
  }

  @Override
  public void release() {
    residency.releaseWhenUnpinned();
  }

  @Override
  public RebuiltIndexResidency residency() {
    return residency;
  }

  /**
   * Checks cancellation, starts the read on {@code context}, and pins this index for its window.
   */
  private void begin(IndexReadContext context) {
    IndexCancellation.check(scope);
    context.begin();
    if (!context.pin(residency)) {
      throw new IllegalStateException(
          "rebuilt hash index " + info.name() + " was released; no offset is read");
    }
  }

  private boolean keyEquals(ValueVector keysVector, int position, int slot) {
    return slotKeyEquals(keysVector, position, slot, keyType, keys, keyOffsets, keyLengths, arena);
  }

  private static boolean slotKeyEquals(
      ValueVector keysVector,
      int position,
      int slot,
      IndexKeyEncoding keyType,
      MemorySegment keys,
      MemorySegment keyOffsets,
      MemorySegment keyLengths,
      MemorySegment arena) {
    if (keyType.isString()) {
      // Reads the probe in place: a utf8Bytes slice would allocate per lookup.
      int length = keyLengths.getAtIndex(ValueLayout.JAVA_INT, slot);
      if (keysVector.utf8Length(position) != length) {
        return false;
      }
      long probe = keysVector.utf8Offset(position);
      long offset = keyOffsets.getAtIndex(ValueLayout.JAVA_INT, slot);
      return MemorySegment.mismatch(
              keysVector.dataSnapshot(), probe, probe + length, arena, offset, offset + length)
          == -1;
    }
    long key = keys.getAtIndex(ValueLayout.JAVA_LONG, slot);
    if (keyType.isDate()) {
      return key == keysVector.getInt(position);
    }
    return key == keysVector.getLong(position);
  }

  /** Mutable builder that publishes only after the complete scan succeeds. */
  static final class Builder implements AutoCloseable {
    private final IndexInfo info;
    private final IndexKeyEncoding keyType;
    private final long cardinality;
    private final MemoryScope scope;
    private final IndexMetrics metrics;
    private final RebuildMemory memory;
    private final RebuildMemory.ByteStore arena;
    private int capacity = 16;
    private int size;
    private RebuildMemory.Allocation hashes;
    private RebuildMemory.Allocation rows;
    private RebuildMemory.Allocation used;
    private RebuildMemory.Allocation keys;
    private RebuildMemory.Allocation keyOffsets;
    private RebuildMemory.Allocation keyLengths;
    private boolean published;

    private Builder(
        IndexInfo info,
        IndexKeyEncoding keyType,
        long cardinality,
        MemoryScope scope,
        IndexMetrics metrics,
        RebuildMemory memory) {
      this.info = info;
      this.keyType = keyType;
      this.cardinality = cardinality;
      this.scope = scope;
      this.metrics = metrics;
      this.memory = memory;
      allocateSlots(capacity);
      this.arena =
          keyType.isString()
              ? new RebuildMemory.ByteStore(memory, "rebuild string arena", 256)
              : null;
    }

    void add(ValueVector keysVector, int position, long rowOffset) {
      if (keysVector.isNull(position)) {
        return;
      }
      if (rowOffset < 0 || rowOffset >= cardinality) {
        throw new FormatException(
            "rebuilt hash index "
                + info.name()
                + " saw row "
                + rowOffset
                + " outside table cardinality "
                + cardinality);
      }
      if ((long) (size + 1) * 10 >= (long) capacity * 7) {
        rehash();
      }
      final MemorySegment usedSlots = used.segment();
      final MemorySegment slotHashes = hashes.segment();
      final MemorySegment slotRows = rows.segment();
      final int mask = capacity - 1;
      long hash = IndexKeyCodec.hash(keysVector, position, keyType);
      int slot = (int) (hash & mask);
      while (usedSlots.get(ValueLayout.JAVA_BYTE, slot) != 0) {
        if (slotHashes.getAtIndex(ValueLayout.JAVA_LONG, slot) == hash) {
          metrics.recordKeyComparison();
          if (slotKeyEquals(
              keysVector,
              position,
              slot,
              keyType,
              keys == null ? null : keys.segment(),
              keyOffsets == null ? null : keyOffsets.segment(),
              keyLengths == null ? null : keyLengths.segment(),
              arena == null ? null : arena.segment())) {
            throw new FormatException(
                "rebuilt primary index "
                    + info.name()
                    + " has duplicate key at rows "
                    + slotRows.getAtIndex(ValueLayout.JAVA_LONG, slot)
                    + " and "
                    + rowOffset);
          }
        }
        slot = (slot + 1) & mask;
      }
      slotHashes.setAtIndex(ValueLayout.JAVA_LONG, slot, hash);
      slotRows.setAtIndex(ValueLayout.JAVA_LONG, slot, rowOffset);
      if (keyType.isString()) {
        MemorySegment bytes = keysVector.utf8Bytes(position);
        int offset = arena.add(bytes);
        keyOffsets.segment().setAtIndex(ValueLayout.JAVA_INT, slot, offset);
        keyLengths.segment().setAtIndex(ValueLayout.JAVA_INT, slot, (int) bytes.byteSize());
      } else if (keyType.isDate()) {
        keys.segment().setAtIndex(ValueLayout.JAVA_LONG, slot, keysVector.getInt(position));
      } else {
        keys.segment().setAtIndex(ValueLayout.JAVA_LONG, slot, keysVector.getLong(position));
      }
      usedSlots.set(ValueLayout.JAVA_BYTE, slot, (byte) 1);
      size++;
    }

    RebuiltHashIndex build() {
      IndexCancellation.check(scope);
      RebuiltHashIndex index = new RebuiltHashIndex(this);
      published = true;
      return index;
    }

    @Override
    public void close() {
      if (!published) {
        memory.close();
      }
    }

    private void allocateSlots(int slots) {
      hashes = memory.allocateLongs(slots, "rebuild hash hashes");
      rows = memory.allocateLongs(slots, "rebuild hash rows");
      used = memory.allocateBytes(slots, "rebuild hash occupancy");
      if (!keyType.isString()) {
        keys = memory.allocateLongs(slots, "rebuild fixed keys");
      } else {
        keyOffsets = memory.allocateInts(slots, "rebuild string offsets");
        keyLengths = memory.allocateInts(slots, "rebuild string lengths");
      }
    }

    /**
     * Doubles the slot count: allocates every new buffer first, reinserts, and only then releases
     * the old buffers. A denied growth fails the whole rebuild, which releases every buffer.
     */
    private void rehash() {
      IndexCancellation.check(scope);
      int newCapacity = IndexSizes.grownCapacity(capacity, "rebuild hash capacity");
      RebuildMemory.Allocation oldHashes = hashes;
      RebuildMemory.Allocation oldRows = rows;
      RebuildMemory.Allocation oldUsed = used;
      RebuildMemory.Allocation oldKeys = keys;
      RebuildMemory.Allocation oldKeyOffsets = keyOffsets;
      RebuildMemory.Allocation oldKeyLengths = keyLengths;
      allocateSlots(newCapacity);
      final MemorySegment fromUsed = oldUsed.segment();
      final MemorySegment fromHashes = oldHashes.segment();
      final MemorySegment fromRows = oldRows.segment();
      final MemorySegment toUsed = used.segment();
      final MemorySegment toHashes = hashes.segment();
      final MemorySegment toRows = rows.segment();
      final int newMask = newCapacity - 1;
      for (int slot = 0; slot < capacity; slot++) {
        if ((slot & 255) == 0) {
          IndexCancellation.check(scope);
        }
        if (fromUsed.get(ValueLayout.JAVA_BYTE, slot) == 0) {
          continue;
        }
        long hash = fromHashes.getAtIndex(ValueLayout.JAVA_LONG, slot);
        int target = (int) (hash & newMask);
        while (toUsed.get(ValueLayout.JAVA_BYTE, target) != 0) {
          target = (target + 1) & newMask;
        }
        toHashes.setAtIndex(ValueLayout.JAVA_LONG, target, hash);
        toRows.setAtIndex(
            ValueLayout.JAVA_LONG, target, fromRows.getAtIndex(ValueLayout.JAVA_LONG, slot));
        if (!keyType.isString()) {
          keys.segment()
              .setAtIndex(
                  ValueLayout.JAVA_LONG,
                  target,
                  oldKeys.segment().getAtIndex(ValueLayout.JAVA_LONG, slot));
        } else {
          keyOffsets
              .segment()
              .setAtIndex(
                  ValueLayout.JAVA_INT,
                  target,
                  oldKeyOffsets.segment().getAtIndex(ValueLayout.JAVA_INT, slot));
          keyLengths
              .segment()
              .setAtIndex(
                  ValueLayout.JAVA_INT,
                  target,
                  oldKeyLengths.segment().getAtIndex(ValueLayout.JAVA_INT, slot));
        }
        toUsed.set(ValueLayout.JAVA_BYTE, target, (byte) 1);
      }
      memory.release(oldHashes);
      memory.release(oldRows);
      memory.release(oldUsed);
      memory.release(oldKeys);
      memory.release(oldKeyOffsets);
      memory.release(oldKeyLengths);
      capacity = newCapacity;
    }
  }
}
