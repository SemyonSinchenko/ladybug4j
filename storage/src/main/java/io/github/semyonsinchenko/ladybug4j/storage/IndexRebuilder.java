package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.catalog.LogicalTypeFrame;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.IndexType;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryLimitExceededException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexInfo;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexMetrics;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ReadSnapshot;
import java.util.List;

/**
 * Builds a functional index from the committed, visible rows of one node table. The scan is the
 * production {@link NodeTable#scan} path, so nulls and checkpointed deletes are handled by the same
 * column-scan machinery rather than by a second decoder.
 *
 * <p>The result is cached only in the owning {@link IndexStore}; no file is written or
 * checkpointed. Rebuild allocation, including the scan chunk, is admitted through the governor; a
 * failed or denied build releases every partial array, and a denial surfaces as {@link
 * IndexRebuildDeniedException} so the slot discloses SCAN.
 */
final class IndexRebuilder {

  /**
   * The rows of the rebuild scan's chunk. A rebuild runs outside any execution, so it has no
   * execution vector capacity; its batch is the native default, a storage constant.
   */
  static final int SCAN_BATCH_ROWS = 2048;

  private IndexRebuilder() {}

  static OwnedIndex rebuild(
      ReadSnapshot snapshot,
      IndexInfo info,
      NodeTable table,
      MemoryGovernor governor,
      MemoryScope parentScope,
      IndexMetrics metrics) {
    if (info.indexType().equals(IndexType.HASH.typeName()) && !info.primary()) {
      throw new UnsupportedFeatureException(
          StorageContracts.STORAGE_INDEX,
          "secondary HASH index " + info.name() + " is outside the accepted rebuild matrix");
    }
    if (IndexCodes.indexType(info.indexType()) == null) {
      throw new UnsupportedFeatureException(
          StorageContracts.STORAGE_INDEX, "index type " + info.indexType() + " is not rebuildable");
    }
    if (!info.isSingleKey()) {
      throw new UnsupportedFeatureException(
          StorageContracts.STORAGE_INDEX, "composite index " + info.name() + " is not rebuildable");
    }
    int columnId = info.columnId();
    if (columnId < 0 || columnId >= table.columnCount()) {
      throw new FormatException(
          "rebuild for " + info.name() + " names stored column " + columnId + " outside the table");
    }
    LogicalTypeFrame columnType = table.columnType(columnId);
    if (columnType.physicalCode() != info.keyTypeCode()) {
      throw new FormatException(
          "rebuild for "
              + info.name()
              + " has key type code "
              + info.keyTypeCode()
              + " but column "
              + columnId
              + " is physical type "
              + columnType.physicalCode());
    }
    IndexKeyEncoding keyType =
        IndexKeyEncoding.of(info.keyTypeCode(), IndexKeyEncoding.logicalCode(columnType));
    keyType.requireSupported(info.name());
    IndexCancellation.check(parentScope);
    long started = System.nanoTime();
    RebuildMemory memory = new RebuildMemory(governor, info.name());
    RebuiltHashIndex.Builder hashBuilder = null;
    RebuiltOrderedIndex.Builder orderedBuilder = null;
    MemoryScope scanScope = null;
    NodeTableScanState scan = null;
    DataChunk chunk = null;
    boolean published = false;
    try {
      if (info.indexType().equals(IndexType.HASH.typeName())) {
        hashBuilder =
            RebuiltHashIndex.builder(
                info, keyType, table.cardinality(), parentScope, metrics, memory);
      } else {
        orderedBuilder =
            RebuiltOrderedIndex.builder(
                info, keyType, table.cardinality(), parentScope, metrics, memory);
      }
      scanScope = parentScope.createChild("index-rebuild-scan", ScopeRole.WORKER);
      scan =
          table.scan(
              snapshot,
              List.of(NodeTable.INTERNAL_ID_COLUMN_ID, info.columnId()),
              governor,
              scanScope);
      chunk = DataChunk.create(SCAN_BATCH_ROWS, governor, scanScope);
      for (int slot = 0; slot < scan.vectorLayouts().size(); slot++) {
        chunk.setVector(
            slot,
            ValueVector.allocate(
                scan.vectorLayouts().get(slot),
                chunk.capacity(),
                chunk.state(),
                governor,
                scanScope));
      }
      long rows = 0;
      while (true) {
        IndexCancellation.check(parentScope);
        if (!scan.next(chunk)) {
          break;
        }
        int batchRows = chunk.rowCount();
        VectorView ids = chunk.vector(0).view();
        if (ids.count() < batchRows) {
          throw new IllegalStateException(
              "rebuild scan for "
                  + info.name()
                  + " published "
                  + ids.count()
                  + " internal IDs for "
                  + batchRows
                  + " rows");
        }
        ValueVector keys = chunk.vector(1);
        for (int row = 0; row < batchRows; row++) {
          if ((rows++ & 255) == 0) {
            IndexCancellation.check(parentScope);
          }
          long tableId = ids.tableIdAt(row);
          if (tableId != table.tableId()) {
            throw new FormatException(
                "rebuild scan for "
                    + info.name()
                    + " saw table id "
                    + tableId
                    + " instead of "
                    + table.tableId());
          }
          long offset = ids.offsetAt(row);
          if (!table.isVisible(offset)) {
            continue;
          }
          if (hashBuilder != null) {
            hashBuilder.add(keys, row, offset);
          } else {
            orderedBuilder.add(keys, row, offset);
          }
        }
      }
      // Release the scan before building so a scan-scope close failure cannot strand a
      // published index's reservation, and so the sort's peak does not overlap the scan chunk.
      chunk.close();
      chunk = null;
      scan.close();
      scan = null;
      scanScope.close();
      scanScope = null;
      OwnedIndex index;
      int entries;
      if (hashBuilder != null) {
        RebuiltHashIndex rebuilt = hashBuilder.build();
        entries = rebuilt.entryCount();
        index = rebuilt;
      } else {
        RebuiltOrderedIndex rebuilt = orderedBuilder.build();
        entries = rebuilt.entryCount();
        index = rebuilt;
      }
      metrics.recordRebuild(entries, memory.bytes(), System.nanoTime() - started);
      published = true;
      return index;
    } catch (MemoryLimitExceededException denied) {
      throw IndexRebuildDeniedException.budget(
          "memory governor denied the rebuild scan for " + info.name() + ": " + denied.getMessage(),
          denied);
    } finally {
      try {
        if (chunk != null) {
          chunk.close();
        }
        if (scan != null) {
          scan.close();
        }
      } finally {
        try {
          if (scanScope != null) {
            scanScope.close();
          }
        } finally {
          if (!published) {
            if (hashBuilder != null) {
              hashBuilder.close();
            }
            if (orderedBuilder != null) {
              orderedBuilder.close();
            }
            memory.close();
          }
        }
      }
    }
  }
}
