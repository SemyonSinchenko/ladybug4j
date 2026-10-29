package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.Catalog;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Deterministic rejections of the derived negative fixtures: every mutation fails at its recorded
 * stage, publishes no rows, leaks no page leases, and leaves the file unchanged.
 */
class NodeScanNegativeTest {

  private MemoryScope scope;
  private MemoryGovernor governor;

  @BeforeEach
  void openExecution() {
    scope = MemoryScope.create("negative-test", ScopeRole.QUERY);
    governor = new MemoryGovernor(512L * 1024 * 1024, new MemoryMetrics());
  }

  @AfterEach
  void closeExecution() {
    scope.close();
  }

  private static Path negative(String name) {
    return NodeScanFixtures.root().resolve("negatives").resolve(name);
  }

  @Test
  void corruptSegmentCountFailsAtMetadataDecode() {
    Path file = negative("corrupt-segment-count.scan-db");
    String before = NodeScanFixtures.sha256(file);
    assertThrows(FormatException.class, () -> openDirectly(file));
    assertEquals(before, NodeScanFixtures.sha256(file));
  }

  private static void openDirectly(Path file) {
    PageFile file2 = PageFile.open(file);
    try {
      byte[] pageZero;
      try (PageFile.Lease lease = file2.leaseHeaderPage()) {
        pageZero = lease.readPage(0);
      }
      DatabaseHeader header =
          DatabaseHeader.decode(
              io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatReader.over(
                  pageZero, 0, DatabaseHeader.NATIVE_BYTE_WIDTH));
      Catalog catalog = CatalogReader.read(file2, header);
      StorageMetadataReader.read(file2, header, catalog);
    } finally {
      file2.close();
    }
  }

  @Test
  void corruptCodecCodeFailsAtMetadataDecode() {
    // The storage-metadata reader carries the codec vocabulary, so an unknown code fails the
    // metadata decode itself - earlier than the table open's eager codec validation.
    Path file = negative("corrupt-codec-code.scan-db");
    String before = NodeScanFixtures.sha256(file);
    FormatException failure = assertThrows(FormatException.class, () -> openDirectly(file));
    assertTrue(failure.getMessage().contains("compression type 9"));
    assertEquals(before, NodeScanFixtures.sha256(file));
  }

  @Test
  void corruptDictionaryOffsetFailsBeforeAnyStringViewIsPublished() {
    Path file = negative("corrupt-dictionary-offset.scan-db");
    String before = NodeScanFixtures.sha256(file);
    PageFile copy = PageFile.open(file);
    try {
      byte[] pageZero;
      try (PageFile.Lease lease = copy.leaseHeaderPage()) {
        pageZero = lease.readPage(0);
      }
      DatabaseHeader header =
          DatabaseHeader.decode(
              io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatReader.over(
                  pageZero, 0, DatabaseHeader.NATIVE_BYTE_WIDTH));
      Catalog catalog = CatalogReader.read(copy, header);
      StorageMetadata metadata = StorageMetadataReader.read(copy, header, catalog);
      var entry = catalog.tableByName("person");
      assertNotNull(entry);
      StorageMetadata.NodeTableStorage storage = null;
      for (StorageMetadata.NodeTableStorage candidate : metadata.nodeTables()) {
        if (candidate.tableId() == entry.oid().value()) {
          storage = candidate;
        }
      }
      assertNotNull(storage);
      BufferManager cache = TestPageCaches.open(copy);
      NodeTable table = NodeTable.open(entry, storage, cache);
      try (cache;
          NodeTableScanState scan = TestReads.scan(table, List.of(5))) {
        DataChunk chunk = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
        chunk.setVector(
            0,
            ValueVector.allocate(
                scan.vectorLayouts().get(0), chunk.capacity(), chunk.state(), governor, scope));
        try {
          // The mutated offset fails the dictionary validation before any row is published.
          assertThrows(FormatException.class, () -> assertTrue(scan.next(chunk)));
          assertEquals(0, scan.frames().outstandingPins());
          assertTrue(cache.status().loads() > 0, "the failing batch pinned pages");
          assertEquals(0, cache.status().outstandingPins(), "a failed scan keeps no pin");
        } finally {
          chunk.close();
          copy.close();
        }
        assertEquals(before, NodeScanFixtures.sha256(file));
      }
      assertEquals(0, copy.outstandingLeases());
    } finally {
      if (copy.outstandingLeases() > 0) {
        copy.close();
      }
    }
  }

  @Test
  void corruptVersionStatusFailsAtMetadataDecode() {
    Path file = negative("corrupt-version-status.scan-deletes-db");
    String before = NodeScanFixtures.sha256(file);
    assertThrows(FormatException.class, () -> openDirectly(file));
    assertEquals(before, NodeScanFixtures.sha256(file));
  }
}
