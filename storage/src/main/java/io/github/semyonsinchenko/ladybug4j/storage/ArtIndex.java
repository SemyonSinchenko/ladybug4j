package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * One disk-backed v0.21.1 ART index. Equality and ordered range traversals stream the validated
 * tree with an explicit heap stack; no tree node object hierarchy is materialized at load.
 *
 * <p>Native counterpart: {@code ArtPrimaryKeyIndex} lookup/range methods in {@code
 * src/storage/index/art_index.cpp}. Child edges are sorted before a range descent because the
 * native NODE4/NODE16 serializer preserves insertion order rather than edge order.
 */
final class ArtIndex implements StorageIndex {

  private final IndexInfo info;
  private final ArtIndexLayout layout;
  private final IndexKeyType keyType;
  private final PageFile file;
  private final MemoryScope scope;
  private final long cardinality;
  private final IndexMetrics metrics;
  private final List<IndexStorageEntry> storageEntries;
  private final boolean empty;
  private boolean lastRangeTruncated;
  private volatile boolean closed;

  ArtIndex(
      IndexInfo info,
      ArtIndexLayout layout,
      IndexKeyType keyType,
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
      IndexKeyType keyType,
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
  public long lookupPrimary(ValueVector keys, int position, Visibility visibility) {
    long[] out = new long[2];
    int count = lookupAll(keys, position, out, 2, visibility);
    if (count == 0) {
      return -1;
    }
    if (count > 1) {
      throw new FormatException(
          "ART primary index "
              + info.name()
              + " has duplicate visible key with rows "
              + out[0]
              + " and "
              + out[1]);
    }
    return out[0];
  }

  @Override
  public int lookupAll(
      ValueVector keys, int position, long[] out, int maxResults, Visibility visibility) {
    HashIndex.IndexArguments.checkOutput(out, maxResults);
    ensureOpen();
    if (empty || keys.isNull(position)) {
      return 0;
    }
    byte[] key = IndexKeyCodec.encode(keys, position, keyType);
    if (key == null || key.length == 0) {
      return 0;
    }
    try (ArtPageStream stream = new ArtPageStream(file, layout, metrics, scope)) {
      int depth = 0;
      while (true) {
        if ((depth & 7) == 0) {
          stream.checkCancellation();
        }
        long prefixSizeLong = stream.readVarUint();
        if (prefixSizeLong < 0 || prefixSizeLong > Integer.MAX_VALUE) {
          throw new FormatException("ART prefix size " + prefixSizeLong + " is too large");
        }
        int prefixSize = (int) prefixSizeLong;
        byte[] prefix = stream.readBytes(prefixSize);
        int matched = 0;
        while (matched < prefixSize
            && depth + matched < key.length
            && prefix[matched] == key[depth + matched]) {
          matched++;
        }
        if (matched != prefixSize) {
          return 0;
        }
        depth += prefixSize;
        long offsetCountLong = stream.readVarUint();
        if (offsetCountLong < 0 || offsetCountLong > Integer.MAX_VALUE) {
          throw new FormatException("ART offset count " + offsetCountLong + " is too large");
        }
        int offsetCount = (int) offsetCountLong;
        if (depth == key.length) {
          long[] offsets = new long[offsetCount];
          stream.readOffsetsInto(offsets, offsetCount);
          return collectLeaf(offsets, offsetCount, out, maxResults, visibility);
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
      Visibility visibility) {
    HashIndex.IndexArguments.checkOutput(out, maxResults);
    ensureOpen();
    lastRangeTruncated = false;
    if (empty) {
      return 0;
    }
    byte[] lower = encodeBound(lowerBound, lowerPosition);
    byte[] upper = encodeBound(upperBound, upperPosition);
    if (lower != null && upper != null) {
      int comparison = IndexKeyCodec.compareUnsigned(lower, upper);
      if (comparison > 0 || (comparison == 0 && (!lowerInclusive || !upperInclusive))) {
        return 0;
      }
    }
    RangeState state =
        new RangeState(out, maxResults, visibility, lower, lowerInclusive, upper, upperInclusive);
    try (ArtPageStream stream = new ArtPageStream(file, layout, metrics, scope)) {
      ArrayList<Frame> stack = new ArrayList<>();
      stack.add(new Frame(0, 0, layout.treeSize()));
      int steps = 0;
      while (!stack.isEmpty()) {
        if ((steps++ & 63) == 0) {
          stream.checkCancellation();
        }
        Frame frame = stack.get(stack.size() - 1);
        if (!frame.initialized) {
          initialize(stream, frame, state);
          if (frame.truncated) {
            break;
          }
        }
        if (frame.nextChild < frame.childCount) {
          int edge = frame.edges[frame.nextChild] & 0xFF;
          long childStart = frame.childStarts[frame.nextChild];
          long childEnd = frame.childEnds[frame.nextChild];
          frame.nextChild++;
          int oldLength = frame.nodeKeyLength;
          ensureKeyCapacity(state, oldLength + 1);
          state.key[oldLength] = (byte) edge;
          if ((state.upper == null
                  || IndexKeyCodec.compareUnsigned(
                          state.key, oldLength + 1, state.upper, state.upper.length)
                      <= 0)
              && (state.lower == null
                  || prefixCanReachLower(state.key, oldLength + 1, state.lower))) {
            stack.add(new Frame(childStart, oldLength + 1, childEnd));
          }
        } else {
          stack.remove(stack.size() - 1);
        }
      }
    }
    lastRangeTruncated = state.truncated;
    if (state.truncated) {
      metrics.recordTruncation();
    }
    return state.returned;
  }

  private void initialize(ArtPageStream stream, Frame frame, RangeState state) {
    stream.seek(frame.start);
    long prefixSizeLong = stream.readVarUint();
    if (prefixSizeLong < 0 || prefixSizeLong > Integer.MAX_VALUE) {
      throw new FormatException("ART prefix size " + prefixSizeLong + " is too large");
    }
    int prefixSize = (int) prefixSizeLong;
    byte[] prefix = stream.readBytes(prefixSize);
    ensureKeyCapacity(state, frame.entryKeyLength + prefixSize);
    System.arraycopy(prefix, 0, state.key, frame.entryKeyLength, prefixSize);
    frame.nodeKeyLength = frame.entryKeyLength + prefixSize;

    long offsetCountLong = stream.readVarUint();
    if (offsetCountLong < 0 || offsetCountLong > ArtPageStream.maxOffsetCount()) {
      throw new FormatException("ART offset count " + offsetCountLong + " is too large");
    }
    int offsetCount = (int) offsetCountLong;
    frame.offsets = new long[offsetCount];
    stream.readOffsetsInto(frame.offsets, offsetCount);
    Arrays.sort(frame.offsets);

    long childCountLong = stream.readVarUint();
    if (childCountLong < 0 || childCountLong > 256) {
      throw new FormatException("ART node has " + childCountLong + " children");
    }
    int childCount = (int) childCountLong;
    frame.childCount = childCount;
    frame.edges = new byte[childCount];
    frame.childStarts = new long[childCount];
    frame.childEnds = new long[childCount];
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
    metrics.recordRangeNode();
    emitOffsets(frame, state);
  }

  private void emitOffsets(Frame frame, RangeState state) {
    if (frame.offsets.length == 0) {
      return;
    }
    if (!satisfiesLower(frame, state) || !satisfiesUpper(frame, state)) {
      return;
    }
    long previous = Long.MIN_VALUE;
    boolean first = true;
    for (long offset : frame.offsets) {
      if (!first && offset == previous) {
        continue;
      }
      first = false;
      previous = offset;
      if (offset < 0 || offset >= cardinality) {
        throw new FormatException(
            "ART index "
                + info.name()
                + " points at row "
                + offset
                + " outside table cardinality "
                + cardinality);
      }
      if (!state.visibility.isVisible(offset)) {
        metrics.recordEntryHidden();
        continue;
      }
      if (state.returned < state.cap) {
        state.out[state.returned] = offset;
        metrics.recordEntryReturned();
      }
      state.returned++;
      if (state.returned > state.cap) {
        state.returned = state.cap;
        state.truncated = true;
        frame.truncated = true;
        return;
      }
    }
  }

  /**
   * Whether any descendant of a child prefix can still satisfy the lower bound. A prefix above the
   * lower bound always can; a prefix below it only if it is a prefix of the lower bound.
   */
  private static boolean prefixCanReachLower(byte[] key, int length, byte[] lower) {
    int common = Math.min(length, lower.length);
    for (int i = 0; i < common; i++) {
      int keyByte = key[i] & 0xFF;
      int lowerByte = lower[i] & 0xFF;
      if (keyByte != lowerByte) {
        return keyByte > lowerByte;
      }
    }
    return true;
  }

  private static boolean satisfiesLower(Frame frame, RangeState state) {
    return state.lower == null
        || (state.lowerInclusive
            ? IndexKeyCodec.compareUnsigned(
                    state.key, frame.nodeKeyLength, state.lower, state.lower.length)
                >= 0
            : IndexKeyCodec.compareUnsigned(
                    state.key, frame.nodeKeyLength, state.lower, state.lower.length)
                > 0);
  }

  private static boolean satisfiesUpper(Frame frame, RangeState state) {
    return state.upper == null
        || (state.upperInclusive
            ? IndexKeyCodec.compareUnsigned(
                    state.key, frame.nodeKeyLength, state.upper, state.upper.length)
                <= 0
            : IndexKeyCodec.compareUnsigned(
                    state.key, frame.nodeKeyLength, state.upper, state.upper.length)
                < 0);
  }

  private static void ensureKeyCapacity(RangeState state, int needed) {
    if (needed <= state.key.length) {
      return;
    }
    int capacity = state.key.length;
    while (capacity < needed) {
      capacity = capacity < 1024 ? capacity * 2 : capacity + 1024;
    }
    state.key = Arrays.copyOf(state.key, capacity);
  }

  private int collectLeaf(long[] offsets, int count, long[] out, int cap, Visibility visibility) {
    Arrays.sort(offsets, 0, count);
    int returned = 0;
    long previous = Long.MIN_VALUE;
    boolean first = true;
    for (int i = 0; i < count; i++) {
      long offset = offsets[i];
      if (!first && offset == previous) {
        continue;
      }
      first = false;
      previous = offset;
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
        metrics.recordEntryHidden();
        continue;
      }
      if (returned < cap) {
        out[returned] = offset;
        metrics.recordEntryReturned();
      }
      returned++;
      if (returned > cap) {
        metrics.recordTruncation();
        return cap;
      }
    }
    return returned;
  }

  private byte[] encodeBound(ValueVector bound, int position) {
    if (bound == null || position < 0 || bound.isNull(position)) {
      return null;
    }
    return IndexKeyCodec.encode(bound, position, keyType);
  }

  private static void sortChildren(Frame frame) {
    for (int i = 1; i < frame.childCount; i++) {
      int edge = frame.edges[i] & 0xFF;
      long start = frame.childStarts[i];
      long end = frame.childEnds[i];
      int j = i - 1;
      while (j >= 0 && (frame.edges[j] & 0xFF) > edge) {
        frame.edges[j + 1] = frame.edges[j];
        frame.childStarts[j + 1] = frame.childStarts[j];
        frame.childEnds[j + 1] = frame.childEnds[j];
        j--;
      }
      frame.edges[j + 1] = (byte) edge;
      frame.childStarts[j + 1] = start;
      frame.childEnds[j + 1] = end;
    }
  }

  @Override
  public boolean lastRangeTruncated() {
    return lastRangeTruncated;
  }

  @Override
  public IndexMetrics metrics() {
    return metrics;
  }

  @Override
  public synchronized void close() {
    closed = true;
  }

  private void ensureOpen() {
    IndexCancellation.check(scope);
    if (closed) {
      throw new FormatException("ART index " + info.name() + " is closed");
    }
  }

  private static final class Frame {
    final long start;
    final long end;
    final int entryKeyLength;
    boolean initialized;
    boolean truncated;
    int nodeKeyLength;
    long[] offsets;
    byte[] edges;
    long[] childStarts;
    long[] childEnds;
    int childCount;
    int nextChild;

    Frame(long start, int entryKeyLength, long end) {
      this.start = start;
      this.end = end;
      this.entryKeyLength = entryKeyLength;
    }
  }

  private static final class RangeState {
    final long[] out;
    final int cap;
    final Visibility visibility;
    final byte[] lower;
    final boolean lowerInclusive;
    final byte[] upper;
    final boolean upperInclusive;
    byte[] key = new byte[64];
    int returned;
    boolean truncated;

    RangeState(
        long[] out,
        int cap,
        Visibility visibility,
        byte[] lower,
        boolean lowerInclusive,
        byte[] upper,
        boolean upperInclusive) {
      this.out = out;
      this.cap = cap;
      this.visibility = visibility;
      this.lower = lower;
      this.lowerInclusive = lowerInclusive;
      this.upper = upper;
      this.upperInclusive = upperInclusive;
    }
  }
}
