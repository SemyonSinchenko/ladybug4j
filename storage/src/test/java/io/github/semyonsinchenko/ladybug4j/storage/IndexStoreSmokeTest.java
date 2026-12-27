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
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexAccessMode;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexDescriptor;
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
        assertEquals(TestPageCaches.CACHE_LEASES, opened.file().outstandingLeases());

        try (IndexReadContext context = person.newIndexReadContext(governor)) {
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
        try (IndexReadContext context = person.newIndexReadContext(governor)) {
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
            IndexReadContext context = person.newIndexReadContext(governor)) {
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
        // An over-long probe key is a caller error, not corruption of the index bytes.
        byte[] oversized = new byte[IndexKeyCodec.MAX_ENCODED_KEY_BYTES];
        java.util.Arrays.fill(oversized, (byte) 'a');
        try (ValueVector key = utf8Vector(governor, scope, oversized);
            IndexReadContext context = person.newIndexReadContext(governor)) {
          long[] out = new long[4];
          assertThrows(
              IllegalArgumentException.class,
              () -> person.lookupSecondary("personFirstName", key, 0, out, out.length, context));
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
            IndexReadContext context = opened.store().newReadContext(governor);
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
          IndexReadContext context = opened.store().newReadContext(governor);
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
  void rebuiltIndexIsCachedOnlyByItsOwnStore(@TempDir Path tempDir) throws Exception {
    Path db = tempDir.resolve("index-db");
    Files.copy(IndexFixtures.database(), db);
    byte[] before = Files.readAllBytes(db);
    try (MemoryScope scope = MemoryScope.create("index-process-local", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(512L * 1024 * 1024, new MemoryMetrics());
      try (IndexFixtures.Opened first =
          IndexFixtures.openAt(db, governor, scope, IndexCapabilities.CLOSED)) {
        NodeTable person = first.table("Person");
        assertNotNull(person.storageIndex("personFirstName"));
        assertEquals(
            IndexAccessMode.REBUILT, person.indexDescriptor("personFirstName").effectiveMode());
      }
      // No static or on-disk cache: a fresh store over the same file starts unbuilt.
      try (IndexFixtures.Opened second =
          IndexFixtures.openAt(db, governor, scope, IndexCapabilities.CLOSED)) {
        IndexDescriptor fresh = second.table("Person").indexDescriptor("personFirstName");
        assertEquals(IndexAccessMode.REBUILT, fresh.plannedMode());
        assertEquals(IndexAccessMode.SCAN, fresh.effectiveMode());
      }
      assertEquals(0, governor.outstandingBytes());
    }
    try (var siblings = Files.list(tempDir)) {
      assertEquals(java.util.List.of(db), siblings.toList(), "rebuild wrote no durable artifact");
    }
    assertTrue(java.util.Arrays.equals(before, Files.readAllBytes(db)));
  }

  /** The native pending-artifact siblings: active WAL, frozen checkpoint WAL, and shadow file. */
  private static final String[] PENDING_ARTIFACT_SUFFIXES = {".wal", ".wal.checkpoint", ".shadow"};

  @Test
  void pendingArtifactCreatedAfterOpenIsRefusedAtTheNextSnapshot(@TempDir Path tempDir)
      throws Exception {
    for (String suffix : PENDING_ARTIFACT_SUFFIXES) {
      Path db = tempDir.resolve("index-db" + suffix.replace('.', '-'));
      Files.copy(IndexFixtures.database(), db);
      Path artifact = Path.of(db + suffix);
      try (MemoryScope scope = MemoryScope.create("index-late-artifact", ScopeRole.QUERY)) {
        MemoryGovernor governor = new MemoryGovernor(128L * 1024 * 1024, new MemoryMetrics());
        try (IndexFixtures.Opened opened =
            IndexFixtures.openAt(db, governor, scope, IndexCapabilities.OPEN)) {
          Files.writeString(artifact, "");
          NodeTable person = opened.table("Person");
          // The lazy load reads inside the store's snapshot and performs no file-system check.
          assertNotNull(person.storageIndex("_PK"), suffix);
          assertEquals(
              IndexAccessMode.NATIVE, person.indexDescriptor("_PK").effectiveMode(), suffix);
          // The next snapshot acquisition sees the artifact and refuses without touching it.
          assertThrows(
              PendingWalArtifacts.PendingArtifactException.class,
              () -> opened.file().acquireReadSnapshot(),
              suffix);
          assertEquals("", Files.readString(artifact), suffix);
          assertEquals(TestPageCaches.CACHE_LEASES, opened.file().outstandingLeases(), suffix);
        }
      }
    }
  }

  @Test
  void indexStoreRefusesEveryPendingArtifactClass(@TempDir Path tempDir) throws Exception {
    for (String suffix : PENDING_ARTIFACT_SUFFIXES) {
      Path db = tempDir.resolve("index-db" + suffix.replace('.', '-'));
      Files.copy(IndexFixtures.database(), db);
      Path artifact = Path.of(db + suffix);
      Files.writeString(artifact, "");
      assertThrows(PendingWalArtifacts.PendingArtifactException.class, () -> PageFile.open(db));
      Files.delete(artifact);
      assertStoreOpenRefused(db, artifact);
    }
  }

  /** Opens the file cleanly, then lets {@code artifact} appear before the store's snapshot. */
  private static void assertStoreOpenRefused(Path db, Path artifact) throws Exception {
    try (MemoryScope scope = MemoryScope.create("index-pending-wal", ScopeRole.QUERY);
        PageFile file = PageFile.open(db);
        BufferManager cache = TestPageCaches.open(file)) {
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
            tables.put(entry.oid().value(), NodeTable.open(entry, storage, cache));
            break;
          }
        }
      }
      MemoryGovernor governor = new MemoryGovernor(128L * 1024 * 1024, new MemoryMetrics());
      Files.writeString(artifact, "");
      assertThrows(
          PendingWalArtifacts.PendingArtifactException.class,
          () ->
              IndexStore.open(
                  file.acquireReadSnapshot(), catalog, metadata, tables, governor, scope));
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
    return utf8Vector(governor, scope, value.getBytes(StandardCharsets.UTF_8));
  }

  static ValueVector utf8Vector(MemoryGovernor governor, MemoryScope scope, byte[] utf8) {
    DataChunkState state = DataChunkState.create(1, governor, scope);
    ValueVector vector = ValueVector.allocate(VectorLayout.utf8(false), 1, state, governor, scope);
    vector.appendUtf8(0, utf8);
    vector.setBaseAndCount(0, 1);
    return vector;
  }
}
