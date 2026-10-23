package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.catalog.Catalog;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatReader;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class IndexStoreSmokeTest {

  @Test
  void opensLazilyAndLooksUpPrimaryAndSecondaryKeys() {
    try (MemoryScope scope = MemoryScope.create("index-smoke", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(512L * 1024 * 1024, new MemoryMetrics());
      try (IndexFixtures.Opened opened = IndexFixtures.open("index-db", governor, scope)) {
        NodeTable person = opened.table("Person");
        IndexDescriptor pk = person.indexDescriptor("_PK");
        assertNotNull(pk);
        assertEquals(IndexAccessMode.NATIVE, pk.plannedMode());
        assertEquals(IndexAccessMode.SCAN, pk.effectiveMode());
        assertEquals(0, opened.file().outstandingLeases());

        try (ValueVector key = longVector(governor, scope, 42)) {
          assertEquals(41, person.lookupPrimaryKey(key, 0));
          assertEquals(IndexAccessMode.NATIVE, person.indexDescriptor("_PK").effectiveMode());
        }

        try (ValueVector key = stringVector(governor, scope, "Alice")) {
          long[] out = new long[128];
          int count = person.lookupSecondary("personFirstName", key, 0, out, out.length);
          assertEquals(49, count);
          assertEquals(7, out[0]);
          assertEquals(
              IndexAccessMode.NATIVE, person.indexDescriptor("personFirstName").effectiveMode());
        }
      }
    }
  }

  @Test
  void hashPrimaryIndexRejectsRangeWithoutDecodingSlots() {
    try (MemoryScope scope = MemoryScope.create("index-hash-range", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(512L * 1024 * 1024, new MemoryMetrics());
      try (IndexFixtures.Opened opened = IndexFixtures.open("index-db", governor, scope)) {
        NodeTable person = opened.table("Person");
        StorageIndex index = person.storageIndex("_PK");
        long pagesBefore = index.metrics().snapshot().pagesRead();
        UnsupportedFeatureException failure =
            assertThrows(
                UnsupportedFeatureException.class,
                () ->
                    index.scanRange(
                        null,
                        -1,
                        true,
                        null,
                        -1,
                        true,
                        new long[1],
                        1,
                        StorageIndex.Visibility.all()));
        assertEquals("LBJ-storage-index", failure.diagnosticId());
        assertEquals(pagesBefore, index.metrics().snapshot().pagesRead());
        assertEquals(
            -1, person.scanSecondaryRange("_PK", null, -1, true, null, -1, true, new long[1], 1));
      }
    }
  }

  @Test
  void callerArgumentErrorsDoNotPoisonTheLoadedIndex() {
    try (MemoryScope scope = MemoryScope.create("index-argument-errors", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(512L * 1024 * 1024, new MemoryMetrics());
      try (IndexFixtures.Opened opened = IndexFixtures.open("index-db", governor, scope)) {
        NodeTable person = opened.table("Person");
        try (ValueVector key = stringVector(governor, scope, "Alice")) {
          long[] out = new long[4];
          long[] warm = new long[8];
          assertEquals(8, person.lookupSecondary("personFirstName", key, 0, warm, warm.length));
          assertThrows(
              IllegalArgumentException.class,
              () -> person.lookupSecondary("personFirstName", key, 0, out, out.length + 1));
          assertThrows(
              IllegalArgumentException.class,
              () ->
                  person.scanSecondaryRange(
                      "personFirstName", key, 0, true, null, -1, true, out, out.length + 1));
        }
        assertEquals(
            IndexAccessMode.NATIVE, person.indexDescriptor("personFirstName").effectiveMode());
      }
    }
  }

  @Test
  void indexStoreRefusesPendingWalArtifacts(@TempDir Path tempDir) throws Exception {
    Path db = tempDir.resolve("index-db");
    Files.copy(IndexFixtures.database(), db);
    Files.writeString(Path.of(db + ".wal"), "");
    try (MemoryScope scope = MemoryScope.create("index-pending-wal", ScopeRole.QUERY);
        PageFile file = PageFile.open(db)) {
      byte[] pageZero;
      try (PageFile.Lease lease = file.leaseHeaderPage()) {
        pageZero = lease.readPage(0);
      }
      DatabaseHeader header =
          DatabaseHeader.decode(FormatReader.over(pageZero, 0, DatabaseHeader.NATIVE_BYTE_WIDTH));
      Catalog catalog = CatalogReader.read(file, header);
      StorageMetadata metadata = StorageMetadataReader.read(file, header, catalog);
      Map<Long, NodeTable> tables = new LinkedHashMap<>();
      for (CatalogEntry entry : catalog.nodeTables()) {
        for (StorageMetadata.NodeTableStorage storage : metadata.nodeTables()) {
          if (storage.tableId() == entry.oid().value()) {
            tables.put(entry.oid().value(), NodeTable.open(entry, storage, file));
            break;
          }
        }
      }
      MemoryGovernor governor = new MemoryGovernor(128L * 1024 * 1024, new MemoryMetrics());
      assertThrows(
          PendingWalArtifacts.PendingArtifactException.class,
          () -> IndexStore.open(catalog, metadata, tables, file, governor, scope));
    }
  }

  static ValueVector longVector(MemoryGovernor governor, MemoryScope scope, long value) {
    DataChunkState state = DataChunkState.create(1, governor, scope);
    ValueVector vector =
        ValueVector.allocate(VectorLayout.fixedWidth(8, false), 1, state, governor, scope);
    vector.setLong(0, value);
    vector.setBaseAndCount(0, 1);
    return vector;
  }

  static ValueVector stringVector(MemoryGovernor governor, MemoryScope scope, String value) {
    DataChunkState state = DataChunkState.create(1, governor, scope);
    ValueVector vector = ValueVector.allocate(VectorLayout.utf8(false), 1, state, governor, scope);
    vector.appendUtf8(0, value.getBytes(StandardCharsets.UTF_8));
    vector.setBaseAndCount(0, 1);
    return vector;
  }
}
