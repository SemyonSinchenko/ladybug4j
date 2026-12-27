package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexAccessMode;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexInfo;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexMetrics;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexStorageEntry;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.List;

/**
 * A process-local ordered index rebuilt from committed node scans: native order-preserving encoded
 * keys in one off-heap byte arena plus off-heap key-offset/length/row columns and a primitive merge
 * sort permutation, all leased from the store's {@code DERIVED} governor.
 *
 * <p>Equality and range lookup are binary searches over the sorted permutation; a range returns
 * encoded-key-then-offset order, preserves duplicates across distinct rows, applies visibility and
 * cardinality, and reports deterministic cap truncation. No {@code TreeMap<byte[], Long>} or Java
 * object per key is used, and the heap holds a constant number of objects whatever the entry count.
 *
 * <p>Lifetime: owned by one {@link IndexSlot}. Every lookup pins the index through its read
 * context's window; eviction and {@link #release()} free the memory only while it is unpinned, and
 * a lookup through a stale reference fails with {@link IllegalStateException}.
 */
final class RebuiltOrderedIndex implements OwnedIndex {

  private final IndexInfo info;
  private final IndexKeyEncoding keyType;
  private final long cardinality;
  private final MemoryScope scope;
  private final IndexMetrics metrics;
  private final RebuiltIndexResidency residency;
  private final MemorySegment keyOffsets;
  private final MemorySegment keyLengths;
  private final MemorySegment rows;
  private final MemorySegment arena;
  private final MemorySegment sorted;
  private final int count;

  private RebuiltOrderedIndex(Builder builder, MemorySegment sorted, int count) {
    this.info = builder.info;
    this.keyType = builder.keyType;
    this.cardinality = builder.cardinality;
    this.scope = builder.scope;
    this.metrics = builder.metrics;
    this.keyOffsets = builder.keyOffsets.segment();
    this.keyLengths = builder.keyLengths.segment();
    this.rows = builder.rows.segment();
    this.arena = builder.arena.segment();
    this.sorted = sorted;
    this.count = count;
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
    return true;
  }

  @Override
  public List<IndexStorageEntry> storageEntries() {
    return List.of();
  }

  @Override
  public long lookupPrimary(
      ValueVector keys, int position, Visibility visibility, IndexReadContext context) {
    long[] pair = context.primaryPair();
    int found = lookupAll(keys, position, pair, 2, visibility, context);
    if (found == 0) {
      return -1;
    }
    if (found > 1) {
      throw new FormatException(
          "rebuilt ordered primary index " + info.name() + " has duplicate visible keys");
    }
    return pair[0];
  }

  @Override
  public int lookupAll(
      ValueVector keys,
      int position,
      long[] out,
      int maxResults,
      Visibility visibility,
      IndexReadContext context) {
    HashIndex.IndexArguments.checkOutput(out, maxResults);
    begin(context);
    if (keys.isNull(position)) {
      return 0;
    }
    int keyLength = IndexKeyCodec.encodedLength(keys, position, keyType);
    byte[] key = context.probeKey(keyLength);
    IndexKeyCodec.encodeInto(keys, position, keyType, key, 0);
    IndexMetrics readMetrics = context.metrics();
    int index = lowerBound(key, keyLength, readMetrics);
    int returned = 0;
    int checked = 0;
    while (index < count && compareToEntry(key, keyLength, index, readMetrics) == 0) {
      if ((checked++ & 255) == 0) {
        IndexCancellation.check(scope);
      }
      long offset = rowAt(index);
      validateOffset(offset);
      if (!visibility.isVisible(offset)) {
        readMetrics.recordEntryHidden();
      } else {
        if (returned == maxResults) {
          context.markTruncated();
          return returned;
        }
        out[returned++] = offset;
        readMetrics.recordEntryReturned();
      }
      index++;
    }
    return returned;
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
    HashIndex.IndexArguments.checkOutput(out, maxResults);
    begin(context);
    if (HashIndex.IndexArguments.hasNullBound(
        lowerBound, lowerPosition, upperBound, upperPosition)) {
      return 0;
    }
    IndexMetrics readMetrics = context.metrics();
    byte[] lower = null;
    int lowerLength = 0;
    if (HashIndex.IndexArguments.hasBound(lowerBound, lowerPosition)) {
      lowerLength = IndexKeyCodec.encodedLength(lowerBound, lowerPosition, keyType);
      lower = context.probeKey(lowerLength);
      IndexKeyCodec.encodeInto(lowerBound, lowerPosition, keyType, lower, 0);
    }
    byte[] upper = null;
    int upperLength = 0;
    if (HashIndex.IndexArguments.hasBound(upperBound, upperPosition)) {
      upperLength = IndexKeyCodec.encodedLength(upperBound, upperPosition, keyType);
      upper = context.upperKey(upperLength);
      IndexKeyCodec.encodeInto(upperBound, upperPosition, keyType, upper, 0);
    }
    if (lower != null && upper != null) {
      int comparison = IndexKeyCodec.compareUnsigned(lower, lowerLength, upper, upperLength);
      if (comparison > 0 || (comparison == 0 && (!lowerInclusive || !upperInclusive))) {
        return 0;
      }
    }
    int index;
    if (lower == null) {
      index = 0;
    } else if (lowerInclusive) {
      index = lowerBound(lower, lowerLength, readMetrics);
    } else {
      index = upperBound(lower, lowerLength, readMetrics);
    }
    int returned = 0;
    int checked = 0;
    while (index < count) {
      if ((checked++ & 255) == 0) {
        IndexCancellation.check(scope);
      }
      if (upper != null) {
        int comparison = compareToEntry(upper, upperLength, index, readMetrics);
        if (comparison < 0 || (comparison == 0 && !upperInclusive)) {
          break;
        }
      }
      long offset = rowAt(index);
      validateOffset(offset);
      if (!visibility.isVisible(offset)) {
        readMetrics.recordEntryHidden();
      } else {
        if (returned == maxResults) {
          context.markTruncated();
          break;
        }
        out[returned++] = offset;
        readMetrics.recordEntryReturned();
      }
      index++;
    }
    return returned;
  }

  int entryCount() {
    return count;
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
          "rebuilt ordered index " + info.name() + " was released; no offset is read");
    }
  }

  private long rowAt(int sortedIndex) {
    return rows.getAtIndex(
        ValueLayout.JAVA_LONG, sorted.getAtIndex(ValueLayout.JAVA_INT, sortedIndex));
  }

  private void validateOffset(long offset) {
    if (offset < 0 || offset >= cardinality) {
      throw new FormatException(
          "rebuilt ordered index "
              + info.name()
              + " points at row "
              + offset
              + " outside table cardinality "
              + cardinality);
    }
  }

  private int lowerBound(byte[] key, int keyLength, IndexMetrics readMetrics) {
    int low = 0;
    int high = count;
    while (low < high) {
      int mid = (low + high) >>> 1;
      int comparison = compareToEntry(key, keyLength, mid, readMetrics);
      if (comparison <= 0) {
        high = mid;
      } else {
        low = mid + 1;
      }
    }
    return low;
  }

  private int upperBound(byte[] key, int keyLength, IndexMetrics readMetrics) {
    int low = 0;
    int high = count;
    while (low < high) {
      int mid = (low + high) >>> 1;
      int comparison = compareToEntry(key, keyLength, mid, readMetrics);
      if (comparison < 0) {
        high = mid;
      } else {
        low = mid + 1;
      }
    }
    return low;
  }

  private int compareToEntry(byte[] key, int keyLength, int sortedIndex, IndexMetrics readMetrics) {
    readMetrics.recordKeyComparison();
    int entry = sorted.getAtIndex(ValueLayout.JAVA_INT, sortedIndex);
    return IndexKeyCodec.compareUnsigned(
        key,
        keyLength,
        arena,
        keyOffsets.getAtIndex(ValueLayout.JAVA_INT, entry),
        keyLengths.getAtIndex(ValueLayout.JAVA_INT, entry));
  }

  /** Mutable builder; publishes only after the complete scan and sort succeed. */
  static final class Builder implements AutoCloseable {
    private final IndexInfo info;
    private final IndexKeyEncoding keyType;
    private final long cardinality;
    private final MemoryScope scope;
    private final IndexMetrics metrics;
    private final RebuildMemory memory;
    private final RebuildMemory.IntStore keyOffsets;
    private final RebuildMemory.IntStore keyLengths;
    private final RebuildMemory.LongStore rows;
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
      this.keyOffsets = new RebuildMemory.IntStore(memory, "rebuild key offsets", 64);
      this.keyLengths = new RebuildMemory.IntStore(memory, "rebuild key lengths", 64);
      this.rows = new RebuildMemory.LongStore(memory, "rebuild row offsets", 64);
      this.arena = new RebuildMemory.ByteStore(memory, "rebuild key arena", 512);
    }

    void add(ValueVector keys, int position, long rowOffset) {
      if (keys.isNull(position)) {
        return;
      }
      if (rowOffset < 0 || rowOffset >= cardinality) {
        throw new FormatException(
            "rebuilt ordered index "
                + info.name()
                + " saw row "
                + rowOffset
                + " outside table cardinality "
                + cardinality);
      }
      int keyLength;
      try {
        keyLength = IndexKeyCodec.encodedLength(keys, position, keyType);
      } catch (IllegalArgumentException oversized) {
        throw new IndexRebuildDeniedException(
            "row " + rowOffset + " of index " + info.name() + ": " + oversized.getMessage(),
            oversized);
      }
      int keyOffset = arena.appendSpace(keyLength);
      IndexKeyCodec.encodeInto(keys, position, keyType, arena.segment(), keyOffset);
      keyOffsets.add(keyOffset);
      keyLengths.add(keyLength);
      rows.add(rowOffset);
    }

    RebuiltOrderedIndex build() {
      IndexCancellation.check(scope);
      int count = rows.size();
      RebuildMemory.Allocation order =
          memory.allocateInts(Math.max(1, count), "rebuild sort order");
      RebuildMemory.Allocation temp =
          memory.allocateInts(Math.max(1, count), "rebuild sort scratch");
      MemorySegment source = order.segment();
      MemorySegment destination = temp.segment();
      for (int i = 0; i < count; i++) {
        source.setAtIndex(ValueLayout.JAVA_INT, i, i);
      }
      final MemorySegment keyData = arena.segment();
      final MemorySegment offsets = keyOffsets.segment();
      final MemorySegment lengths = keyLengths.segment();
      final MemorySegment rowOffsets = rows.segment();
      int checks = 0;
      for (int width = 1; width < count; width = width > count / 2 ? count : width * 2) {
        IndexCancellation.check(scope);
        for (int start = 0; start < count; start += width * 2) {
          if ((checks++ & 255) == 0) {
            IndexCancellation.check(scope);
          }
          int middle = Math.min(start + width, count);
          int end = Math.min(start + width * 2, count);
          merge(keyData, offsets, lengths, rowOffsets, source, destination, start, middle, end);
        }
        MemorySegment swap = source;
        source = destination;
        destination = swap;
      }
      RebuiltOrderedIndex index = new RebuiltOrderedIndex(this, source, count);
      published = true;
      return index;
    }

    @Override
    public void close() {
      if (!published) {
        memory.close();
      }
    }

    private static void merge(
        MemorySegment keyData,
        MemorySegment offsets,
        MemorySegment lengths,
        MemorySegment rowOffsets,
        MemorySegment source,
        MemorySegment destination,
        int start,
        int middle,
        int end) {
      int left = start;
      int right = middle;
      int out = start;
      while (left < middle && right < end) {
        int leftEntry = source.getAtIndex(ValueLayout.JAVA_INT, left);
        int rightEntry = source.getAtIndex(ValueLayout.JAVA_INT, right);
        if (compareEntries(keyData, offsets, lengths, rowOffsets, leftEntry, rightEntry) <= 0) {
          destination.setAtIndex(ValueLayout.JAVA_INT, out++, leftEntry);
          left++;
        } else {
          destination.setAtIndex(ValueLayout.JAVA_INT, out++, rightEntry);
          right++;
        }
      }
      MemorySegment.copy(
          source, (long) left * 4, destination, (long) out * 4, (long) (middle - left) * 4);
      out += middle - left;
      MemorySegment.copy(
          source, (long) right * 4, destination, (long) out * 4, (long) (end - right) * 4);
    }

    private static int compareEntries(
        MemorySegment keyData,
        MemorySegment offsets,
        MemorySegment lengths,
        MemorySegment rowOffsets,
        int left,
        int right) {
      int keyComparison =
          IndexKeyCodec.compareUnsigned(
              keyData,
              offsets.getAtIndex(ValueLayout.JAVA_INT, left),
              lengths.getAtIndex(ValueLayout.JAVA_INT, left),
              offsets.getAtIndex(ValueLayout.JAVA_INT, right),
              lengths.getAtIndex(ValueLayout.JAVA_INT, right));
      if (keyComparison != 0) {
        return keyComparison;
      }
      return Long.compare(
          rowOffsets.getAtIndex(ValueLayout.JAVA_LONG, left),
          rowOffsets.getAtIndex(ValueLayout.JAVA_LONG, right));
    }
  }
}
