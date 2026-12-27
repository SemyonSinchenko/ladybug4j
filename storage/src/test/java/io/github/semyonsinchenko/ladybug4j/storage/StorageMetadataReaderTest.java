package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.Catalog;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The storage-metadata decoder over the committed native fixtures: node and relationship sections,
 * source locations, the opaque page-manager tail, and the no-data-page guard (tasks 3.1-3.3, 4.1).
 */
class StorageMetadataReaderTest {

  @Test
  void personFixtureMetadataDecodesWithSourceLocations(@TempDir Path tempDir) {
    Path db = CatalogFixtures.write(CatalogFixtures.database("fixture-db"), "person.bin", tempDir);
    try (PageFile file = PageFile.open(db)) {
      DatabaseHeader header = readHeader(file);
      Catalog catalog = CatalogReader.read(file, header);
      StorageMetadata metadata = StorageMetadataReader.read(file, header, catalog);
      assertEquals(1, metadata.nodeTables().size());
      StorageMetadata.NodeTableStorage person = metadata.nodeTables().get(0);
      assertEquals(0, person.tableId());
      assertTrue(person.sourceLocation().contains("page 18"), person.sourceLocation());
      assertEquals(1, person.nodeGroups().size());
      assertEquals(3, person.declaredCardinality());
      assertEquals(2, person.stats().columnCount());
      assertEquals(1, person.indexes().size());
      StorageMetadata.IndexStorageInfo pk = person.indexes().get(0);
      assertEquals("_PK", pk.name());
      assertEquals("HASH", pk.indexType());
      assertTrue(pk.primary());
      assertTrue(pk.builtin());
      assertEquals(8, pk.opaqueStorageBufferSize());
      assertEquals(0, metadata.relGroups().size());
      assertEquals(0, metadata.pageManagerFreeRanges().size());
      assertEquals(0, file.outstandingLeases());
      assertTrue(file.drainLeakReports().isEmpty());
    }
  }

  @Test
  void multiFixtureExposesCsrRelationshipMetadataForBothDirections(@TempDir Path tempDir) {
    Path db =
        CatalogFixtures.write(CatalogFixtures.database("fixture-db-multi"), "multi.bin", tempDir);
    try (PageFile file = PageFile.open(db)) {
      DatabaseHeader header = readHeader(file);
      Catalog catalog = CatalogReader.read(file, header);
      StorageMetadata metadata = StorageMetadataReader.read(file, header, catalog);
      assertEquals(1, metadata.nodeTables().size());
      assertEquals(12, metadata.nodeTables().get(0).declaredCardinality());
      assertEquals(1, metadata.relGroups().size());
      StorageMetadata.RelGroupStorage knows = metadata.relGroups().get(0);
      assertEquals(2, knows.groupId());
      assertEquals(1, knows.inners().size());
      StorageMetadata.InnerRelStorage inner = knows.inners().get(0);
      assertEquals(0, inner.srcTableId());
      assertEquals(0, inner.dstTableId());
      assertEquals(1, inner.relTableId());
      assertEquals(30, inner.nextRelOffset());
      // Both per-direction CSR collections carry one CSR-format node group of 12 values.
      assertEquals(2, inner.directions().size());
      assertEquals(1, inner.direction(RelDirection.FWD).nodeGroups().size());
      assertEquals(1, inner.direction(RelDirection.BWD).nodeGroups().size());
      for (StorageMetadata.RelDirectionStorage direction : inner.directions()) {
        StorageMetadata.NodeGroupMetadata group = direction.nodeGroups().get(0);
        assertTrue(group.isCsr());
        assertNotNull(group.checkpointed());
        assertEquals(1, group.checkpointed().csrOffsetChunks().size());
        assertEquals(1, group.checkpointed().csrLengthChunks().size());
        StorageMetadata.ColumnChunkData firstOffsetSegment =
            group.checkpointed().csrOffsetChunks().get(0).segments().get(0);
        assertEquals("UINT64(UINT64)", firstOffsetSegment.dataType().toString());
        assertEquals(12, firstOffsetSegment.numValues());
        assertTrue(firstOffsetSegment.metadata().pageRange().numPages() >= 1);
      }
      assertTrue(inner.sourceLocation().contains("page "), inner.sourceLocation());
    }
  }

  @Test
  void unknownStorageTableReferencesFailAtTheirSource(@TempDir Path tempDir) {
    byte[] bytes = CatalogFixtures.database("fixture-db-multi");
    // The node section's tableId sits at the metadata range start plus 8 bytes
    // (metadata starts at page 42 for this fixture); set it to an unknown table id.
    int tableIdOffset = 42 * NativeFormat.PAGE_SIZE + 8;
    byte[] mutated = CatalogFixtures.withByte(bytes, tableIdOffset, 0x7F);
    Path db = CatalogFixtures.write(mutated, "corrupt-ref.bin", tempDir);
    try (PageFile file = PageFile.open(db)) {
      DatabaseHeader header = readHeader(file);
      Catalog catalog = CatalogReader.read(file, header);
      FormatException failure =
          assertThrows(
              FormatException.class, () -> StorageMetadataReader.read(file, header, catalog));
      assertTrue(
          failure.getMessage().contains("which the catalog does not declare"),
          failure.getMessage());
      assertTrue(failure.getMessage().contains("page 42"), failure.getMessage());
    }
  }

  @Test
  void nonNativeRelationshipStorageUsesTheStableUnsupportedDiagnostic(@TempDir Path tempDir) {
    byte[] bytes = CatalogFixtures.database("fixture-db-multi");
    // The committed fixture's "Knows" rel-group entry stores storageFormatCode at this byte; the
    // manifest hash pins the surrounding catalog bytes.
    int storageFormatOffset = 0x290B4;
    assertEquals(0, bytes[storageFormatOffset]);
    byte[] mutated = CatalogFixtures.withByte(bytes, storageFormatOffset, 1);
    Path db = CatalogFixtures.write(mutated, "non-native-rel.bin", tempDir);
    try (PageFile file = PageFile.open(db)) {
      DatabaseHeader header = readHeader(file);
      Catalog catalog = CatalogReader.read(file, header);
      UnsupportedFeatureException failure =
          assertThrows(
              UnsupportedFeatureException.class,
              () -> StorageMetadataReader.read(file, header, catalog));
      assertEquals("LBJ-storage-table", failure.diagnosticId());
      assertTrue(
          failure.getMessage().contains("non-native storage format 1"), failure.getMessage());
      assertEquals(0, file.outstandingLeases());
    }
  }

  @Test
  void relationshipStorageGroupIdMustReferenceARelationshipGroup(@TempDir Path tempDir) {
    byte[] bytes = CatalogFixtures.database("fixture-db-multi");
    // The metadata section starts at page 42; the first rel-group record begins at offset 696.
    int groupIdOffset = 42 * NativeFormat.PAGE_SIZE + 696;
    assertEquals(2, bytes[groupIdOffset]);
    byte[] mutated = CatalogFixtures.withByte(bytes, groupIdOffset, 0);
    Path db = CatalogFixtures.write(mutated, "wrong-rel-group-kind.bin", tempDir);
    try (PageFile file = PageFile.open(db)) {
      DatabaseHeader header = readHeader(file);
      Catalog catalog = CatalogReader.read(file, header);
      FormatException failure =
          assertThrows(
              FormatException.class, () -> StorageMetadataReader.read(file, header, catalog));
      assertTrue(
          failure.getMessage().contains("which is not a relationship group"), failure.getMessage());
      assertEquals(0, file.outstandingLeases());
    }
  }

  @Test
  void chunkPageRangesMustFitTheHeaderGeometry(@TempDir Path tempDir) {
    byte[] bytes = CatalogFixtures.database("fixture-db-multi");
    DatabaseHeader header = headerOf(bytes);
    // Locate the age chunk's start-page field by scanning the metadata range for the encoded
    // page range (4 pages, 1 page of length) of the INT64 data chunk; the STRING chunk is
    // CONSTANT (INVALID_PAGE_IDX, 0 pages), so the first (4,1) run belongs to the data chunk.
    int start = 42 * NativeFormat.PAGE_SIZE;
    int candidate = -1;
    for (int i = start + 8; i < start + 900; i++) {
      if ((bytes[i] & 0xFF) == 4
          && bytes[i + 1] == 0
          && bytes[i + 2] == 0
          && bytes[i + 3] == 0
          && (bytes[i + 4] & 0xFF) == 1
          && bytes[i + 5] == 0
          && bytes[i + 6] == 0
          && bytes[i + 7] == 0) {
        candidate = i;
        break;
      }
    }
    assertTrue(candidate > 0, "age chunk page range not located");
    byte[] mutated = CatalogFixtures.withByte(bytes, candidate, 0x7F);
    Path db = CatalogFixtures.write(mutated, "bad-pages.bin", tempDir);
    try (PageFile file = PageFile.open(db)) {
      Catalog catalog = CatalogReader.read(file, header);
      FormatException failure =
          assertThrows(
              FormatException.class, () -> StorageMetadataReader.read(file, header, catalog));
      assertTrue(failure.getMessage().contains("leaves the header's"), failure.getMessage());
    }
  }

  @Test
  void catalogInspectionNeverReadsADataPayloadPage(@TempDir Path tempDir) {
    // Zero every page outside the header page and the two header-declared ranges, then decode:
    // the results must be byte-for-byte identical to the pristine decode. A reader that touched a
    // column-payload page would decode different bytes (this fixture's data pages 1..40 are
    // non-zero, asserted below), so the equality is the guard.
    byte[] bytes = CatalogFixtures.database("fixture-db-multi");
    DatabaseHeader header = headerOf(bytes);
    int catalogStart = header.catalogPageRange().startPageIdx();
    int catalogEnd = catalogStart + header.catalogPageRange().numPages();
    int metadataStart = header.metadataPageRange().startPageIdx();
    int metadataEnd = metadataStart + header.metadataPageRange().numPages();
    byte[] blanked = bytes.clone();
    for (int page = 1; page < header.dataFileNumPages(); page++) {
      boolean inCatalog = page >= catalogStart && page < catalogEnd;
      boolean inMetadata = page >= metadataStart && page < metadataEnd;
      if (!inCatalog && !inMetadata) {
        java.util.Arrays.fill(
            blanked, page * NativeFormat.PAGE_SIZE, (page + 1) * NativeFormat.PAGE_SIZE, (byte) 0);
      }
    }
    assertFalse(java.util.Arrays.equals(bytes, blanked), "fixture data pages must be non-zero");
    Path pristineDb = CatalogFixtures.write(bytes, "pristine.bin", tempDir);
    Path blankedDb = CatalogFixtures.write(blanked, "blanked.bin", tempDir);
    try (PageFile pristine = PageFile.open(pristineDb);
        PageFile blankedFile = PageFile.open(blankedDb)) {
      Catalog pristineCatalog = CatalogReader.read(pristine, header);
      StorageMetadata pristineMetadata =
          StorageMetadataReader.read(pristine, header, pristineCatalog);
      Catalog blankedCatalog = CatalogReader.read(blankedFile, header);
      StorageMetadata blankedMetadata =
          StorageMetadataReader.read(blankedFile, header, blankedCatalog);
      assertEquals(pristineCatalog, blankedCatalog);
      assertEquals(pristineMetadata, blankedMetadata);
      assertEquals(0, pristine.outstandingLeases());
      assertEquals(0, blankedFile.outstandingLeases());
    }
  }

  @Test
  void versionInfoCarriesUntrackedSlotsAsNullEntries() {
    var tracked = new StorageMetadata.VectorVersionMetadata(1, 0, 5L, null, "page 1 offset 2");
    var untrackedSlot =
        new StorageMetadata.VectorVersionMetadata(2, 0, null, null, "page 1 offset 9");
    var metadata =
        new StorageMetadata.VersionInfoMetadata(
            java.util.Arrays.asList(tracked, null, untrackedSlot), "page 1 offset 0");
    assertEquals(3, metadata.vectorCount());
    assertNull(metadata.vectors().get(1));
    assertThrows(UnsupportedOperationException.class, () -> metadata.vectors().add(null));
  }

  private static DatabaseHeader headerOf(byte[] databaseBytes) {
    return DatabaseHeader.decode(
        io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatReader.over(
            databaseBytes, 0, DatabaseHeader.NATIVE_BYTE_WIDTH));
  }

  private static DatabaseHeader readHeader(PageFile file) {
    byte[] pageZero;
    try (PageFile.Lease lease = file.leaseHeaderPage()) {
      pageZero = lease.readPage(0);
    }
    return DatabaseHeader.decode(
        io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatReader.over(
            pageZero, 0, DatabaseHeader.NATIVE_BYTE_WIDTH));
  }
}
