package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexAccessMode;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexInfo;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexMetrics;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ReadSnapshot;
import java.util.List;

/**
 * Equality lookups of an index whose rebuild was denied, answered by scanning its key column: the
 * run-time scan fallback. A query planned on the index degrades to one scan of the table per lookup
 * instead of failing.
 *
 * <p>Equality is the rebuilt ordered index's: both keys are encoded with {@link IndexKeyCodec}'s
 * native order-preserving encoding and compared byte for byte, so the scan returns exactly the
 * offsets the rebuilt index would. A null probe or stored key equals nothing, and visibility is the
 * caller's, as for every index lookup. Offsets come in ascending order, the scan's order.
 *
 * <p>Memory: the scan's chunk and decode scratch are admitted through the read context's governor
 * (the query's, never the store's {@code DERIVED} pool) in a worker scope under the store's scope,
 * closed before returning; encoded keys live in the context's reusable key scratch. The per-row
 * loop allocates no object.
 */
final class IndexScanLookup {

  private IndexScanLookup() {}

  /**
   * Fills {@code out} with up to {@code maxResults} visible offsets whose key equals {@code
   * keys[position]} and returns their count; marks the context truncated when another visible match
   * exists past the cap.
   */
  static int lookupAll(
      ReadSnapshot snapshot,
      IndexInfo info,
      NodeTable table,
      MemoryScope parentScope,
      ValueVector keys,
      int position,
      long[] out,
      int maxResults,
      StorageIndex.Visibility visibility,
      IndexReadContext context) {
    HashIndex.IndexArguments.checkOutput(out, maxResults);
    context.begin();
    IndexMetrics readMetrics = context.metrics();
    readMetrics.recordScanLookup();
    readMetrics.setMode(IndexAccessMode.SCAN);
    if (keys.isNull(position)) {
      return 0;
    }
    int columnId = info.columnId();
    if (!info.isSingleKey() || columnId < 0 || columnId >= table.columnCount()) {
      throw new FormatException(
          "index " + info.name() + " names no single stored key column for a scan lookup");
    }
    IndexKeyEncoding keyType =
        IndexKeyEncoding.of(
            info.keyTypeCode(), IndexKeyEncoding.logicalCode(table.columnType(columnId)));
    keyType.requireSupported(info.name());
    int probeLength = IndexKeyCodec.encodedLength(keys, position, keyType);
    byte[] probe = context.probeKey(probeLength);
    IndexKeyCodec.encodeInto(keys, position, keyType, probe, 0);
    IndexCancellation.check(parentScope);
    MemoryScope scanScope = parentScope.createChild("index-scan-lookup", ScopeRole.WORKER);
    NodeTableScanState scan = null;
    DataChunk chunk = null;
    try {
      scan =
          table.scan(
              snapshot,
              List.of(NodeTable.INTERNAL_ID_COLUMN_ID, columnId),
              context.governor(),
              scanScope);
      chunk = DataChunk.create(IndexRebuilder.SCAN_BATCH_ROWS, context.governor(), scanScope);
      for (int slot = 0; slot < scan.vectorLayouts().size(); slot++) {
        chunk.setVector(
            slot,
            ValueVector.allocate(
                scan.vectorLayouts().get(slot),
                chunk.capacity(),
                chunk.state(),
                context.governor(),
                scanScope));
      }
      int returned = 0;
      while (true) {
        IndexCancellation.check(parentScope);
        if (!scan.next(chunk)) {
          return returned;
        }
        returned =
            matchBatch(
                chunk, keyType, probe, probeLength, out, maxResults, returned, visibility, context);
        if (returned < 0) {
          return maxResults;
        }
      }
    } finally {
      try {
        if (chunk != null) {
          chunk.close();
        }
        if (scan != null) {
          scan.close();
        }
      } finally {
        scanScope.close();
      }
    }
  }

  /**
   * Appends the batch's visible matches after {@code returned} and returns the new count, or -1
   * once a match past the cap marked the context truncated.
   */
  private static int matchBatch(
      DataChunk chunk,
      IndexKeyEncoding keyType,
      byte[] probe,
      int probeLength,
      long[] out,
      int maxResults,
      int returned,
      StorageIndex.Visibility visibility,
      IndexReadContext context) {
    int rows = chunk.rowCount();
    VectorView ids = chunk.vector(0).view();
    ValueVector values = chunk.vector(1);
    IndexMetrics readMetrics = context.metrics();
    int count = returned;
    for (int row = 0; row < rows; row++) {
      if (values.isNull(row)) {
        continue;
      }
      int length = IndexKeyCodec.encodedLength(values, row, keyType);
      // Equal keys have equal encodings, so a length mismatch needs no encoding.
      if (length != probeLength) {
        continue;
      }
      byte[] candidate = context.upperKey(length);
      IndexKeyCodec.encodeInto(values, row, keyType, candidate, 0);
      readMetrics.recordKeyComparison();
      if (IndexKeyCodec.compareUnsigned(probe, probeLength, candidate, length) != 0) {
        continue;
      }
      long offset = ids.offsetAt(row);
      if (!visibility.isVisible(offset)) {
        readMetrics.recordEntryHidden();
        continue;
      }
      if (count == maxResults) {
        context.markTruncated();
        return -1;
      }
      out[count++] = offset;
      readMetrics.recordEntryReturned();
    }
    return count;
  }

  /**
   * The visible offset whose primary key equals {@code keys[position]}, or {@code -1} for a miss.
   *
   * @throws FormatException when two visible rows share the key, as the rebuild would
   */
  static long lookupPrimary(
      ReadSnapshot snapshot,
      IndexInfo info,
      NodeTable table,
      MemoryScope parentScope,
      ValueVector keys,
      int position,
      StorageIndex.Visibility visibility,
      IndexReadContext context) {
    long[] pair = context.primaryPair();
    int found =
        lookupAll(snapshot, info, table, parentScope, keys, position, pair, 2, visibility, context);
    if (found == 0) {
      return -1;
    }
    if (found > 1 || context.truncated()) {
      throw new FormatException(
          "primary index " + info.name() + " has duplicate visible keys in its scanned column");
    }
    return pair[0];
  }
}
