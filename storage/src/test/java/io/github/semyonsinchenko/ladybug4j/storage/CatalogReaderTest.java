package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.Catalog;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSet;
import io.github.semyonsinchenko.ladybug4j.catalog.internal.CatalogEntryTags;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The catalog section decoder over the committed native fixtures: set framing, tag dispatch,
 * validation, and snapshot publication (tasks 1.2, 2.1-2.7, 4.1, 4.2).
 */
class CatalogReaderTest {

  @Test
  void thePersonFixtureDecodesAllTenSetsInNativeOrder(@TempDir Path tempDir) {
    Path db = CatalogFixtures.write(CatalogFixtures.database("fixture-db"), "person.bin", tempDir);
    try (PageFile file = PageFile.open(db)) {
      DatabaseHeader header = readHeader(file);
      Catalog catalog = CatalogReader.read(file, header);
      assertEquals(Catalog.SET_ORDER, catalog.sets().stream().map(CatalogSet::name).toList());
      assertEquals(1, catalog.tables().entryCount());
      assertEquals(0, catalog.sequences().entryCount());
      assertEquals(0, catalog.functions().entryCount());
      assertEquals(1, catalog.types().entryCount());
      assertEquals(0, catalog.indexes().entryCount());
      assertEquals(0, catalog.macros().entryCount());
      assertEquals(0, catalog.internalTables().entryCount());
      assertEquals(0, catalog.internalSequences().entryCount());
      assertEquals(0, catalog.internalFunctions().entryCount());
      assertEquals(1, catalog.graphs().entryCount());
      assertEquals(0, file.outstandingLeases());
      assertTrue(file.drainLeakReports().isEmpty());
    }
  }

  @Test
  void personTableEntriesCarryTheirFixtureEstablishedFacts(@TempDir Path tempDir) {
    Path db = CatalogFixtures.write(CatalogFixtures.database("fixture-db"), "person.bin", tempDir);
    try (PageFile file = PageFile.open(db)) {
      Catalog catalog = CatalogReader.read(file, readHeader(file));
      CatalogEntry person = catalog.tableByName("PERSON");
      assertNotNull(person);
      assertEquals(CatalogEntryTags.NODE_TABLE, person.nativeTag());
      assertEquals("0", person.oidString());
      CatalogEntry.NodeTablePayload payload = (CatalogEntry.NodeTablePayload) person.payload();
      assertEquals("name", payload.primaryKeyName());
      assertEquals(2, payload.properties().nextColumnId());
      assertEquals(2, payload.properties().nextPropertyId());
      assertEquals(
          "[name STRING(STRING), age INT64(INT64)]", payload.properties().definitions().toString());
      assertEquals(0, payload.properties().columnIdOf(0));
      assertEquals(1, payload.properties().columnIdOf(1));
      // Plain CREATE writes a LITERAL NULL default for every property.
      for (CatalogEntry.PropertyDefinition definition : payload.properties().definitions()) {
        assertEquals(70, definition.defaultExpression().expressionType());
        assertTrue(
            definition.defaultExpression().payload()
                    instanceof
                    io.github.semyonsinchenko.ladybug4j.catalog.ParsedExpression.Payload.Literal
                        literal
                && literal.value().isPlainNull());
      }
      CatalogEntry json = catalog.types().entryByName("json");
      assertNotNull(json);
      CatalogEntry.TypePayload typePayload = (CatalogEntry.TypePayload) json.payload();
      assertEquals("JSON(JSON)", typePayload.type().toString());
      CatalogEntry graph = catalog.graphs().entryByName("Person");
      assertNotNull(graph);
      assertTrue(((CatalogEntry.GraphPayload) graph.payload()).isAnyGraph() == false);
    }
  }

  @Test
  void theMultiFixtureDecodesRelGroupEntriesAndTheInternalBoundary(@TempDir Path tempDir) {
    Path db =
        CatalogFixtures.write(CatalogFixtures.database("fixture-db-multi"), "multi.bin", tempDir);
    try (PageFile file = PageFile.open(db)) {
      Catalog catalog = CatalogReader.read(file, readHeader(file));
      assertEquals(2, catalog.tables().entryCount());
      CatalogEntry knows = catalog.tableByName("knows");
      assertEquals(CatalogEntryTags.REL_GROUP, knows.nativeTag());
      assertEquals("2", knows.oidString());
      CatalogEntry.RelGroupPayload payload = (CatalogEntry.RelGroupPayload) knows.payload();
      assertEquals("BOTH", payload.storageDirectionName());
      assertEquals(1, payload.relTableInfos().size());
      CatalogEntry.RelTableInfo info = payload.relTableInfos().get(0);
      assertEquals(0, info.srcTableId());
      assertEquals(0, info.dstTableId());
      assertEquals(1, info.relTableOid());
      // The internal sets sit exactly at the 2^63 boundary.
      assertTrue(catalog.internalTables().isInternal());
      assertEquals(
          Long.toUnsignedString(CatalogSet.INTERNAL_SET_START_OID),
          Long.toUnsignedString(catalog.internalTables().nextOid()));
    }
  }

  @Test
  void theSynthesizedCatalogDecodesSetBySetWithExactConsumption(@TempDir Path tempDir) {
    Path db =
        CatalogFixtures.write(
            SyntheticCatalog.databaseWithOneNodeEntry(), "synthetic.bin", tempDir);
    try (PageFile file = PageFile.open(db)) {
      DatabaseHeader header = readHeader(file);
      Catalog catalog = CatalogReader.read(file, header);
      assertEquals(Catalog.SET_ORDER, catalog.sets().stream().map(CatalogSet::name).toList());
      assertEquals(1, catalog.tables().entryCount());
      for (int i = 1; i < catalog.sets().size(); i++) {
        assertEquals(0, catalog.sets().get(i).entryCount(), catalog.sets().get(i).name());
      }
      CatalogEntry entry = catalog.tableByName("thing");
      assertNotNull(entry);
      CatalogEntry.NodeTablePayload payload = (CatalogEntry.NodeTablePayload) entry.payload();
      assertEquals("id", payload.primaryKeyName());
      assertEquals(1, payload.properties().definitions().size());
      assertEquals(0, file.outstandingLeases());
    }
  }

  @Test
  void repeatedDecodesOfTheSameBytesProduceEqualSnapshots(@TempDir Path tempDir) {
    Path db = CatalogFixtures.write(CatalogFixtures.database("fixture-db"), "person.bin", tempDir);
    try (PageFile file = PageFile.open(db)) {
      DatabaseHeader header = readHeader(file);
      assertEquals(CatalogReader.read(file, header), CatalogReader.read(file, header));
    }
  }

  @Test
  void unknownNeverSerializableAndDummyTagsFailWithTheirOffsets(@TempDir Path tempDir) {
    Path db = CatalogFixtures.write(CatalogFixtures.database("fixture-db"), "person.bin", tempDir);
    byte[] original = CatalogFixtures.database("fixture-db");
    // Page 17 offset 16 is the first entry's tag byte (validated by the happy path above).
    int firstEntryOffset = 17 * NativeFormat.PAGE_SIZE + 16;
    assertEquals(0, original[firstEntryOffset]);
    assertTagRejected(db, tempDir, firstEntryOffset, 99, "unknown catalog entry tag 99");
    assertTagRejected(db, tempDir, firstEntryOffset, 21, "never serialized by version 49");
    assertTagRejected(db, tempDir, firstEntryOffset, 4, "never serialized by version 49");
    assertTagRejected(db, tempDir, firstEntryOffset, 100, "unreachable on disk");
  }

  private static void assertTagRejected(
      Path db, Path tempDir, int offset, int tag, String expectedMessagePart) {
    byte[] bytes = CatalogFixtures.database("fixture-db");
    byte[] mutated = CatalogFixtures.withByte(bytes, offset, tag);
    Path mutatedDb = CatalogFixtures.write(mutated, "mutated-" + tag + ".bin", tempDir);
    try (PageFile file = PageFile.open(mutatedDb)) {
      FormatException failure =
          assertThrows(FormatException.class, () -> CatalogReader.read(file, readHeader(file)));
      assertTrue(failure.getMessage().contains(expectedMessagePart), failure.getMessage());
      assertTrue(failure.getMessage().contains("page 17"), failure.getMessage());
    }
  }

  @Test
  void truncatedEntryCountsFailAtTheRangeEnd(@TempDir Path tempDir) {
    byte[] bytes = CatalogFixtures.database("fixture-db");
    // The set entry count sits at page 17 offset 8; a huge count must exhaust the range.
    int countOffset = 17 * NativeFormat.PAGE_SIZE + 8;
    byte[] mutated = CatalogFixtures.withByte(bytes, countOffset + 1, 0x01);
    Path db = CatalogFixtures.write(mutated, "truncated.bin", tempDir);
    try (PageFile file = PageFile.open(db)) {
      FormatException failure =
          assertThrows(FormatException.class, () -> CatalogReader.read(file, readHeader(file)));
      assertTrue(
          failure.getMessage().contains("exceeds the configured maximum"), failure.getMessage());
    }
  }

  @Test
  void caseVariantDuplicateEntryNamesAreRejectedBeforePublication(@TempDir Path tempDir) {
    byte[] database = SyntheticCatalog.databaseWithDuplicateEntryNames();
    Path db = CatalogFixtures.write(database, "duplicate-name.bin", tempDir);
    try (PageFile file = PageFile.open(db)) {
      FormatException failure =
          assertThrows(FormatException.class, () -> CatalogReader.read(file, readHeader(file)));
      assertTrue(
          failure.getMessage().contains("duplicate case-insensitive entry names"),
          failure.getMessage());
    }
  }

  @Test
  void caseVariantDuplicatePropertyNamesAreRejectedBeforePublication(@TempDir Path tempDir) {
    byte[] database = SyntheticCatalog.databaseWithDuplicatePropertyNames();
    Path db = CatalogFixtures.write(database, "duplicate-property.bin", tempDir);
    try (PageFile file = PageFile.open(db)) {
      FormatException failure =
          assertThrows(FormatException.class, () -> CatalogReader.read(file, readHeader(file)));
      assertTrue(
          failure.getMessage().contains("duplicate case-insensitive property names ID and id"),
          failure.getMessage());
      assertTrue(failure.getMessage().contains("Answer"), failure.getMessage());
    }
  }

  @Test
  void unresolvableInnerNodeReferencesAreRejectedBeforePublication(@TempDir Path tempDir) {
    byte[] database = SyntheticCatalog.databaseWithUnresolvableRelEndpoint();
    Path db = CatalogFixtures.write(database, "dangling-rel.bin", tempDir);
    try (PageFile file = PageFile.open(db)) {
      FormatException failure =
          assertThrows(FormatException.class, () -> CatalogReader.read(file, readHeader(file)));
      assertTrue(
          failure
              .getMessage()
              .contains("whose source node table ID 99 the catalog does not declare"),
          failure.getMessage());
      assertTrue(failure.getMessage().contains("edges"), failure.getMessage());
    }
  }

  @Test
  void partitionedVariantsDecodeAsPlaceholderFrames(@TempDir Path tempDir) {
    byte[] database = SyntheticCatalog.databaseWithPartitionedTable();
    Path db = CatalogFixtures.write(database, "partitioned.bin", tempDir);
    try (PageFile file = PageFile.open(db)) {
      Catalog catalog = CatalogReader.read(file, readHeader(file));
      assertEquals(2, catalog.tables().entryCount());
      CatalogEntry parent = catalog.tableByName("bigtable");
      assertNotNull(parent);
      CatalogEntry.NodeTablePayload parentPayload =
          (CatalogEntry.NodeTablePayload) parent.payload();
      assertNotNull(parentPayload.partitioning());
      assertEquals("HASH", parentPayload.partitioning().methodName());
      assertEquals(2, parentPayload.partitioning().numPartitions());
      assertEquals(List.of(1L), parentPayload.partitioning().childTableIds());
      assertTrue(parentPayload.partitioning().listPartitionKeys().isEmpty());
      assertNull(parentPayload.partitionChild());
      CatalogEntry child = catalog.tableByName("bigtable.ch");
      assertNotNull(child);
      CatalogEntry.NodeTablePayload childPayload = (CatalogEntry.NodeTablePayload) child.payload();
      assertNull(childPayload.partitioning());
      assertNotNull(childPayload.partitionChild());
      assertEquals(0, childPayload.partitionChild().parentTableId());
      assertEquals(1, childPayload.partitionChild().partitionIndex());
      assertTrue(childPayload.partitionChild().listPartitionKey().isEmpty());
      assertEquals(0, file.outstandingLeases());
    }
  }

  @Test
  void listPartitionChildrenCarryTheirParentsEncodedKey(@TempDir Path tempDir) {
    byte[] database = SyntheticCatalog.databaseWithListPartitionedTable();
    Path db = CatalogFixtures.write(database, "list-partitioned.bin", tempDir);
    try (PageFile file = PageFile.open(db)) {
      Catalog catalog = CatalogReader.read(file, readHeader(file));
      CatalogEntry.NodeTablePayload parent =
          (CatalogEntry.NodeTablePayload) catalog.tableByName("Part").payload();
      assertEquals("LIST", parent.partitioning().methodName());
      CatalogEntry.Partitioning.ListPartitionKey parentKey =
          parent.partitioning().listPartitionKeys().getFirst();
      CatalogEntry.PartitionChild unkeyed =
          ((CatalogEntry.NodeTablePayload) catalog.tableByName("Part.p0").payload())
              .partitionChild();
      CatalogEntry.PartitionChild keyed =
          ((CatalogEntry.NodeTablePayload) catalog.tableByName("Part.p1").payload())
              .partitionChild();
      assertEquals(new CatalogEntry.PartitionChild(0, 0, CatalogEntry.EncodedKey.EMPTY), unkeyed);
      assertEquals(new CatalogEntry.PartitionChild(0, 1, parentKey.encodedKey()), keyed);
      assertEquals(0, file.outstandingLeases());
    }
  }

  @Test
  void storageFormatCodesBeyondLanceAreRejected(@TempDir Path tempDir) {
    for (int code = 0; code <= 2; code++) {
      Path db =
          CatalogFixtures.write(
              SyntheticCatalog.databaseWithStorageFormat(code), "format-" + code + ".bin", tempDir);
      try (PageFile file = PageFile.open(db)) {
        CatalogEntry.NodeTablePayload payload =
            (CatalogEntry.NodeTablePayload)
                CatalogReader.read(file, readHeader(file)).tableByName("Ext").payload();
        assertEquals(code, payload.storageFormatCode());
      }
    }
    Path db =
        CatalogFixtures.write(
            SyntheticCatalog.databaseWithStorageFormat(3), "format-3.bin", tempDir);
    try (PageFile file = PageFile.open(db)) {
      FormatException failure =
          assertThrows(FormatException.class, () -> CatalogReader.read(file, readHeader(file)));
      assertTrue(
          failure.getMessage().contains("unknown native storage format code 3"),
          failure.getMessage());
    }
  }

  @Test
  void internalBoundaryViolationsAreRejected(@TempDir Path tempDir) {
    byte[] bytes = CatalogFixtures.database("fixture-db");
    // The three internal sets serialize next OID 2^63; pushing one below the boundary must fail.
    byte[] pattern = new byte[] {0, 0, 0, 0, 0, 0, 0, (byte) 0x80};
    int last = lastIndexOf(bytes, pattern);
    assertTrue(last > 0);
    byte[] mutated = CatalogFixtures.withByte(bytes, last + 7, 0x40);
    Path db = CatalogFixtures.write(mutated, "boundary.bin", tempDir);
    try (PageFile file = PageFile.open(db)) {
      FormatException failure =
          assertThrows(FormatException.class, () -> CatalogReader.read(file, readHeader(file)));
      assertTrue(
          failure.getMessage().contains("internalFunctions")
              && failure.getMessage().contains("wrong side of the internal boundary"),
          failure.getMessage());
    }
  }

  @Test
  void physicalTypeMismatchesAreInvalidFormat(@TempDir Path tempDir) {
    byte[] bytes = CatalogFixtures.database("fixture-db");
    // The age property's type frame is INT64/INT64/INTERNAL; pairing the INT64 logical type with
    // the STRING physical type must fail as invalid format, not reinterpret.
    int ageTypeFrame = indexOf(bytes, new byte[] {0x17, 0x02, 0x00});
    byte[] mutated = CatalogFixtures.withByte(bytes, ageTypeFrame + 1, 0x14);
    Path db = CatalogFixtures.write(mutated, "type-mismatch.bin", tempDir);
    try (PageFile file = PageFile.open(db)) {
      FormatException failure =
          assertThrows(FormatException.class, () -> CatalogReader.read(file, readHeader(file)));
      assertTrue(
          failure.getMessage().contains("pairs logical type code 23 with physical type code 20"),
          failure.getMessage());
    }
  }

  @Test
  void theAbsentCatalogRangeIsRejected(@TempDir Path tempDir) throws Exception {
    byte[] valid = Fixtures.bytes("header/valid-page-zero.bin");
    byte[] absent = java.util.Arrays.copyOf(valid, valid.length);
    long packedAbsent = 0xFFFFFFFFL;
    for (int i = 0; i < 8; i++) {
      absent[12 + i] = (byte) (packedAbsent >>> (8 * i));
    }
    byte[] file = new byte[20 * NativeFormat.PAGE_SIZE];
    System.arraycopy(absent, 0, file, 0, absent.length);
    Path db = CatalogFixtures.write(file, "absent-catalog.bin", tempDir);
    try (PageFile pageFile = PageFile.open(db)) {
      assertThrows(FormatException.class, () -> CatalogReader.read(pageFile, readHeader(pageFile)));
    }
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

  private static int indexOf(byte[] haystack, byte[] needle) {
    for (int i = 0; i <= haystack.length - needle.length; i++) {
      boolean match = true;
      for (int j = 0; j < needle.length; j++) {
        if (haystack[i + j] != needle[j]) {
          match = false;
          break;
        }
      }
      if (match) {
        return i;
      }
    }
    return -1;
  }

  private static int lastIndexOf(byte[] haystack, byte[] needle) {
    for (int i = haystack.length - needle.length; i >= 0; i--) {
      boolean match = true;
      for (int j = 0; j < needle.length; j++) {
        if (haystack[i + j] != needle[j]) {
          match = false;
          break;
        }
      }
      if (match) {
        return i;
      }
    }
    return -1;
  }
}
