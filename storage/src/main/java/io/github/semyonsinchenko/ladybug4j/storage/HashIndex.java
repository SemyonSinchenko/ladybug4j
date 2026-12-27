package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexAccessMode;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexInfo;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexMetrics;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexStorageEntry;
import java.util.List;

/**
 * One native v0.22.1 primary hash index: 256 sub-index headers, 512 disk arrays, page-index pages,
 * and lazily probed 256-byte slot records.
 *
 * <p>Structural headers and every used PIP/array page are validated at load; slot contents are read
 * only when a key is probed. A probe follows the primary slot then its overflow chain, checks
 * validity bits/fingerprints/keys, applies table cardinality and visibility before publishing, and
 * rejects duplicate visible primary entries or corrupt/cyclic chains.
 *
 * <p>Lifetime: borrows the open {@link PageFile}; every page lease closes before the call returns.
 */
final class HashIndex implements OwnedIndex {

  private final IndexInfo info;
  private final HashIndexLayout layout;
  private final PageFile file;
  private final MemoryScope scope;
  private final long cardinality;
  private final IndexMetrics metrics;
  private final List<IndexStorageEntry> storageEntries;
  private final Header[] headers;
  private final ArrayGeometry[] arrays;
  private volatile boolean closed;

  HashIndex(
      IndexInfo info,
      HashIndexLayout layout,
      PageFile file,
      MemoryScope scope,
      long cardinality,
      IndexMetrics metrics,
      List<IndexStorageEntry> storageEntries,
      Header[] headers,
      ArrayGeometry[] arrays) {
    this.info = info;
    this.layout = layout;
    this.file = file;
    this.scope = scope;
    this.cardinality = cardinality;
    this.metrics = metrics;
    this.storageEntries = List.copyOf(storageEntries);
    this.headers = headers;
    this.arrays = arrays;
    metrics.setMode(IndexAccessMode.NATIVE);
  }

  static HashIndex empty(
      IndexInfo info, PageFile file, MemoryScope scope, long cardinality, IndexMetrics metrics) {
    return new HashIndex(
        info,
        HashIndexLayout.of(IndexKeyEncoding.INT64),
        file,
        scope,
        cardinality,
        metrics,
        List.of(),
        new Header[HashIndexLayout.SUB_INDEXES],
        emptyArrays());
  }

  private static ArrayGeometry[] emptyArrays() {
    ArrayGeometry[] arrays = new ArrayGeometry[HashIndexLayout.DISK_ARRAYS];
    for (int i = 0; i < arrays.length; i++) {
      arrays[i] = new ArrayGeometry(i, 0, new int[0]);
    }
    return arrays;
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
    return storageEntries;
  }

  HashIndexLayout layout() {
    return layout;
  }

  Header[] headers() {
    return headers;
  }

  ArrayGeometry[] arrays() {
    return arrays;
  }

  PageFile file() {
    return file;
  }

  @Override
  public long lookupPrimary(
      ValueVector keys, int position, Visibility visibility, IndexReadContext context) {
    ensureOpen();
    context.begin();
    if (keys.isNull(position)) {
      return -1;
    }
    return probe(keys, position, visibility, context);
  }

  private long probe(
      ValueVector keys, int position, Visibility visibility, IndexReadContext context) {
    IndexMetrics readMetrics = context.metrics();
    long hash = IndexKeyCodec.hash(keys, position, layout.keyType());
    int fingerprint = IndexKeyCodec.fingerprint(hash);
    int subIndex = (int) IndexKeyCodec.subIndex(hash);
    Header header = headers[subIndex];
    if (header == null || header.numEntries == 0) {
      return -1;
    }
    long slotId = IndexKeyCodec.primarySlot(hash, header.currentLevel, header.nextSplitSlotId);
    ArrayGeometry primary = arrays[subIndex];
    if (slotId < 0 || slotId >= primary.numElements) {
      throw new FormatException(
          "hash sub-index "
              + subIndex
              + " names primary slot "
              + slotId
              + " but its array holds "
              + primary.numElements);
    }
    byte[] page = context.page();
    long matchedOffset = -1;
    ArrayGeometry array = primary;
    boolean primarySlot = true;
    long[] visited = context.visitedSlots(1, 0);
    int visitedCount = 0;
    long chainLength = 0;
    while (true) {
      IndexCancellation.check(scope);
      IndexPageReader.readPage(
          file,
          (int) HashIndexLayout.slotPage(array.pages, (int) slotId, layout.elementsPerPage()),
          page,
          0,
          readMetrics);
      if (primarySlot) {
        readMetrics.recordSlotProbe();
      } else {
        readMetrics.recordChainSlot();
      }
      int slotOffset = (int) (slotId % layout.elementsPerPage()) * layout.slotStride();
      int validity = IndexKeyCodec.readIntLittleEndian(page, slotOffset + 20);
      int allowed = (1 << layout.slotCapacity()) - 1;
      if ((validity & ~allowed) != 0) {
        throw new FormatException(
            "hash slot "
                + slotId
                + " has validity mask 0x"
                + Integer.toHexString(validity)
                + " beyond capacity "
                + layout.slotCapacity());
      }
      long nextOverflow = IndexKeyCodec.readLongLittleEndian(page, slotOffset + 24);
      for (int entry = 0; entry < layout.slotCapacity(); entry++) {
        if ((validity & (1 << entry)) == 0) {
          continue;
        }
        int entryOffset = slotOffset + 32 + entry * layout.entrySize();
        int storedFingerprint = page[slotOffset + entry] & 0xFF;
        // Native insert stores the fingerprint of the entry's own key hash; a mismatch means the
        // slot is corrupt, and skipping it could hide a present key.
        long storedHash = IndexKeyCodec.hashStoredKey(layout.keyType(), page, entryOffset);
        if (IndexKeyCodec.fingerprint(storedHash) != storedFingerprint) {
          throw new FormatException(
              "hash slot "
                  + slotId
                  + " entry "
                  + entry
                  + " of sub-index "
                  + subIndex
                  + " stores fingerprint "
                  + storedFingerprint
                  + " but its key hashes to "
                  + IndexKeyCodec.fingerprint(storedHash));
        }
        if (storedFingerprint != fingerprint) {
          continue;
        }
        readMetrics.recordKeyComparison();
        if (!IndexKeyCodec.hashKeyEquals(keys, position, layout.keyType(), page, entryOffset)) {
          continue;
        }
        long offset =
            IndexKeyCodec.readLongLittleEndian(
                page, entryOffset + IndexKeyCodec.valueOffset(layout.keyType()));
        if (offset < 0 || offset >= cardinality) {
          throw new FormatException(
              "hash index "
                  + info.name()
                  + " points at row "
                  + offset
                  + " outside table cardinality "
                  + cardinality);
        }
        if (!visibility.isVisible(offset)) {
          readMetrics.recordEntryHidden();
          continue;
        }
        if (matchedOffset != -1 && matchedOffset != offset) {
          throw new FormatException(
              "hash primary index "
                  + info.name()
                  + " has duplicate visible key with rows "
                  + matchedOffset
                  + " and "
                  + offset);
        }
        matchedOffset = offset;
      }
      if (nextOverflow == HashIndexLayout.INVALID_OVERFLOW_SLOT) {
        break;
      }
      ArrayGeometry overflow = arrays[HashIndexLayout.SUB_INDEXES + subIndex];
      if (nextOverflow < 0 || nextOverflow >= overflow.numElements) {
        throw new FormatException(
            "hash overflow link "
                + nextOverflow
                + " leaves sub-index "
                + subIndex
                + " overflow array of "
                + overflow.numElements
                + " slots");
      }
      if (chainLength++ > overflow.numElements) {
        throw new FormatException("hash overflow chain for sub-index " + subIndex + " is too long");
      }
      for (int i = 0; i < visitedCount; i++) {
        if (visited[i] == nextOverflow) {
          throw new FormatException(
              "hash overflow chain for sub-index " + subIndex + " cycles at slot " + nextOverflow);
        }
      }
      visited = context.visitedSlots(visitedCount + 1, visitedCount);
      visited[visitedCount++] = nextOverflow;
      slotId = nextOverflow;
      array = overflow;
      primarySlot = false;
    }
    if (matchedOffset >= 0) {
      readMetrics.recordEntryReturned();
    }
    return matchedOffset;
  }

  @Override
  public int lookupAll(
      ValueVector keys,
      int position,
      long[] out,
      int maxResults,
      Visibility visibility,
      IndexReadContext context) {
    IndexArguments.checkOutput(out, maxResults);
    long offset = lookupPrimary(keys, position, visibility, context);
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
    ensureOpen();
    throw new UnsupportedFeatureException(
        StorageContracts.STORAGE_INDEX,
        "hash index "
            + info.name()
            + " has equality lookup only; no hash slot is decoded for a range");
  }

  @Override
  public IndexMetrics.Snapshot metrics() {
    return metrics.snapshot();
  }

  @Override
  public RebuiltIndexResidency residency() {
    return null;
  }

  @Override
  public synchronized void release() {
    closed = true;
  }

  private void ensureOpen() {
    IndexCancellation.check(scope);
    if (closed) {
      throw new IllegalStateException("hash index " + info.name() + " is closed");
    }
  }

  /** One 32-byte on-disk hash sub-index header. */
  static final class Header {
    final long nextSplitSlotId;
    final long numEntries;
    final long firstFreeOverflowSlotId;
    final int currentLevel;

    Header(long nextSplitSlotId, long numEntries, long firstFreeOverflowSlotId, int currentLevel) {
      this.nextSplitSlotId = nextSplitSlotId;
      this.numEntries = numEntries;
      this.firstFreeOverflowSlotId = firstFreeOverflowSlotId;
      this.currentLevel = currentLevel;
    }
  }

  /** One disk array's declared element count and physical array pages. */
  static final class ArrayGeometry {
    final int index;
    final long numElements;
    final int[] pages;

    ArrayGeometry(int index, long numElements, int[] pages) {
      this.index = index;
      this.numElements = numElements;
      this.pages = pages;
    }
  }

  static final class IndexArguments {
    private IndexArguments() {}

    static void checkOutput(long[] out, int maxResults) {
      if (out == null) {
        throw new IllegalArgumentException("output");
      }
      if (maxResults < 0 || maxResults > out.length) {
        throw new IllegalArgumentException(
            "maxResults " + maxResults + " outside output length " + out.length);
      }
    }

    /**
     * Whether a range bound is present. A {@code null} vector is an absent, unbounded side; a
     * present vector must name a valid position.
     */
    static boolean hasBound(ValueVector bound, int position) {
      if (bound == null) {
        return false;
      }
      if (position < 0) {
        throw new IllegalArgumentException("range bound position " + position + " is negative");
      }
      return true;
    }

    /**
     * Whether either present range bound holds a null value. Like native {@code
     * ArtPrimaryKeyIndex::rangeScan}, a null bound compares as unknown and admits no row; only an
     * absent bound vector is unbounded.
     */
    static boolean hasNullBound(
        ValueVector lowerBound, int lowerPosition, ValueVector upperBound, int upperPosition) {
      return (hasBound(lowerBound, lowerPosition) && lowerBound.isNull(lowerPosition))
          || (hasBound(upperBound, upperPosition) && upperBound.isNull(upperPosition));
    }
  }
}
