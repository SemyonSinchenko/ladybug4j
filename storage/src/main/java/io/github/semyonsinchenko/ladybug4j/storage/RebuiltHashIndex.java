package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.List;

/**
 * A process-local, primitive open-addressing primary index rebuilt from committed node scans.
 *
 * <p>Fixed-width keys use primitive key/hash/row arrays; string keys use raw UTF-8 bytes in a
 * governor-accounted byte arena. There is no {@code HashMap<String, Long>} and no boxed key or
 * result record on the lookup path. Inserts detect duplicate visible primary keys, and lookups
 * apply cardinality and visibility before publishing an offset.
 *
 * <p>Lifetime: owned by one {@link IndexStore} and released by {@link #release()}.
 */
final class RebuiltHashIndex implements OwnedIndex {

  private final IndexInfo info;
  private final IndexKeyEncoding keyType;
  private final long cardinality;
  private final MemoryScope scope;
  private final IndexMetrics metrics;
  private final RebuildMemory memory;
  private final RebuildMemory.Allocation hashesAllocation;
  private final RebuildMemory.Allocation rowsAllocation;
  private final RebuildMemory.Allocation usedAllocation;
  private final RebuildMemory.Allocation keysAllocation;
  private final RebuildMemory.Allocation keyOffsetsAllocation;
  private final RebuildMemory.Allocation keyLengthsAllocation;
  private final RebuildMemory.ByteStore arena;
  private final long[] hashes;
  private final long[] rows;
  private final byte[] used;
  private final long[] keys;
  private final int[] keyOffsets;
  private final int[] keyLengths;
  private final int capacity;
  private final int size;
  private volatile boolean closed;

  private RebuiltHashIndex(
      IndexInfo info,
      IndexKeyEncoding keyType,
      long cardinality,
      MemoryScope scope,
      IndexMetrics metrics,
      RebuildMemory memory,
      RebuildMemory.Allocation hashesAllocation,
      RebuildMemory.Allocation rowsAllocation,
      RebuildMemory.Allocation usedAllocation,
      RebuildMemory.Allocation keysAllocation,
      RebuildMemory.Allocation keyOffsetsAllocation,
      RebuildMemory.Allocation keyLengthsAllocation,
      RebuildMemory.ByteStore arena,
      long[] hashes,
      long[] rows,
      byte[] used,
      long[] keys,
      int[] keyOffsets,
      int[] keyLengths,
      int capacity,
      int size) {
    this.info = info;
    this.keyType = keyType;
    this.cardinality = cardinality;
    this.scope = scope;
    this.metrics = metrics;
    this.memory = memory;
    this.hashesAllocation = hashesAllocation;
    this.rowsAllocation = rowsAllocation;
    this.usedAllocation = usedAllocation;
    this.keysAllocation = keysAllocation;
    this.keyOffsetsAllocation = keyOffsetsAllocation;
    this.keyLengthsAllocation = keyLengthsAllocation;
    this.arena = arena;
    this.hashes = hashes;
    this.rows = rows;
    this.used = used;
    this.keys = keys;
    this.keyOffsets = keyOffsets;
    this.keyLengths = keyLengths;
    this.capacity = capacity;
    this.size = size;
    metrics.setMode(IndexAccessMode.REBUILT);
    metrics.recordRebuild(size, memory.bytes(), 0);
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
    ensureOpen();
    context.begin();
    if (keysVector.isNull(position)) {
      return -1;
    }
    IndexMetrics readMetrics = context.metrics();
    long hash = IndexKeyCodec.hash(keysVector, position, keyType);
    int slot = (int) (hash & (capacity - 1));
    int probes = 0;
    while (used[slot] != 0) {
      if ((probes++ & 255) == 0) {
        IndexCancellation.check(scope);
      }
      readMetrics.recordSlotProbe();
      if (hashes[slot] == hash) {
        readMetrics.recordKeyComparison();
      }
      if (hashes[slot] == hash && keyEquals(keysVector, position, slot)) {
        long offset = rows[slot];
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
      slot = (slot + 1) & (capacity - 1);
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
  public synchronized void release() {
    if (!closed) {
      closed = true;
      memory.close();
    }
  }

  private void ensureOpen() {
    IndexCancellation.check(scope);
    if (closed) {
      throw new IllegalStateException("rebuilt hash index " + info.name() + " is closed");
    }
  }

  private boolean keyEquals(ValueVector keysVector, int position, int slot) {
    if (keyType.isString()) {
      MemorySegment bytes = keysVector.utf8Bytes(position);
      int offset = keyOffsets[slot];
      int length = keyLengths[slot];
      if (bytes.byteSize() != length) {
        return false;
      }
      byte[] data = arena.data();
      for (int i = 0; i < length; i++) {
        if (bytes.get(ValueLayout.JAVA_BYTE, i) != data[offset + i]) {
          return false;
        }
      }
      return true;
    }
    if (keyType.isDate()) {
      return keys[slot] == keysVector.getInt(position);
    }
    return keys[slot] == keysVector.getLong(position);
  }

  /** Mutable builder that publishes only after the complete scan succeeds. */
  static final class Builder implements AutoCloseable {
    private final IndexInfo info;
    private final IndexKeyEncoding keyType;
    private final long cardinality;
    private final MemoryScope scope;
    private final IndexMetrics metrics;
    private final RebuildMemory memory;
    private int capacity = 16;
    private int size;
    private RebuildMemory.Allocation hashesAllocation;
    private RebuildMemory.Allocation rowsAllocation;
    private RebuildMemory.Allocation usedAllocation;
    private RebuildMemory.Allocation keysAllocation;
    private RebuildMemory.Allocation keyOffsetsAllocation;
    private RebuildMemory.Allocation keyLengthsAllocation;
    private long[] hashes;
    private long[] rows;
    private byte[] used;
    private long[] keys;
    private int[] keyOffsets;
    private int[] keyLengths;
    private final RebuildMemory.ByteStore arena;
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
      allocate(capacity);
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
      long hash = IndexKeyCodec.hash(keysVector, position, keyType);
      int slot = (int) (hash & (capacity - 1));
      while (used[slot] != 0) {
        if (hashes[slot] == hash) {
          metrics.recordKeyComparison();
        }
        if (hashes[slot] == hash && keyEquals(keysVector, position, slot)) {
          throw new FormatException(
              "rebuilt primary index "
                  + info.name()
                  + " has duplicate key at rows "
                  + rows[slot]
                  + " and "
                  + rowOffset);
        }
        slot = (slot + 1) & (capacity - 1);
      }
      hashes[slot] = hash;
      rows[slot] = rowOffset;
      if (keyType.isString()) {
        MemorySegment bytes = keysVector.utf8Bytes(position);
        keyOffsets[slot] = arena.size();
        keyLengths[slot] = (int) bytes.byteSize();
        arena.add(bytes);
      } else if (keyType.isDate()) {
        keys[slot] = keysVector.getInt(position);
      } else {
        keys[slot] = keysVector.getLong(position);
      }
      used[slot] = 1;
      size++;
    }

    RebuiltHashIndex build() {
      IndexCancellation.check(scope);
      RebuiltHashIndex index =
          new RebuiltHashIndex(
              info,
              keyType,
              cardinality,
              scope,
              metrics,
              memory,
              hashesAllocation,
              rowsAllocation,
              usedAllocation,
              keysAllocation,
              keyOffsetsAllocation,
              keyLengthsAllocation,
              arena,
              hashes,
              rows,
              used,
              keys,
              keyOffsets,
              keyLengths,
              capacity,
              size);
      published = true;
      return index;
    }

    @Override
    public void close() {
      if (!published) {
        memory.close();
      }
    }

    private boolean keyEquals(ValueVector keysVector, int position, int slot) {
      if (keyType.isString()) {
        MemorySegment bytes = keysVector.utf8Bytes(position);
        int offset = keyOffsets[slot];
        int length = keyLengths[slot];
        if (bytes.byteSize() != length) {
          return false;
        }
        byte[] data = arena.data();
        for (int i = 0; i < length; i++) {
          if (bytes.get(ValueLayout.JAVA_BYTE, i) != data[offset + i]) {
            return false;
          }
        }
        return true;
      }
      if (keyType.isDate()) {
        return keys[slot] == keysVector.getInt(position);
      }
      return keys[slot] == keysVector.getLong(position);
    }

    private void allocate(int newCapacity) {
      hashesAllocation = memory.allocateLongArray(newCapacity, "rebuild hash hashes");
      rowsAllocation = memory.allocateLongArray(newCapacity, "rebuild hash rows");
      usedAllocation = memory.allocateByteArray(newCapacity, "rebuild hash occupancy");
      hashes = hashesAllocation.longs();
      rows = rowsAllocation.longs();
      used = usedAllocation.bytesArray();
      if (!keyType.isString()) {
        keysAllocation = memory.allocateLongArray(newCapacity, "rebuild fixed keys");
        keys = keysAllocation.longs();
      } else {
        keyOffsetsAllocation = memory.allocateIntArray(newCapacity, "rebuild string offsets");
        keyLengthsAllocation = memory.allocateIntArray(newCapacity, "rebuild string lengths");
        keyOffsets = keyOffsetsAllocation.ints();
        keyLengths = keyLengthsAllocation.ints();
      }
    }

    private void rehash() {
      IndexCancellation.check(scope);
      int newCapacity = IndexSizes.grownCapacity(capacity, "rebuild hash capacity");
      RebuildMemory.Allocation newHashesAllocation =
          memory.allocateLongArray(newCapacity, "rebuild hash hashes");
      RebuildMemory.Allocation newRowsAllocation =
          memory.allocateLongArray(newCapacity, "rebuild hash rows");
      RebuildMemory.Allocation newUsedAllocation =
          memory.allocateByteArray(newCapacity, "rebuild hash occupancy");
      RebuildMemory.Allocation newKeysAllocation = null;
      RebuildMemory.Allocation newKeyOffsetsAllocation = null;
      RebuildMemory.Allocation newKeyLengthsAllocation = null;
      long[] newHashes = newHashesAllocation.longs();
      long[] newRows = newRowsAllocation.longs();
      byte[] newUsed = newUsedAllocation.bytesArray();
      long[] newKeys = null;
      int[] newKeyOffsets = null;
      int[] newKeyLengths = null;
      if (!keyType.isString()) {
        newKeysAllocation = memory.allocateLongArray(newCapacity, "rebuild fixed keys");
        newKeys = newKeysAllocation.longs();
      } else {
        newKeyOffsetsAllocation = memory.allocateIntArray(newCapacity, "rebuild string offsets");
        newKeyLengthsAllocation = memory.allocateIntArray(newCapacity, "rebuild string lengths");
        newKeyOffsets = newKeyOffsetsAllocation.ints();
        newKeyLengths = newKeyLengthsAllocation.ints();
      }
      for (int slot = 0; slot < capacity; slot++) {
        if ((slot & 255) == 0) {
          IndexCancellation.check(scope);
        }
        if (used[slot] == 0) {
          continue;
        }
        int target = (int) (hashes[slot] & (newCapacity - 1));
        while (newUsed[target] != 0) {
          target = (target + 1) & (newCapacity - 1);
        }
        newHashes[target] = hashes[slot];
        newRows[target] = rows[slot];
        if (!keyType.isString()) {
          newKeys[target] = keys[slot];
        } else {
          newKeyOffsets[target] = keyOffsets[slot];
          newKeyLengths[target] = keyLengths[slot];
        }
        newUsed[target] = 1;
      }
      memory.release(hashesAllocation);
      memory.release(rowsAllocation);
      memory.release(usedAllocation);
      if (keysAllocation != null) {
        memory.release(keysAllocation);
      }
      if (keyOffsetsAllocation != null) {
        memory.release(keyOffsetsAllocation);
      }
      if (keyLengthsAllocation != null) {
        memory.release(keyLengthsAllocation);
      }
      hashesAllocation = newHashesAllocation;
      rowsAllocation = newRowsAllocation;
      usedAllocation = newUsedAllocation;
      keysAllocation = newKeysAllocation;
      keyOffsetsAllocation = newKeyOffsetsAllocation;
      keyLengthsAllocation = newKeyLengthsAllocation;
      hashes = newHashes;
      rows = newRows;
      used = newUsed;
      keys = newKeys;
      keyOffsets = newKeyOffsets;
      keyLengths = newKeyLengths;
      capacity = newCapacity;
    }
  }
}
