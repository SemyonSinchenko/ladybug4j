package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import java.util.Arrays;
import java.util.List;

/**
 * A process-local ordered index rebuilt from committed node scans: native order-preserving encoded
 * keys in one byte arena plus parallel key-offset/length/row arrays and a primitive merge sort.
 *
 * <p>Equality and range lookup are binary searches over the sorted permutation; a range returns
 * encoded-key-then-offset order, preserves duplicates across distinct rows, applies visibility and
 * cardinality, and reports deterministic cap truncation. No {@code TreeMap<byte[], Long>} or Java
 * object per key is used.
 *
 * <p>Lifetime: owned by one {@link IndexStore} and released by {@link #release()}.
 */
final class RebuiltOrderedIndex implements OwnedIndex {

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
  private final RebuildMemory.Allocation orderAllocation;
  private final RebuildMemory.Allocation tempAllocation;
  private final int[] order;
  private final int[] temp;
  private final int[] sorted;
  private final int count;
  private volatile boolean closed;

  private RebuiltOrderedIndex(
      IndexInfo info,
      IndexKeyEncoding keyType,
      long cardinality,
      MemoryScope scope,
      IndexMetrics metrics,
      RebuildMemory memory,
      RebuildMemory.IntStore keyOffsets,
      RebuildMemory.IntStore keyLengths,
      RebuildMemory.LongStore rows,
      RebuildMemory.ByteStore arena,
      RebuildMemory.Allocation orderAllocation,
      RebuildMemory.Allocation tempAllocation,
      int[] order,
      int[] temp,
      int[] sorted,
      int count) {
    this.info = info;
    this.keyType = keyType;
    this.cardinality = cardinality;
    this.scope = scope;
    this.metrics = metrics;
    this.memory = memory;
    this.keyOffsets = keyOffsets;
    this.keyLengths = keyLengths;
    this.rows = rows;
    this.arena = arena;
    this.orderAllocation = orderAllocation;
    this.tempAllocation = tempAllocation;
    this.order = order;
    this.temp = temp;
    this.sorted = sorted;
    this.count = count;
    metrics.setMode(IndexAccessMode.REBUILT);
    metrics.recordRebuild(count, memory.bytes(), 0);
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
    ensureOpen();
    context.begin();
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
      long offset = rows.get(sorted[index]);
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
    ensureOpen();
    context.begin();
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
      long offset = rows.get(sorted[index]);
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
  public synchronized void release() {
    if (!closed) {
      closed = true;
      memory.close();
    }
  }

  private void ensureOpen() {
    IndexCancellation.check(scope);
    if (closed) {
      throw new IllegalStateException("rebuilt ordered index " + info.name() + " is closed");
    }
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
    int entry = sorted[sortedIndex];
    return IndexKeyCodec.compareUnsigned(
        key, 0, keyLength, arena.data(), keyOffsets.get(entry), keyLengths.get(entry));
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
      IndexKeyCodec.encodeInto(keys, position, keyType, arena.data(), keyOffset);
      keyOffsets.add(keyOffset);
      keyLengths.add(keyLength);
      rows.add(rowOffset);
    }

    RebuiltOrderedIndex build() {
      IndexCancellation.check(scope);
      int count = rows.size();
      RebuildMemory.Allocation orderAllocation =
          memory.allocateIntArray(Math.max(1, count), "rebuild sort order");
      RebuildMemory.Allocation tempAllocation =
          memory.allocateIntArray(Math.max(1, count), "rebuild sort scratch");
      int[] order = orderAllocation.ints();
      int[] temp = tempAllocation.ints();
      for (int i = 0; i < count; i++) {
        order[i] = i;
      }
      int[] source = order;
      int[] destination = temp;
      Builder sortView = this;
      int checks = 0;
      for (int width = 1; width < count; width = width > count / 2 ? count : width * 2) {
        IndexCancellation.check(scope);
        for (int start = 0; start < count; start += width * 2) {
          if ((checks++ & 255) == 0) {
            IndexCancellation.check(scope);
          }
          int middle = Math.min(start + width, count);
          int end = Math.min(start + width * 2, count);
          merge(sortView, source, destination, start, middle, end);
        }
        int[] swap = source;
        source = destination;
        destination = swap;
      }
      if (count == 0) {
        Arrays.fill(order, 0);
        source = order;
      }
      RebuiltOrderedIndex index =
          new RebuiltOrderedIndex(
              info,
              keyType,
              cardinality,
              scope,
              metrics,
              memory,
              keyOffsets,
              keyLengths,
              rows,
              arena,
              orderAllocation,
              tempAllocation,
              order,
              temp,
              source,
              count);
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
        Builder view, int[] source, int[] destination, int start, int middle, int end) {
      int left = start;
      int right = middle;
      int out = start;
      while (left < middle && right < end) {
        if (view.compareEntries(source[left], source[right]) <= 0) {
          destination[out++] = source[left++];
        } else {
          destination[out++] = source[right++];
        }
      }
      while (left < middle) {
        destination[out++] = source[left++];
      }
      while (right < end) {
        destination[out++] = source[right++];
      }
    }

    private int compareEntries(int left, int right) {
      int keyComparison =
          IndexKeyCodec.compareUnsigned(
              arena.data(),
              keyOffsets.get(left),
              keyLengths.get(left),
              arena.data(),
              keyOffsets.get(right),
              keyLengths.get(right));
      if (keyComparison != 0) {
        return keyComparison;
      }
      return Long.compare(rows.get(left), rows.get(right));
    }
  }
}
