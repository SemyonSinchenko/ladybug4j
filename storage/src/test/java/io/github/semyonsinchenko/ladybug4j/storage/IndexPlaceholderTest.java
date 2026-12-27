package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.Catalog;
import io.github.semyonsinchenko.ladybug4j.catalog.internal.CatalogDdl;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.IndexConstraintType;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.IndexDefinitionType;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexAccessMode;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexDescriptor;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexInfo;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexStorageInfo;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class IndexPlaceholderTest {

  @Test
  void indexCreateAndDropFailThroughTheCatalogDdlPlaceholder() {
    byte[] before = IndexFixtures.readBytes(IndexFixtures.database());
    try (MemoryScope scope = MemoryScope.create("index-ddl", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(128L * 1024 * 1024, new MemoryMetrics());
      try (IndexFixtures.Opened opened =
          IndexFixtures.open("index-db", governor, scope, IndexCapabilities.OPEN)) {
        String declared = opened.table("Person").indexDescriptor("personFirstName").info().name();
        UnsupportedFeatureException create =
            assertThrows(
                UnsupportedFeatureException.class, () -> CatalogDdl.rejectCreate(declared));
        assertEquals("LBJ-catalog-ddl", create.diagnosticId());
        UnsupportedFeatureException drop =
            assertThrows(UnsupportedFeatureException.class, () -> CatalogDdl.rejectDrop(declared));
        assertEquals("LBJ-catalog-ddl", drop.diagnosticId());
        assertEquals(
            IndexAccessMode.SCAN,
            opened.table("Person").indexDescriptor("personFirstName").effectiveMode(),
            "DDL rejection loads no index content");
      }
    }
    assertTrue(
        java.util.Arrays.equals(before, IndexFixtures.readBytes(IndexFixtures.database())),
        "index DDL rejection leaves the database file unchanged");
  }

  @Test
  void mutationCheckpointAndFinalizeHooksFailBeforeStateAllocation() {
    try (MemoryScope scope = MemoryScope.create("index-placeholders", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(128L * 1024 * 1024, new MemoryMetrics());
      try (IndexFixtures.Opened opened =
          IndexFixtures.open("index-db", governor, scope, IndexCapabilities.OPEN)) {
        StorageIndex index = opened.table("Person").storageIndex("_PK");
        assertUnsupported(() -> index.initInsertState(StorageIndex.Visibility.all()));
        assertUnsupported(() -> index.insert(null, List.of(), null));
        assertUnsupported(() -> index.initDeleteState(StorageIndex.Visibility.all()));
        assertUnsupported(() -> index.delete(null, null));
        assertUnsupported(() -> index.initUpdateState(0, StorageIndex.Visibility.all()));
        assertUnsupported(() -> index.update(null, null, null));
        assertUnsupported(index::checkpoint);
        assertUnsupported(index::checkpointInMemory);
        assertUnsupported(index::rollbackCheckpoint);
        assertUnsupported(index::finalizeIndex);
      }
    }
  }

  @Test
  void stringPrimaryHashIsDisclosedAsRebuiltWithoutReadingNativeSlots() {
    try (MemoryScope scope = MemoryScope.create("index-string-hash", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(128L * 1024 * 1024, new MemoryMetrics());
      try (IndexFixtures.Opened opened =
          IndexFixtures.open("index-db", governor, scope, IndexCapabilities.OPEN)) {
        NodeTable stringPk = opened.table("StringPk");
        IndexDescriptor descriptor = stringPk.indexDescriptor("_PK");
        assertEquals(IndexAccessMode.REBUILT, descriptor.plannedMode());
        assertEquals("HASH", descriptor.storageInfo().form());
        StorageIndex index = stringPk.storageIndex("_PK");
        assertEquals(IndexAccessMode.REBUILT, index.metrics().mode());
        assertEquals(0, index.metrics().pagesRead());
      }
    }
  }

  @Test
  void opaqueAndCompositeDeclarationsAreInspectableButNotSelectable() {
    try (MemoryScope scope = MemoryScope.create("index-opaque", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(128L * 1024 * 1024, new MemoryMetrics());
      try (IndexFixtures.Opened opened =
          IndexFixtures.open("index-db", governor, scope, IndexCapabilities.OPEN)) {
        Catalog catalog = opened.catalog();
        StorageMetadata base = opened.metadata();
        List<StorageMetadata.NodeTableStorage> tables = new ArrayList<>(base.nodeTables());
        int personIndex = 0;
        for (int i = 0; i < tables.size(); i++) {
          if (tables.get(i).tableId() == 0) {
            personIndex = i;
          }
        }
        StorageMetadata.NodeTableStorage person = tables.get(personIndex);

        List<StorageMetadata.IndexStorageInfo> opaqueIndexes = new ArrayList<>();
        for (StorageMetadata.IndexStorageInfo index : person.indexes()) {
          if (index.name().equals("_PK")) {
            opaqueIndexes.add(
                new StorageMetadata.IndexStorageInfo(
                    "_PK",
                    "MYSTERY",
                    0,
                    List.of(0),
                    List.of(2),
                    true,
                    true,
                    new byte[] {1, 2, 3, 4},
                    "synthetic opaque index"));
          } else {
            opaqueIndexes.add(index);
          }
        }
        StorageMetadata.NodeTableStorage opaqueTable =
            new StorageMetadata.NodeTableStorage(
                person.tableId(),
                person.nodeGroups(),
                person.stats(),
                opaqueIndexes,
                "synthetic opaque table");
        tables.set(personIndex, opaqueTable);
        StorageMetadata opaqueMetadata =
            new StorageMetadata(
                tables,
                base.relGroups(),
                base.pageManagerFreeRanges(),
                base.pageManagerOffset(),
                base.consumedBytes());
        IndexDescriptor opaque =
            descriptor(IndexMetadataReader.read(catalog, opaqueMetadata), "_PK");
        assertEquals("OPAQUE", opaque.storageInfo().form());
        assertEquals(IndexAccessMode.SCAN, opaque.plannedMode());
        assertFalse(opaque.selectable());
        assertTrue(opaque.placeholder());
        assertTrue(opaque.unavailableReason().contains("MYSTERY"));

        List<StorageMetadata.IndexStorageInfo> compositeIndexes = new ArrayList<>();
        for (StorageMetadata.IndexStorageInfo index : person.indexes()) {
          if (index.name().equals("_PK")) {
            compositeIndexes.add(
                new StorageMetadata.IndexStorageInfo(
                    "_PK",
                    "HASH",
                    0,
                    List.of(0, 1),
                    List.of(2, 20),
                    true,
                    true,
                    index.opaqueStorageBuffer(),
                    "synthetic composite index"));
          } else {
            compositeIndexes.add(index);
          }
        }
        StorageMetadata.NodeTableStorage compositeTable =
            new StorageMetadata.NodeTableStorage(
                person.tableId(),
                person.nodeGroups(),
                person.stats(),
                compositeIndexes,
                "synthetic composite table");
        tables.set(personIndex, compositeTable);
        StorageMetadata compositeMetadata =
            new StorageMetadata(
                tables,
                base.relGroups(),
                base.pageManagerFreeRanges(),
                base.pageManagerOffset(),
                base.consumedBytes());
        IndexDescriptor composite =
            descriptor(IndexMetadataReader.read(catalog, compositeMetadata), "_PK");
        assertEquals("HASH", composite.storageInfo().form());
        assertEquals(IndexAccessMode.SCAN, composite.plannedMode());
        assertFalse(composite.selectable());
        assertTrue(composite.placeholder());
        assertFalse(composite.supportsEquality());
      }
    }
  }

  @Test
  void extensionIndexesAreInspectableButNotSelectable() {
    try (MemoryScope scope = MemoryScope.create("index-extension", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(128L * 1024 * 1024, new MemoryMetrics());
      try (IndexFixtures.Opened opened =
          IndexFixtures.open("index-db", governor, scope, IndexCapabilities.OPEN)) {
        Catalog catalog = opened.catalog();
        StorageMetadata base = opened.metadata();
        List<StorageMetadata.NodeTableStorage> tables = new ArrayList<>(base.nodeTables());
        int personIndex = 0;
        for (int i = 0; i < tables.size(); i++) {
          if (tables.get(i).tableId() == 0) {
            personIndex = i;
          }
        }
        StorageMetadata.NodeTableStorage person = tables.get(personIndex);
        List<StorageMetadata.IndexStorageInfo> indexes = new ArrayList<>();
        for (StorageMetadata.IndexStorageInfo index : person.indexes()) {
          if (index.name().equals("personFirstName")) {
            indexes.add(
                new StorageMetadata.IndexStorageInfo(
                    index.name(),
                    index.indexType(),
                    index.tableId(),
                    index.columnIds(),
                    index.keyDataTypeCodes(),
                    index.primary(),
                    false,
                    index.opaqueStorageBuffer(),
                    "synthetic extension index"));
          } else {
            indexes.add(index);
          }
        }
        tables.set(
            personIndex,
            new StorageMetadata.NodeTableStorage(
                person.tableId(),
                person.nodeGroups(),
                person.stats(),
                indexes,
                "synthetic extension table"));
        StorageMetadata metadata =
            new StorageMetadata(
                tables,
                base.relGroups(),
                base.pageManagerFreeRanges(),
                base.pageManagerOffset(),
                base.consumedBytes());
        IndexDescriptor descriptor =
            descriptor(IndexMetadataReader.read(catalog, metadata), "personFirstName");
        assertEquals(IndexDefinitionType.EXTENSION, descriptor.definitionType());
        assertEquals(IndexAccessMode.SCAN, descriptor.plannedMode());
        assertFalse(descriptor.selectable());
        assertTrue(descriptor.placeholder());
        assertFalse(descriptor.supportsEquality());
        assertFalse(descriptor.supportsRange());
        assertTrue(descriptor.unavailableReason().contains("extension"));
      }
    }
  }

  @Test
  void placeholderLookupsFailWithTheStableUnsupportedDiagnostic() {
    IndexDescriptor placeholder =
        new IndexDescriptor(
            new IndexInfo("composite", "ART", 0, List.of(0, 1), List.of(2, 20), false, true),
            "Synthetic",
            IndexConstraintType.SECONDARY_NON_UNIQUE,
            IndexDefinitionType.BUILTIN,
            "COMPOSITE",
            -1,
            false,
            false,
            false,
            false,
            new IndexStorageInfo.Art(0, 0, 0),
            List.of(),
            IndexAccessMode.SCAN,
            IndexAccessMode.SCAN,
            false,
            true,
            false,
            0,
            "composite indexes are placeholders",
            new IndexDescriptor.IndexAccessPath(
                IndexAccessMode.SCAN, "composite", "composite indexes are placeholders", 0));
    IndexSlot slot = new IndexSlot(null, placeholder, null, IndexStore.DEFAULT_LOAD_WAIT);
    UnsupportedFeatureException failure =
        assertThrows(UnsupportedFeatureException.class, () -> slot.lookupIndex(null));
    assertEquals("LBJ-storage-index", failure.diagnosticId());
    assertTrue(failure.getMessage().contains("composite indexes are placeholders"));
  }

  private static IndexDescriptor descriptor(List<IndexDescriptor> descriptors, String name) {
    for (IndexDescriptor descriptor : descriptors) {
      if (descriptor.info().name().equals(name)) {
        return descriptor;
      }
    }
    throw new AssertionError("missing descriptor " + name);
  }

  private static void assertUnsupported(Runnable call) {
    UnsupportedFeatureException failure =
        assertThrows(UnsupportedFeatureException.class, call::run);
    assertEquals("LBJ-storage-index", failure.diagnosticId());
  }
}
