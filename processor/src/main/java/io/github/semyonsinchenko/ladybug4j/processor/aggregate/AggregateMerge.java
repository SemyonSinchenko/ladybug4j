package io.github.semyonsinchenko.ladybug4j.processor.aggregate;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.memory.BufferLease;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryOwner;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.accounting.MemorySizes;
import io.github.semyonsinchenko.ladybug4j.common.vector.ScratchBuffers;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateEntries;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateFunction;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateKind;
import io.github.semyonsinchenko.ladybug4j.function.row.FixedWidthValues;
import io.github.semyonsinchenko.ladybug4j.function.row.NestedValues;
import io.github.semyonsinchenko.ladybug4j.function.row.Utf8Values;
import io.github.semyonsinchenko.ladybug4j.processor.Cleanup;
import io.github.semyonsinchenko.ladybug4j.processor.join.HashTable;
import io.github.semyonsinchenko.ladybug4j.processor.result.RowBuffer;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * The merge of one hash-table partition's runs: an open-addressing directory of {@code
 * nextPowerOfTwo(2 * entries)} slots, each holding an entry handle plus one, that finds the first
 * entry, the representative, of each key, and a bitmap marking the entries combined into a
 * representative. Both live in one buffer leased per partition and released before the next
 * partition.
 *
 * <p>Lifetime: one merge of one partition on one thread; {@link #close()} is idempotent.
 */
public final class AggregateMerge implements AutoCloseable {

  private final MemoryOwner owner;
  private final BufferLease lease;
  private final MemorySegment directory;
  private final MemorySegment merged;
  private final long slotMask;
  private final NestedValues[] nestedKeys;
  private long duplicates;

  /**
   * A directory for {@code entries} entries of one table, with a merged bitmap when {@code bitmap}
   * is set; {@code nestedKeys} is that table's {@link HashTable#newNestedKeys} of the merging
   * thread.
   */
  public AggregateMerge(
      long entries,
      boolean bitmap,
      NestedValues[] nestedKeys,
      MemoryGovernor governor,
      MemoryScope scope) {
    this.nestedKeys = nestedKeys;
    long slots = Long.highestOneBit(Math.max(1, entries) * 2 - 1) << 1;
    long directoryBytes = MemorySizes.checkedMultiply(slots, Long.BYTES);
    long bitmapBytes = bitmap ? (entries + 63) / 64 * Long.BYTES : 0;
    ScratchBuffers.Allocation allocated =
        ScratchBuffers.allocate(
            MemorySizes.checkedAdd(directoryBytes, bitmapBytes), governor, scope);
    this.lease = allocated.lease();
    this.owner = allocated.owner();
    MemorySegment region = lease.segment();
    this.directory = region.asSlice(0, directoryBytes);
    this.merged = region.asSlice(directoryBytes, bitmapBytes);
    this.slotMask = slots - 1;
  }

  /** The entries {@link #findOrInsert} found an earlier entry with equal keys for. */
  long duplicates() {
    return duplicates;
  }

  /** The leased bytes. */
  long bytes() {
    return owner.size();
  }

  /**
   * The representative of {@code entry}'s keys among the entries offered so far, or {@link
   * HashTable#NO_ENTRY} after making {@code entry} the representative of its keys.
   */
  public long findOrInsert(HashTable table, long entry) {
    long hash = table.hash(entry);
    long slot = hash & slotMask;
    while (true) {
      long word = directory.getAtIndex(NativeLayouts.LE_LONG, slot);
      if (word == 0) {
        directory.setAtIndex(NativeLayouts.LE_LONG, slot, entry + 1);
        return HashTable.NO_ENTRY;
      }
      long representative = word - 1;
      if (table.hash(representative) == hash
          && table.entryKeysEqual(representative, entry, nestedKeys)) {
        duplicates++;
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
          && table.prefixKeysEqual(representative, other, otherEntry, keyCount, nestedKeys)) {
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
      if (function.kind() == AggregateKind.COUNT) {
        // COUNT ignores the value, so any argument form is accepted.
        for (long local = 0; local < rows; local++) {
          long entry = partitionBits | chunkBits | local;
          if (locateGroup(
              distinct, p, c, keyCount, groupTable, groups, target, entry, keys, local)) {
            function.addValue(target, 0, 0);
          }
        }
        continue;
      }
      // One value-form dispatch per DISTINCT column, then one loop per form.
      switch (keys.form(keyCount)) {
        case BOOLEAN -> {
          for (long local = 0; local < rows; local++) {
            long entry = partitionBits | chunkBits | local;
            if (!locateGroup(
                distinct, p, c, keyCount, groupTable, groups, target, entry, keys, local)) {
              continue;
            }
            function.addValue(target, 0, keys.booleanAt(local, keyCount) ? 1 : 0);
          }
        }
        case FIXED_1 -> {
          for (long local = 0; local < rows; local++) {
            long entry = partitionBits | chunkBits | local;
            if (!locateGroup(
                distinct, p, c, keyCount, groupTable, groups, target, entry, keys, local)) {
              continue;
            }
            function.addValue(target, 0, FixedWidthValues.byteAt(keys.values(keyCount), local));
          }
        }
        case FIXED_2 -> {
          for (long local = 0; local < rows; local++) {
            long entry = partitionBits | chunkBits | local;
            if (!locateGroup(
                distinct, p, c, keyCount, groupTable, groups, target, entry, keys, local)) {
              continue;
            }
            function.addValue(target, 0, FixedWidthValues.shortAt(keys.values(keyCount), local));
          }
        }
        case FIXED_4 -> {
          for (long local = 0; local < rows; local++) {
            long entry = partitionBits | chunkBits | local;
            if (!locateGroup(
                distinct, p, c, keyCount, groupTable, groups, target, entry, keys, local)) {
              continue;
            }
            function.addValue(target, 0, FixedWidthValues.intAt(keys.values(keyCount), local));
          }
        }
        case FIXED_8 -> {
          for (long local = 0; local < rows; local++) {
            long entry = partitionBits | chunkBits | local;
            if (!locateGroup(
                distinct, p, c, keyCount, groupTable, groups, target, entry, keys, local)) {
              continue;
            }
            function.addValue(
                target, 0, FixedWidthValues.longValueAt(keys.values(keyCount), local));
          }
        }
        case FIXED_16 -> {
          MemorySegment values = keys.values(keyCount);
          for (long local = 0; local < rows; local++) {
            long entry = partitionBits | chunkBits | local;
            if (!locateGroup(
                distinct, p, c, keyCount, groupTable, groups, target, entry, keys, local)) {
              continue;
            }
            function.addInt128(
                target,
                0,
                FixedWidthValues.int128LowAt(values, local),
                FixedWidthValues.int128HighAt(values, local));
          }
        }
        case UTF8 -> {
          MemorySegment bytes = keys.bytes(keyCount);
          MemorySegment ends = keys.offsets(keyCount);
          for (long local = 0; local < rows; local++) {
            long entry = partitionBits | chunkBits | local;
            if (!locateGroup(
                distinct, p, c, keyCount, groupTable, groups, target, entry, keys, local)) {
              continue;
            }
            long start = Utf8Values.start(ends, local);
            function.addString(target, 0, bytes, start, Utf8Values.length(ends, local));
          }
        }
        case INTERNAL_ID ->
            throw new IllegalStateException(function.kind() + " over an internal ID");
        // Aggregate admission accepts no nested argument; only COUNT, handled above, ignores it.
        case LIST, FIXED_LIST, STRUCT, DENSE_UNION ->
            throw new IllegalStateException(function.kind() + " over a nested value");
      }
    }
  }

  /**
   * Finds the distinct entry's group and points {@code target} entry 0 at it; {@code false} when
   * the entry was already seen or its argument value is null.
   */
  private boolean locateGroup(
      HashTable distinct,
      int p,
      int c,
      int keyCount,
      HashTable groupTable,
      AggregateMerge groups,
      AggregateEntries target,
      long entry,
      RowBuffer keys,
      long local) {
    if (findOrInsert(distinct, entry) != HashTable.NO_ENTRY || keys.isNull(local, keyCount)) {
      return false;
    }
    if (keyCount > 0) {
      long groupHash = FixedWidthValues.longValueAt(distinct.chunkPayloads(p, c).values(0), local);
      groupTable.locate(groups.find(groupTable, groupHash, distinct, entry, keyCount), target, 0);
    }
    return true;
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
