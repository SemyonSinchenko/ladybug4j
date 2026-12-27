package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.Catalog;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexAccessMode;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexDescriptor;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class IndexMetadataReaderTest {

  @Test
  void unrecognizedStorageInfoSizesRemainInspectableOpaque() {
    Fixture fixture = fixture();
    List<StorageMetadata.IndexStorageInfo> indexes = new ArrayList<>(fixture.person().indexes());
    for (int i = 0; i < indexes.size(); i++) {
      StorageMetadata.IndexStorageInfo index = indexes.get(i);
      if (index.name().equals("_PK")) {
        indexes.set(
            i,
            new StorageMetadata.IndexStorageInfo(
                "_PK",
                "HASH",
                0,
                index.columnIds(),
                index.keyDataTypeCodes(),
                true,
                true,
                new byte[] {1, 2, 3, 4},
                "synthetic malformed hash"));
      }
    }
    IndexDescriptor descriptor =
        descriptor(IndexMetadataReader.read(fixture.catalog(), fixture.metadata(indexes)), "_PK");
    assertEquals("OPAQUE", descriptor.storageInfo().form());
    assertEquals(IndexAccessMode.SCAN, descriptor.plannedMode());
    assertFalse(descriptor.selectable());
    assertTrue(descriptor.unavailableReason().contains("storage info has 4 bytes"));

    FormatInspector.IndexReport report =
        FormatInspector.IndexReport.of(fixture.catalog(), fixture.metadata(indexes));
    FormatInspector.IndexReport.IndexScan opaque = null;
    for (FormatInspector.IndexReport.IndexScan scan : report.indexes()) {
      if (scan.tableName().equals("Person") && scan.indexName().equals("_PK")) {
        opaque = scan;
      }
    }
    assertTrue(opaque != null);
    assertEquals("OPAQUE", opaque.storageForm());
    assertEquals(4, opaque.storageInfoBytes());
    assertTrue(opaque.storageEntries().isEmpty(), "opaque bytes are described, not decoded");
    assertEquals(0, opaque.treeSize());
    assertEquals("SCAN", opaque.capability());
    assertTrue(opaque.unsupportedReason().contains("storage info has 4 bytes"));
  }

  @Test
  void legacyArtEntryListStorageInfoIsRejectedAsOpaque() {
    Fixture fixture = fixture();
    List<StorageMetadata.IndexStorageInfo> indexes = new ArrayList<>(fixture.person().indexes());
    boolean replaced = false;
    for (int i = 0; i < indexes.size(); i++) {
      StorageMetadata.IndexStorageInfo index = indexes.get(i);
      if (index.name().equals("personFirstName")) {
        // A variable-length entry list (count, then encoded key/offset pairs) is not the
        // established 16-byte tree form and must never be decoded as one.
        byte[] entryList = new byte[40];
        entryList[0] = 2;
        indexes.set(
            i,
            new StorageMetadata.IndexStorageInfo(
                index.name(),
                "ART",
                0,
                index.columnIds(),
                index.keyDataTypeCodes(),
                false,
                index.builtin(),
                entryList,
                "synthetic legacy ART entry list"));
        replaced = true;
      }
    }
    assertTrue(replaced);
    IndexDescriptor descriptor =
        descriptor(
            IndexMetadataReader.read(fixture.catalog(), fixture.metadata(indexes)),
            "personFirstName");
    assertEquals("OPAQUE", descriptor.storageInfo().form());
    assertEquals(IndexAccessMode.SCAN, descriptor.plannedMode());
    assertFalse(descriptor.selectable());
    assertFalse(descriptor.supportsRange());
    assertTrue(
        descriptor
            .unavailableReason()
            .equals("legacy ART entry-list storage info (40 bytes, not 16) is unsupported"),
        descriptor.unavailableReason());
  }

  @Test
  void duplicateDeclarationNamesFail() {
    Fixture fixture = fixture();
    List<StorageMetadata.IndexStorageInfo> indexes = new ArrayList<>(fixture.person().indexes());
    for (int i = 0; i < indexes.size(); i++) {
      StorageMetadata.IndexStorageInfo index = indexes.get(i);
      if (index.name().equals("personFirstName")) {
        indexes.set(
            i,
            new StorageMetadata.IndexStorageInfo(
                "_PK",
                index.indexType(),
                0,
                index.columnIds(),
                index.keyDataTypeCodes(),
                index.primary(),
                index.builtin(),
                index.opaqueStorageBuffer(),
                "synthetic duplicate"));
      }
    }
    FormatException failure =
        assertThrows(
            FormatException.class,
            () -> IndexMetadataReader.read(fixture.catalog(), fixture.metadata(indexes)));
    assertTrue(failure.getMessage().contains("twice"), failure.getMessage());
  }

  @Test
  void catalogUserGroupNameMismatchFails() {
    Fixture fixture = fixture();
    List<StorageMetadata.IndexStorageInfo> indexes = new ArrayList<>(fixture.person().indexes());
    for (int i = 0; i < indexes.size(); i++) {
      StorageMetadata.IndexStorageInfo index = indexes.get(i);
      if (index.name().equals("personFirstName")) {
        indexes.set(
            i,
            new StorageMetadata.IndexStorageInfo(
                "differentName",
                index.indexType(),
                0,
                index.columnIds(),
                index.keyDataTypeCodes(),
                index.primary(),
                index.builtin(),
                index.opaqueStorageBuffer(),
                "synthetic rename"));
      }
    }
    FormatException failure =
        assertThrows(
            FormatException.class,
            () -> IndexMetadataReader.read(fixture.catalog(), fixture.metadata(indexes)));
    assertTrue(failure.getMessage().contains("user name differs"), failure.getMessage());
    assertTrue(failure.getMessage().contains("catalog offset"), failure.getMessage());
    assertTrue(failure.getMessage().contains("synthetic rename"), failure.getMessage());
  }

  @Test
  void keyTypeMustMatchTheIndexedColumnPhysicalType() {
    Fixture fixture = fixture();
    List<StorageMetadata.IndexStorageInfo> indexes = new ArrayList<>(fixture.person().indexes());
    for (int i = 0; i < indexes.size(); i++) {
      StorageMetadata.IndexStorageInfo index = indexes.get(i);
      if (index.name().equals("_PK")) {
        indexes.set(
            i,
            new StorageMetadata.IndexStorageInfo(
                "_PK",
                "HASH",
                0,
                index.columnIds(),
                List.of(3),
                true,
                true,
                index.opaqueStorageBuffer(),
                "synthetic wrong width"));
      }
    }
    FormatException failure =
        assertThrows(
            FormatException.class,
            () -> IndexMetadataReader.read(fixture.catalog(), fixture.metadata(indexes)));
    assertTrue(failure.getMessage().contains("key type"), failure.getMessage());
  }

  @Test
  void indexStorageRecordMustBelongToItsContainingTable() {
    Fixture fixture = fixture();
    List<StorageMetadata.IndexStorageInfo> indexes = new ArrayList<>(fixture.person().indexes());
    for (int i = 0; i < indexes.size(); i++) {
      StorageMetadata.IndexStorageInfo index = indexes.get(i);
      if (index.name().equals("personFirstName")) {
        indexes.set(
            i,
            new StorageMetadata.IndexStorageInfo(
                index.name(),
                index.indexType(),
                1,
                index.columnIds(),
                index.keyDataTypeCodes(),
                index.primary(),
                index.builtin(),
                index.opaqueStorageBuffer(),
                "synthetic wrong table"));
      }
    }
    FormatException failure =
        assertThrows(
            FormatException.class,
            () -> IndexMetadataReader.read(fixture.catalog(), fixture.metadata(indexes)));
    assertTrue(failure.getMessage().contains("inside the storage record"), failure.getMessage());
  }

  @Test
  void everyNonPrimaryDeclarationMustHaveACatalogEntry() {
    Fixture fixture = fixture();
    List<StorageMetadata.IndexStorageInfo> indexes = new ArrayList<>(fixture.person().indexes());
    indexes.add(
        new StorageMetadata.IndexStorageInfo(
            "extra",
            "ART",
            0,
            List.of(0),
            List.of(2),
            false,
            true,
            new byte[16],
            "synthetic extra index"));
    FormatException failure =
        assertThrows(
            FormatException.class,
            () -> IndexMetadataReader.read(fixture.catalog(), fixture.metadata(indexes)));
    assertTrue(
        failure.getMessage().contains("has no catalog index declaration"), failure.getMessage());
  }

  @Test
  void nonIntegerHashFallbackReasonNamesTheNativeMatrix() {
    Fixture fixture = fixture();
    List<StorageMetadata.IndexStorageInfo> indexes = new ArrayList<>(fixture.person().indexes());
    int birthdayColumn = -1;
    for (StorageMetadata.IndexStorageInfo index : indexes) {
      if (index.name().equals("personBirthday")) {
        birthdayColumn = index.columnIds().get(0);
      }
    }
    assertTrue(birthdayColumn >= 0);
    for (int i = 0; i < indexes.size(); i++) {
      StorageMetadata.IndexStorageInfo index = indexes.get(i);
      if (index.name().equals("_PK")) {
        indexes.set(
            i,
            new StorageMetadata.IndexStorageInfo(
                "_PK",
                "HASH",
                0,
                List.of(birthdayColumn),
                List.of(3),
                true,
                true,
                index.opaqueStorageBuffer(),
                "synthetic date hash"));
      }
    }
    IndexDescriptor descriptor =
        descriptor(IndexMetadataReader.read(fixture.catalog(), fixture.metadata(indexes)), "_PK");
    assertEquals("DATE", descriptor.keyType());
    assertEquals(IndexAccessMode.REBUILT, descriptor.plannedMode());
    assertTrue(
        descriptor.accessPath().reason().contains("INT64"), descriptor.accessPath().reason());
    assertFalse(descriptor.accessPath().reason().contains("STRING"));
  }

  @Test
  void catalogTypeMismatchFailsBeforeIndexContentIsRead() {
    Fixture fixture = fixture();
    List<StorageMetadata.IndexStorageInfo> indexes = new ArrayList<>(fixture.person().indexes());
    for (int i = 0; i < indexes.size(); i++) {
      StorageMetadata.IndexStorageInfo index = indexes.get(i);
      if (index.name().equals("personFirstName")) {
        indexes.set(
            i,
            new StorageMetadata.IndexStorageInfo(
                index.name(),
                "HASH",
                0,
                index.columnIds(),
                index.keyDataTypeCodes(),
                false,
                true,
                index.opaqueStorageBuffer(),
                "synthetic catalog type mismatch"));
      }
    }
    FormatException failure =
        assertThrows(
            FormatException.class,
            () -> IndexMetadataReader.read(fixture.catalog(), fixture.metadata(indexes)));
    assertTrue(failure.getMessage().contains("matches 0"), failure.getMessage());
    assertTrue(failure.getMessage().contains("catalog offset"), failure.getMessage());
    assertTrue(
        failure.getMessage().contains("synthetic catalog type mismatch"), failure.getMessage());
  }

  @Test
  void everyTableMustDeclareItsPrimaryIndex() {
    Fixture fixture = fixture();
    List<StorageMetadata.IndexStorageInfo> indexes = new ArrayList<>();
    for (StorageMetadata.IndexStorageInfo index : fixture.person().indexes()) {
      if (!index.primary()) {
        indexes.add(index);
      }
    }
    FormatException failure =
        assertThrows(
            FormatException.class,
            () -> IndexMetadataReader.read(fixture.catalog(), fixture.metadata(indexes)));
    assertTrue(failure.getMessage().contains("no primary index"), failure.getMessage());
  }

  private static IndexDescriptor descriptor(List<IndexDescriptor> descriptors, String name) {
    for (IndexDescriptor descriptor : descriptors) {
      if (descriptor.info().name().equals(name)) {
        return descriptor;
      }
    }
    throw new AssertionError("missing " + name);
  }

  private static Fixture fixture() {
    MemoryScope scope = MemoryScope.create("index-metadata", ScopeRole.QUERY);
    MemoryGovernor governor = new MemoryGovernor(128L * 1024 * 1024, new MemoryMetrics());
    IndexFixtures.Opened opened =
        IndexFixtures.open("index-db", governor, scope, IndexCapabilities.OPEN);
    // The fixture's catalog/metadata snapshots are immutable and outlive the file handle.
    opened.close();
    scope.close();
    StorageMetadata.NodeTableStorage person = null;
    for (StorageMetadata.NodeTableStorage table : opened.metadata().nodeTables()) {
      if (table.tableId() == 0) {
        person = table;
      }
    }
    return new Fixture(opened.catalog(), opened.metadata(), person);
  }

  private record Fixture(
      Catalog catalog, StorageMetadata base, StorageMetadata.NodeTableStorage person) {
    StorageMetadata metadata(List<StorageMetadata.IndexStorageInfo> replacedIndexes) {
      List<StorageMetadata.NodeTableStorage> tables = new ArrayList<>(base.nodeTables());
      for (int i = 0; i < tables.size(); i++) {
        if (tables.get(i).tableId() == person.tableId()) {
          tables.set(
              i,
              new StorageMetadata.NodeTableStorage(
                  person.tableId(),
                  person.nodeGroups(),
                  person.stats(),
                  replacedIndexes,
                  "synthetic metadata reader table"));
        }
      }
      return new StorageMetadata(
          tables,
          base.relGroups(),
          base.pageManagerFreeRanges(),
          base.pageManagerOffset(),
          base.consumedBytes());
    }
  }
}
