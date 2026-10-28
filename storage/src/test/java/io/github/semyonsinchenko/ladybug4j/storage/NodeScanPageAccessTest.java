package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.CompressionType;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Page-access frames make a multi-morsel scan read every page of its projection exactly once. */
class NodeScanPageAccessTest {

  @Test
  void fullProjectionReadsEachPageOnceAcrossMorsels() {
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.open("scan-db", "person");
        MemoryScope scope = MemoryScope.create("page-once", ScopeRole.QUERY)) {
      NodeTable table = opened.table();
      List<Integer> projection = List.of(0, 1, 2, 3, 4, 5, 6);
      Set<Integer> pages = new HashSet<>();
      for (int columnId : projection) {
        for (StorageMetadata.ColumnChunkData segment : ReferenceDecoder.segments(table, columnId)) {
          addPages(pages, segment);
          if (segment.stringData() != null) {
            addPages(pages, segment.stringData().indexChunk());
            addPages(pages, segment.stringData().dictionaryOffsetChunk());
            addPages(pages, segment.stringData().dictionaryDataChunk());
          }
        }
      }
      MemoryGovernor governor = new MemoryGovernor(64L << 20, new MemoryMetrics());
      ScanMetrics.Snapshot metrics;
      int morsels = 0;
      // A budget that holds the whole working set: no page is ever read twice.
      try (NodeTableScanState scan =
              table.scan(
                  opened.file().acquireReadSnapshot(),
                  projection,
                  Map.of(),
                  null,
                  governor,
                  scope,
                  pages.size());
          DataChunk chunk = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope)) {
        for (int slot = 0; slot < projection.size(); slot++) {
          chunk.setVector(
              slot,
              ValueVector.allocate(
                  scan.vectorLayouts().get(slot),
                  chunk.capacity(),
                  chunk.state(),
                  governor,
                  scope));
        }
        while (scan.next(chunk)) {
          morsels++;
        }
        metrics = scan.metrics().snapshot();
        assertEquals(0, scan.frames().evictions());
        assertEquals(0, scan.frames().outstandingPins());
      }
      assertEquals(5, morsels);
      assertEquals(pages.size(), metrics.pagesRead(), "each projected page is read once");
      assertTrue(metrics.pageHits() > 0, "pages straddling morsels are served from frames");
      assertEquals(metrics.pagesRead() + metrics.pageHits(), metrics.pagePins());
      assertEquals((long) pages.size() * NativeFormat.PAGE_SIZE, metrics.bytesRead());

      // The default budget is smaller than this projection's working set: frames are reused, the
      // resident count never exceeds the budget, and every page is still read at least once.
      try (NodeTableScanState scan =
              table.scan(opened.file().acquireReadSnapshot(), projection, governor, scope);
          DataChunk chunk = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope)) {
        for (int slot = 0; slot < projection.size(); slot++) {
          chunk.setVector(
              slot,
              ValueVector.allocate(
                  scan.vectorLayouts().get(slot),
                  chunk.capacity(),
                  chunk.state(),
                  governor,
                  scope));
        }
        while (scan.next(chunk)) {
          assertTrue(scan.frames().residentFrames() <= scan.frames().frameCount());
        }
        assertTrue(scan.frames().evictions() > 0);
        assertEquals(scan.frames().frameCount(), scan.frames().highWaterResidentFrames());
        assertTrue(scan.metrics().pagesRead() >= pages.size());
      }
    }
  }

  private static void addPages(Set<Integer> pages, StorageMetadata.ColumnChunkData segment) {
    addRange(pages, segment.metadata());
    if (segment.nullData() != null) {
      addRange(pages, segment.nullData());
    }
  }

  private static void addRange(Set<Integer> pages, StorageMetadata.ColumnChunkMetadata metadata) {
    if (metadata.compression().compressionCode() == CompressionType.CONSTANT.nativeCode()
        || metadata.pageRange().isAbsent()) {
      return;
    }
    for (int page = 0; page < metadata.pageRange().numPages(); page++) {
      pages.add(metadata.pageRange().startPageIdx() + page);
    }
  }
}
