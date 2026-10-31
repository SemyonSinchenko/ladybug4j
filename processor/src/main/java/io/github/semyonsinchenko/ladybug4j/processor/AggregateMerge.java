package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.memory.BufferLease;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryOwner;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemorySizes;
import io.github.semyonsinchenko.ladybug4j.common.vector.ScratchBuffers;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateEntries;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateFunction;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateKind;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * The merge of one hash-table partition's runs (change 43 design D5): an open-addressing directory
 * of {@code nextPowerOfTwo(2 * entries)} slots, each holding an entry handle plus one, that finds
 * the first entry, the representative, of each key, and a bitmap marking the entries combined into
 * a representative. Both live in one buffer leased per partition and released before the next
 * partition.
 *
 * <p>Lifetime: one merge of one partition on one thread; {@link #close()} is idempotent.
 */
final class AggregateMerge implements AutoCloseable {

  private final MemoryOwner owner;
  private final BufferLease lease;
  private final MemorySegment directory;
  private final MemorySegment merged;
  private final long slotMask;

  /** A directory for {@code entries} entries, with a merged bitmap when {@code bitmap} is set. */
  AggregateMerge(long entries, boolean bitmap, MemoryGovernor governor, MemoryScope scope) {
    long slots = Long.highestOneBit(Math.max(1, entries) * 2 - 1) << 1;
    long directoryBytes = MemorySizes.checkedMultiply(slots, Long.BYTES);
    long bitmapBytes = bitmap ? (entries + 63) / 64 * Long.BYTES : 0;
    MemoryOwner allocated =
        ScratchBuffers.allocate(
            MemorySizes.checkedAdd(directoryBytes, bitmapBytes), governor, scope);
    try {
      this.lease = allocated.lease();
    } catch (RuntimeException | Error failure) {
      allocated.close();
      throw failure;
    }
    this.owner = allocated;
    MemorySegment region = lease.segment();
    this.directory = region.asSlice(0, directoryBytes);
    this.merged = region.asSlice(directoryBytes, bitmapBytes);
    this.slotMask = slots - 1;
  }

  /** The leased bytes. */
  long bytes() {
    return owner.size();
  }

  /**
   * The representative of {@code entry}'s keys among the entries offered so far, or {@link
   * HashTable#NO_ENTRY} after making {@code entry} the representative of its keys.
   */
  long findOrInsert(HashTable table, long entry) {
    long hash = table.hash(entry);
    long slot = hash & slotMask;
    while (true) {
      long word = directory.getAtIndex(NativeLayouts.LE_LONG, slot);
      if (word == 0) {
        directory.setAtIndex(NativeLayouts.LE_LONG, slot, entry + 1);
        return HashTable.NO_ENTRY;
      }
      long representative = word - 1;
      if (table.hash(representative) == hash && table.entryKeysEqual(representative, entry)) {
        return representative;
      }
      slot = (slot + 1) & slotMask;
    }
  }

  /**
   * The representative in {@code table} whose hash is {@code hash} and whose keys equal the first
   * {@code keyCount} keys of {@code otherEntry} of {@code other}.
   *
   * @throws IllegalStateException when there is none: every distinct entry has its group
   */
  long find(HashTable table, long hash, HashTable other, long otherEntry, int keyCount) {
    long slot = hash & slotMask;
    while (true) {
      long word = directory.getAtIndex(NativeLayouts.LE_LONG, slot);
      if (word == 0) {
        throw new IllegalStateException("a distinct entry without its group");
      }
      long representative = word - 1;
      if (table.hash(representative) == hash
          && table.prefixKeysEqual(representative, other, otherEntry, keyCount)) {
        return representative;
      }
      slot = (slot + 1) & slotMask;
    }
  }

  void markMerged(long ordinal) {
    long at = ordinal >>> 3;
    int bits = merged.get(ValueLayout.JAVA_BYTE, at);
    merged.set(ValueLayout.JAVA_BYTE, at, (byte) (bits | (1 << (ordinal & 7))));
  }

  boolean isMerged(long ordinal) {
    return ((merged.get(ValueLayout.JAVA_BYTE, ordinal >>> 3) >>> (ordinal & 7)) & 1) != 0;
  }

  /**
   * Applies every distinct, non-null argument of partition {@code p} of {@code distinct}, the table
   * of {@code DISTINCT} aggregate {@code function} keyed by {@code keyCount} group keys and the
   * argument, to its group's state: the representative found in {@code groups} (whose payload
   * column 0 holds the group hash) or, with no group keys, entry 0 of {@code target}. Duplicates
   * are found through this merge's directory; the argument is added once, multiplicity 1.
   */
  void applyDistinct(
      HashTable distinct,
      int p,
      int keyCount,
      AggregateFunction function,
      AggregateMerge groups,
      HashTable groupTable,
      AggregateEntries target) {
    long partitionBits = (long) p << HashTable.REFERENCE_BITS;
    for (int c = 0; c < distinct.chunkCount(p); c++) {
      RowBuffer keys = distinct.chunkKeys(p, c);
      long rows = distinct.chunkRows(p, c);
      long chunkBits = (long) c << distinct.chunkShift;
      for (long local = 0; local < rows; local++) {
        long entry = partitionBits | chunkBits | local;
        if (findOrInsert(distinct, entry) != HashTable.NO_ENTRY || keys.isNull(local, keyCount)) {
          continue;
        }
        if (keyCount > 0) {
          long groupHash = distinct.chunkPayloads(p, c).getFixed(local, 0);
          groupTable.locate(
              groups.find(groupTable, groupHash, distinct, entry, keyCount), target, 0);
        }
        applyValue(function, target, keys, keyCount, local);
      }
    }
  }

  private static void applyValue(
      AggregateFunction function, AggregateEntries target, RowBuffer keys, int column, long row) {
    if (function.kind() == AggregateKind.COUNT) {
      function.addValue(target, 0, 0);
      return;
    }
    switch (keys.kind(column)) {
      case BOOLEAN -> function.addValue(target, 0, keys.booleanAt(row, column) ? 1 : 0);
      case FIXED -> function.addValue(target, 0, keys.getFixed(row, column));
      case STRING -> {
        MemorySegment ends = keys.offsets(column);
        long start = ends.get(NativeLayouts.LE_LONG, row << 3);
        long end = ends.get(NativeLayouts.LE_LONG, (row + 1) << 3);
        function.addString(target, 0, keys.bytes(column), start, (int) (end - start));
      }
      case INTERNAL_ID -> throw new IllegalStateException(function.kind() + " over an internal ID");
    }
  }

  @Override
  public void close() {
    RuntimeException failure = Cleanup.close(lease, null);
    failure = Cleanup.close(owner, failure);
    if (failure != null) {
      throw failure;
    }
  }
}
