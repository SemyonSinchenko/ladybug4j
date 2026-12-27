package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.CompressionType;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanMetrics;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** The shared page cache makes a multi-morsel scan read every page of its projection once. */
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
        assertEquals(0, opened.cache().status().missEvictions());
        assertEquals(0, opened.cache().status().outstandingPins());
      }
      assertEquals(5, morsels);
      assertEquals(pages.size(), metrics.pagesRead(), "each projected page is read once");
      assertTrue(metrics.pageHits() > 0, "pages straddling morsels are served from frames");
      assertEquals(metrics.pagesRead() + metrics.pageHits(), metrics.pagePins());
      assertEquals((long) pages.size() * NativeFormat.PAGE_SIZE, metrics.bytesRead());
    }
  }

  @Test
  void aPageCacheSmallerThanTheWorkingSetReusesFrames() {
    List<Integer> projection = List.of(0, 1, 2, 3, 4, 5, 6);
    long stateBytes;
    try (NodeScanFixtures.Opened probe = NodeScanFixtures.open("scan-db", "person")) {
      stateBytes = probe.file().filePageCount() * Long.BYTES;
    }
    // A PAGE_CACHE share of exactly one block of frames plus the state array.
    long share = BufferManager.BLOCK_BYTES + stateBytes;
    long budget =
        (share * 100 + Limits.PAGE_CACHE_SHARE_PERCENT - 1) / Limits.PAGE_CACHE_SHARE_PERCENT;
    MemoryManager memory = new MemoryManager(budget, budget, Duration.ofSeconds(30));
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.open("scan-db", "person", memory);
        MemoryScope scope = MemoryScope.create("page-reuse", ScopeRole.QUERY)) {
      assertTrue(memory.shareBytes(MemoryPool.PAGE_CACHE) >= share);
      assertTrue(memory.shareBytes(MemoryPool.PAGE_CACHE) < share + BufferManager.BLOCK_BYTES);
      NodeTable table = opened.table();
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
      assertTrue(pages.size() > BufferManager.BLOCK_FRAMES, "the working set exceeds one block");
      MemoryGovernor governor = new MemoryGovernor(64L << 20, new MemoryMetrics());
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
          PageCacheStatus status = opened.cache().status();
          assertTrue(status.residentFrames() <= status.frames());
          assertTrue(
              memory.status().pool(MemoryPool.PAGE_CACHE).currentBytes()
                  <= memory.shareBytes(MemoryPool.PAGE_CACHE),
              "PAGE_CACHE never exceeds its share");
        }
        PageCacheStatus status = opened.cache().status();
        assertTrue(status.missEvictions() > 0);
        assertEquals(BufferManager.BLOCK_FRAMES, status.frames());
        assertEquals(BufferManager.BLOCK_FRAMES, status.highWaterFrames());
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
