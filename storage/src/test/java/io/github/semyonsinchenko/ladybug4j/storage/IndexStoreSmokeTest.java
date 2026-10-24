package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

        try (IndexReadContext context = person.newIndexReadContext()) {
          try (ValueVector key = longVector(governor, scope, 42)) {
            assertEquals(41, person.lookupPrimaryKey(key, 0, context));
            assertEquals(IndexAccessMode.NATIVE, person.indexDescriptor("_PK").effectiveMode());
          }

          try (ValueVector key = stringVector(governor, scope, "Alice")) {
            long[] out = new long[128];
            int count = person.lookupSecondary("personFirstName", key, 0, out, out.length, context);
            assertEquals(49, count);
            assertEquals(7, out[0]);
            assertFalse(context.truncated());
            assertEquals(
                IndexAccessMode.NATIVE, person.indexDescriptor("personFirstName").effectiveMode());

            long[] capped = new long[8];
            assertEquals(8, person.lookupSecondary("personFirstName", key, 0, capped, 8, context));
            assertTrue(context.truncated(), "a capped equality lookup reports its cut-off");
            assertEquals(49, person.lookupSecondary("personFirstName", key, 0, out, 49, context));
            assertFalse(context.truncated(), "a cap equal to the match count is not truncated");
          }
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
        try (IndexReadContext context = person.newIndexReadContext()) {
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
                          StorageIndex.Visibility.all(),
                          context));
          assertEquals("LBJ-storage-index", failure.diagnosticId());
          assertEquals(0, context.metrics().snapshot().pagesRead());
          UnsupportedFeatureException storeFailure =
              assertThrows(
                  UnsupportedFeatureException.class,
                  () ->
                      person.scanSecondaryRange(
                          "_PK", null, -1, true, null, -1, true, new long[1], 1, context));
          assertEquals("LBJ-storage-index", storeFailure.diagnosticId());
          assertEquals(0, context.metrics().snapshot().pagesRead());
        }
      }
    }
  }

  @Test
  void callerArgumentErrorsDoNotPoisonTheLoadedIndex() {
    try (MemoryScope scope = MemoryScope.create("index-argument-errors", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(512L * 1024 * 1024, new MemoryMetrics());
      try (IndexFixtures.Opened opened = IndexFixtures.open("index-db", governor, scope)) {
        NodeTable person = opened.table("Person");
        try (ValueVector key = stringVector(governor, scope, "Alice");
            IndexReadContext context = person.newIndexReadContext()) {
          long[] out = new long[4];
          long[] warm = new long[8];
          assertEquals(
              8, person.lookupSecondary("personFirstName", key, 0, warm, warm.length, context));
          assertThrows(
              IllegalArgumentException.class,
              () ->
                  person.lookupSecondary("personFirstName", key, 0, out, out.length + 1, context));
          assertThrows(
              IllegalArgumentException.class,
              () ->
                  person.scanSecondaryRange(
                      "personFirstName",
                      key,
                      0,
                      true,
                      null,
                      -1,
                      true,
                      out,
                      out.length + 1,
                      context));
          assertThrows(
              IllegalArgumentException.class,
              () -> person.lookupSecondary("noSuchIndex", key, 0, out, out.length, context));
        }
        assertEquals(
            IndexAccessMode.NATIVE, person.indexDescriptor("personFirstName").effectiveMode());
      }
    }
  }

  @Test
  void indexReadsRebuildsAndFailuresLeaveTheDatabaseFileUnchanged() {
    try (MemoryScope scope = MemoryScope.create("index-read-only", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(512L * 1024 * 1024, new MemoryMetrics());
      for (IndexCapabilities capabilities :
          java.util.List.of(IndexCapabilities.OPEN, IndexCapabilities.CLOSED)) {
        try (IndexFixtures.Opened opened =
                IndexFixtures.open("index-db", governor, scope, capabilities);
            IndexReadContext context = opened.store().newReadContext();
            ValueVector pk = longVector(governor, scope, 42);
            ValueVector name = stringVector(governor, scope, "Alice")) {
          for (NodeTable table : opened.tables().values()) {
            for (IndexDescriptor descriptor : table.indexDescriptors()) {
              table.storageIndex(descriptor.info().name());
            }
          }
          NodeTable person = opened.table("Person");
          assertEquals(41, person.lookupPrimaryKey(pk, 0, context));
          long[] out = new long[64];
          assertEquals(49, person.lookupSecondary("personFirstName", name, 0, out, 64, context));
          person.scanSecondaryRange(
              "personFirstName", null, -1, true, null, -1, true, out, 64, context);
          assertThrows(
              UnsupportedFeatureException.class,
              () ->
                  person.scanSecondaryRange(
                      "_PK", null, -1, true, null, -1, true, out, 1, context));
        }
      }
      try (IndexFixtures.Opened opened =
              IndexFixtures.openNegative("hash-invalid-validity-mask", governor, scope);
          IndexReadContext context = opened.store().newReadContext();
          ValueVector key = longVector(governor, scope, 89)) {
        assertThrows(
            RuntimeException.class, () -> opened.table("Person").lookupPrimaryKey(key, 0, context));
      }
    }
    assertEquals(IndexFixtures.databaseSha256(), IndexFixtures.sha256(IndexFixtures.database()));
    Map<String, Object> files = IndexFixtures.asMap(IndexFixtures.manifest().get("files"));
    Map<String, Object> negative =
        IndexFixtures.asMap(files.get("negatives/hash-invalid-validity-mask"));
    assertEquals(
        negative.get("sha256"),
        IndexFixtures.sha256(IndexFixtures.negative("hash-invalid-validity-mask")));
  }

  @Test
  void walCreatedAfterOpenBlocksTheLazyLoad(@TempDir Path tempDir) throws Exception {
    Path db = tempDir.resolve("index-db");
    Files.copy(IndexFixtures.database(), db);
    try (MemoryScope scope = MemoryScope.create("index-late-wal", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(128L * 1024 * 1024, new MemoryMetrics());
      try (IndexFixtures.Opened opened =
          IndexFixtures.openAt(db, governor, scope, IndexCapabilities.OPEN)) {
        Files.writeString(Path.of(db + ".wal"), "");
        NodeTable person = opened.table("Person");
        assertThrows(
            PendingWalArtifacts.PendingArtifactException.class, () -> person.storageIndex("_PK"));
        assertEquals(IndexAccessMode.SCAN, person.indexDescriptor("_PK").effectiveMode());
        assertEquals(0, opened.file().outstandingLeases());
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

  static ValueVector intVector(MemoryGovernor governor, MemoryScope scope, int value) {
    DataChunkState state = DataChunkState.create(1, governor, scope);
    ValueVector vector =
        ValueVector.allocate(VectorLayout.fixedWidth(4, false), 1, state, governor, scope);
    vector.setInt(0, value);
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
