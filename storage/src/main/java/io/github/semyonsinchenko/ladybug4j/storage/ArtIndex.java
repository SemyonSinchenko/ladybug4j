package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexAccessMode;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexInfo;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexMetrics;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexStorageEntry;
import java.util.Arrays;
import java.util.List;

/**
 * One disk-backed v0.22.1 ART index. Equality and ordered range traversals stream the validated
 * tree with an explicit heap stack; no tree node object hierarchy is materialized at load.
 *
 * <p>Native counterpart: {@code ArtPrimaryKeyIndex} lookup/range methods in {@code
 * src/storage/index/art_index.cpp}. Child edges are sorted before a range descent because the
 * native NODE4/NODE16 serializer preserves insertion order rather than edge order. Traversal state
 * (page buffer, encoded keys, path key, offsets, and frames) is borrowed from the caller's {@link
 * IndexReadContext}, so a published index is immutable and safe for concurrent readers.
 */
final class ArtIndex implements OwnedIndex {

  private final IndexInfo info;
  private final ArtIndexLayout layout;
  private final IndexKeyEncoding keyType;
  private final PageFile file;
  private final MemoryScope scope;
  private final long cardinality;
  private final IndexMetrics metrics;
  private final List<IndexStorageEntry> storageEntries;
  private final boolean empty;
  private volatile boolean closed;

  ArtIndex(
      IndexInfo info,
      ArtIndexLayout layout,
      IndexKeyEncoding keyType,
      PageFile file,
      MemoryScope scope,
      long cardinality,
      IndexMetrics metrics,
      List<IndexStorageEntry> storageEntries,
      boolean empty) {
    this.info = info;
    this.layout = layout;
    this.keyType = keyType;
    this.file = file;
    this.scope = scope;
    this.cardinality = cardinality;
    this.metrics = metrics;
    this.storageEntries = List.copyOf(storageEntries);
    this.empty = empty;
    metrics.setMode(IndexAccessMode.NATIVE);
  }

  static ArtIndex empty(
      IndexInfo info,
      ArtIndexLayout layout,
      IndexKeyEncoding keyType,
      PageFile file,
      MemoryScope scope,
      long cardinality,
      IndexMetrics metrics) {
    return new ArtIndex(info, layout, keyType, file, scope, cardinality, metrics, List.of(), true);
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
    return storageEntries;
  }

  @Override
  public long lookupPrimary(
      ValueVector keys, int position, Visibility visibility, IndexReadContext context) {
    long[] pair = context.primaryPair();
    int count = lookupAll(keys, position, pair, 2, visibility, context);
    if (count == 0) {
      return -1;
    }
    if (count > 1) {
      throw new FormatException(
          "ART primary index "
              + info.name()
              + " has duplicate visible key with rows "
              + pair[0]
              + " and "
              + pair[1]);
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
    if (empty || keys.isNull(position)) {
      return 0;
    }
    int keyLength = IndexKeyCodec.encodedLength(keys, position, keyType);
    byte[] key = context.probeKey(keyLength);
    IndexKeyCodec.encodeInto(keys, position, keyType, key, 0);
    try (ArtPageStream stream =
        new ArtPageStream(file, layout, context.metrics(), scope, context.page())) {
      int depth = 0;
      int nodes = 0;
      while (true) {
        if ((nodes++ & 7) == 0) {
          stream.checkCancellation();
        }
        int prefixSize = readPrefixSize(stream);
        for (int i = 0; i < prefixSize; i++) {
          int prefixByte = stream.readByte();
          if (depth + i >= keyLength || (byte) prefixByte != key[depth + i]) {
            return 0;
          }
        }
        depth += prefixSize;
        int offsetCount = readOffsetCount(stream);
        if (depth == keyLength) {
          long[] offsets = context.offsets(offsetCount);
          stream.readOffsetsInto(offsets, offsetCount);
          return emitOffsets(offsets, offsetCount, out, maxResults, 0, visibility, context);
        }
        for (int i = 0; i < offsetCount; i++) {
          stream.readVarUint();
        }
        long childCountLong = stream.readVarUint();
        if (childCountLong < 0 || childCountLong > 256) {
          throw new FormatException("ART node has " + childCountLong + " children");
        }
        int edge = key[depth++] & 0xFF;
        boolean found = false;
        for (int i = 0; i < (int) childCountLong; i++) {
          int childEdge = stream.readByte();
          long childSize = stream.readLongLittleEndian();
          long childStart = stream.position();
          if (childSize < 3 || childStart + childSize > layout.treeSize()) {
            throw new FormatException("ART child size " + childSize + " leaves the tree");
          }
          if (childEdge == edge) {
            found = true;
            stream.seek(childStart);
            break;
          }
          stream.seek(childStart + childSize);
        }
        if (!found) {
          return 0;
        }
      }
    }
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
    if (empty
        || HashIndex.IndexArguments.hasNullBound(
            lowerBound, lowerPosition, upperBound, upperPosition)) {
      return 0;
    }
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
    int returned = 0;
    try (ArtPageStream stream =
        new ArtPageStream(file, layout, context.metrics(), scope, context.page())) {
      int top = 0;
      context.frame(0).reset(0, 0, layout.treeSize());
      int steps = 0;
      while (top >= 0) {
        if ((steps++ & 63) == 0) {
          stream.checkCancellation();
        }
        RangeFrame frame = context.frame(top);
        if (!frame.initialized) {
          int offsetCount = initialize(stream, frame, context);
          byte[] path = context.pathKey();
          if (offsetCount > 0
              && satisfiesLower(path, frame.nodeKeyLength, lower, lowerLength, lowerInclusive)
              && satisfiesUpper(path, frame.nodeKeyLength, upper, upperLength, upperInclusive)) {
            returned =
                emitOffsets(
                    context.offsets(offsetCount),
                    offsetCount,
                    out,
                    maxResults,
                    returned,
                    visibility,
                    context);
            if (context.truncated()) {
              break;
            }
          }
        }
        if (frame.nextChild < frame.childCount) {
          int child = frame.nextChild++;
          int childKeyLength = frame.nodeKeyLength + 1;
          byte[] path = context.pathKey(childKeyLength, frame.nodeKeyLength);
          path[frame.nodeKeyLength] = frame.edges[child];
          if ((upper == null
                  || IndexKeyCodec.compareUnsigned(path, childKeyLength, upper, upperLength) <= 0)
              && (lower == null || prefixCanReachLower(path, childKeyLength, lower, lowerLength))) {
            context
                .frame(top + 1)
                .reset(frame.childStarts[child], childKeyLength, frame.childEnds[child]);
            top++;
          }
        } else {
          top--;
        }
      }
    }
    return returned;
  }

  /**
   * Reads one node header into {@code frame}: appends its prefix to the context path key, reads its
   * offsets into the context offset buffer, and records its children sorted by edge. Returns the
   * node's offset count.
   */
  private int initialize(ArtPageStream stream, RangeFrame frame, IndexReadContext context) {
    stream.seek(frame.start);
    int prefixSize = readPrefixSize(stream);
    int nodeKeyLength = frame.entryKeyLength + prefixSize;
    byte[] path = context.pathKey(nodeKeyLength, frame.entryKeyLength);
    stream.readInto(path, frame.entryKeyLength, prefixSize);
    frame.nodeKeyLength = nodeKeyLength;

    int offsetCount = readOffsetCount(stream);
    stream.readOffsetsInto(context.offsets(offsetCount), offsetCount);

    long childCountLong = stream.readVarUint();
    if (childCountLong < 0 || childCountLong > 256) {
      throw new FormatException("ART node has " + childCountLong + " children");
    }
    int childCount = (int) childCountLong;
    frame.childCount = childCount;
    for (int i = 0; i < childCount; i++) {
      frame.edges[i] = (byte) stream.readByte();
      long childSize = stream.readLongLittleEndian();
      long childStart = stream.position();
      if (childSize < 3 || childStart + childSize > frame.end) {
        throw new FormatException(
            "ART child size "
                + childSize
                + " leaves node ["
                + frame.start
                + ", "
                + frame.end
                + ")");
      }
      frame.childStarts[i] = childStart;
      frame.childEnds[i] = childStart + childSize;
      stream.seek(childStart + childSize);
    }
    sortChildren(frame);
    frame.initialized = true;
    context.metrics().recordRangeNode();
    return offsetCount;
  }

  /**
   * Publishes one node's visible offsets in ascending order after {@code returned} earlier results.
   * Stops at the cap and marks the context truncated when a further visible row exists.
   */
  private int emitOffsets(
      long[] offsets,
      int count,
      long[] out,
      int cap,
      int returned,
      Visibility visibility,
      IndexReadContext context) {
    Arrays.sort(offsets, 0, count);
    IndexMetrics readMetrics = context.metrics();
    for (int i = 0; i < count; i++) {
      long offset = offsets[i];
      if (i > 0 && offset == offsets[i - 1]) {
        continue;
      }
      if (offset < 0 || offset >= cardinality) {
        throw new FormatException(
            "ART index "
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
      if (returned == cap) {
        context.markTruncated();
        return returned;
      }
      out[returned++] = offset;
      readMetrics.recordEntryReturned();
    }
    return returned;
  }

  private static int readPrefixSize(ArtPageStream stream) {
    long prefixSize = stream.readVarUint();
    if (prefixSize < 0 || prefixSize > ArtPageStream.maxPrefixBytes()) {
      throw new FormatException("ART prefix size " + prefixSize + " is too large");
    }
    return (int) prefixSize;
  }

  private static int readOffsetCount(ArtPageStream stream) {
    long offsetCount = stream.readVarUint();
    if (offsetCount < 0 || offsetCount > ArtPageStream.maxOffsetCount()) {
      throw new FormatException("ART offset count " + offsetCount + " is too large");
    }
    return (int) offsetCount;
  }

  /**
   * Whether any descendant of a child prefix can still satisfy the lower bound. A prefix above the
   * lower bound always can; a prefix below it only if it is a prefix of the lower bound.
   */
  private static boolean prefixCanReachLower(
      byte[] key, int length, byte[] lower, int lowerLength) {
    int common = Math.min(length, lowerLength);
    for (int i = 0; i < common; i++) {
      int keyByte = key[i] & 0xFF;
      int lowerByte = lower[i] & 0xFF;
      if (keyByte != lowerByte) {
        return keyByte > lowerByte;
      }
    }
    return true;
  }

  private static boolean satisfiesLower(
      byte[] key, int length, byte[] lower, int lowerLength, boolean inclusive) {
    if (lower == null) {
      return true;
    }
    int comparison = IndexKeyCodec.compareUnsigned(key, length, lower, lowerLength);
    return inclusive ? comparison >= 0 : comparison > 0;
  }

  private static boolean satisfiesUpper(
      byte[] key, int length, byte[] upper, int upperLength, boolean inclusive) {
    if (upper == null) {
      return true;
    }
    int comparison = IndexKeyCodec.compareUnsigned(key, length, upper, upperLength);
    return inclusive ? comparison <= 0 : comparison < 0;
  }

  private static void sortChildren(RangeFrame frame) {
    for (int i = 1; i < frame.childCount; i++) {
      byte edgeByte = frame.edges[i];
      int edge = edgeByte & 0xFF;
      long start = frame.childStarts[i];
      long end = frame.childEnds[i];
      int j = i - 1;
      while (j >= 0 && (frame.edges[j] & 0xFF) > edge) {
        frame.edges[j + 1] = frame.edges[j];
        frame.childStarts[j + 1] = frame.childStarts[j];
        frame.childEnds[j + 1] = frame.childEnds[j];
        j--;
      }
      frame.edges[j + 1] = edgeByte;
      frame.childStarts[j + 1] = start;
      frame.childEnds[j + 1] = end;
    }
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
      throw new IllegalStateException("ART index " + info.name() + " is closed");
    }
  }

  /**
   * One reusable range-traversal stack frame, owned by an {@link IndexReadContext}. Child arrays
   * hold the native maximum of 256 children so a frame is never resized.
   */
  static final class RangeFrame {
    static final long BYTES = 256L * (1 + 8 + 8) + 64;

    final byte[] edges = new byte[256];
    final long[] childStarts = new long[256];
    final long[] childEnds = new long[256];
    long start;
    long end;
    int entryKeyLength;
    int nodeKeyLength;
    int childCount;
    int nextChild;
    boolean initialized;

    void reset(long start, int entryKeyLength, long end) {
      this.start = start;
      this.end = end;
      this.entryKeyLength = entryKeyLength;
      this.nodeKeyLength = entryKeyLength;
      this.childCount = 0;
      this.nextChild = 0;
      this.initialized = false;
    }
  }
}
