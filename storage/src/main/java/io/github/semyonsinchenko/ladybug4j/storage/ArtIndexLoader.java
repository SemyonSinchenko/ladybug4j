package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexInfo;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexMetrics;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexStorageEntry;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexStorageInfo;
import java.util.List;

/**
 * Validates one native ART tree iteratively, then publishes a disk-backed {@link ArtIndex}.
 *
 * <p>The walk uses an explicit heap stack and checks every prefix/offset/child bound, the 256-child
 * edge uniqueness rule, each declared child size, sibling tiling, and the exact {@code treeSize}
 * terminal position. Legacy entry-list storage info never reaches this loader. The tree is not
 * materialized in Java objects; equality and range traversals stream it with bounded state.
 */
final class ArtIndexLoader {

  private ArtIndexLoader() {}

  static ArtIndex load(
      IndexInfo info,
      IndexStorageInfo.Art storageInfo,
      IndexKeyEncoding keyType,
      long cardinality,
      PageFile file,
      MemoryScope scope,
      IndexMetrics metrics) {
    ArtIndexLayout layout = ArtIndexLayout.of(storageInfo, file);
    if (layout.isEmpty()) {
      return ArtIndex.empty(info, layout, keyType, file, scope, cardinality, metrics);
    }
    validateTree(file, layout, scope, metrics, cardinality);
    List<IndexStorageEntry> entries =
        List.of(new IndexStorageEntry("tree", layout.treePages(), layout.treeSize()));
    return new ArtIndex(info, layout, keyType, file, scope, cardinality, metrics, entries, false);
  }

  private static void validateTree(
      PageFile file,
      ArtIndexLayout layout,
      MemoryScope scope,
      IndexMetrics metrics,
      long cardinality) {
    try (ArtPageStream stream =
        new ArtPageStream(file, layout, metrics, scope, new byte[NativeFormat.PAGE_SIZE])) {
      long[] starts = new long[16];
      long[] ends = new long[16];
      int top = 0;
      starts[0] = 0;
      ends[0] = layout.treeSize();
      int nodes = 0;
      while (top >= 0) {
        if ((nodes++ & 255) == 0) {
          stream.checkCancellation();
        }
        long start = starts[top];
        long end = ends[top];
        top--;
        stream.seek(start);
        long prefixSize = stream.readVarUint();
        if (prefixSize < 0
            || prefixSize > ArtPageStream.maxPrefixBytes()
            || prefixSize > end - stream.position()) {
          throw new FormatException(
              "ART node at "
                  + start
                  + " has prefix size "
                  + prefixSize
                  + " beyond its "
                  + (end - start)
                  + " bytes");
        }
        stream.skip(prefixSize);
        long offsetCount = stream.readVarUint();
        if (offsetCount < 0
            || offsetCount > ArtPageStream.maxOffsetCount()
            || offsetCount > stream.remaining()) {
          throw new FormatException(
              "ART node at " + start + " has impossible offset count " + offsetCount);
        }
        for (long i = 0; i < offsetCount; i++) {
          if (stream.position() >= end) {
            throw new FormatException("ART offsets at " + start + " leave the node");
          }
          long offset = stream.readVarUint();
          if (offset < 0 || offset >= cardinality) {
            throw new FormatException(
                "ART node at "
                    + start
                    + " points at row "
                    + offset
                    + " outside table cardinality "
                    + cardinality);
          }
        }
        if (stream.position() >= end) {
          throw new FormatException("ART child count at " + start + " leaves the node");
        }
        long childCount = stream.readVarUint();
        if (childCount < 0 || childCount > 256) {
          throw new FormatException("ART node at " + start + " has " + childCount + " children");
        }
        boolean[] edges = new boolean[256];
        for (long i = 0; i < childCount; i++) {
          int edge = stream.readByte();
          if (edges[edge]) {
            throw new FormatException("ART node at " + start + " repeats edge " + edge);
          }
          edges[edge] = true;
          long childSize = stream.readLongLittleEndian();
          long childStart = stream.position();
          if (childSize < 3 || childSize > end - childStart) {
            throw new FormatException(
                "ART child edge "
                    + edge
                    + " at "
                    + childStart
                    + " has impossible size "
                    + childSize
                    + " in node ["
                    + start
                    + ", "
                    + end
                    + ")");
          }
          long childEnd = childStart + childSize;
          if (top + 2 >= starts.length) {
            starts = java.util.Arrays.copyOf(starts, starts.length * 2);
            ends = java.util.Arrays.copyOf(ends, ends.length * 2);
          }
          starts[++top] = childStart;
          ends[top] = childEnd;
          stream.seek(childEnd);
        }
        if (stream.position() != end) {
          throw new FormatException(
              "ART node at "
                  + start
                  + " consumes "
                  + (stream.position() - start)
                  + " bytes, declared "
                  + (end - start));
        }
        metrics.recordRangeNode();
      }
    }
  }
}
