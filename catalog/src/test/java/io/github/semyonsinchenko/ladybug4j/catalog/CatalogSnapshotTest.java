package io.github.semyonsinchenko.ladybug4j.catalog;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.SerializedLogicalType;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The catalog snapshot model: lookup, boundary, tags, type frames, and placeholders (task 4.x). */
class CatalogSnapshotTest {

  private static CatalogEntry nodeEntry(String name, long oid) {
    return new CatalogEntry(
        CatalogEntryTags.NODE_TABLE,
        CatalogEntryKind.TABLE,
        name,
        CatalogEntryId.ofUnsigned(oid),
        false,
        0L,
        new CatalogEntry.NodeTablePayload(
            new CatalogEntry.PropertyCollection(1, 1, List.of(), java.util.Map.of()),
            "id",
            List.of(),
            false,
            0,
            "",
            0,
            null,
            null));
  }

  @Test
  void lookupIsCaseInsensitiveAcrossPublicAndInternalTables() {
    Catalog catalog =
        new Catalog(
            new CatalogSet("tables", 2, List.of(nodeEntry("Person", 0))),
            new CatalogSet("sequences", 0, List.of()),
            new CatalogSet("functions", 0, List.of()),
            new CatalogSet("types", 0, List.of()),
            new CatalogSet("indexes", 0, List.of()),
            new CatalogSet("macros", 0, List.of()),
            new CatalogSet(
                "internalTables",
                CatalogSet.INTERNAL_SET_START_OID + 1,
                List.of(nodeEntry("__InternalPerson", CatalogSet.INTERNAL_SET_START_OID))),
            new CatalogSet("internalSequences", CatalogSet.INTERNAL_SET_START_OID, List.of()),
            new CatalogSet("internalFunctions", CatalogSet.INTERNAL_SET_START_OID, List.of()),
            new CatalogSet("graphs", 0, List.of()),
            0L);
    assertSame(catalog.tableByName("person").payload(), catalog.tableByName("PERSON").payload());
    assertNotNull(catalog.tableByName("__internalperson"));
    assertNull(catalog.tableByName("missing"));
  }

  @Test
  void oidFormattingAndComparisonUseTheUnsignedSpace() {
    CatalogEntryId internal = CatalogEntryId.ofUnsigned(CatalogSet.INTERNAL_SET_START_OID);
    assertEquals("9223372036854775808", internal.toUnsignedString());
    assertEquals(-1L, CatalogEntryId.invalid().value());
    assertTrue(CatalogEntryId.invalid().isInvalid());
    assertEquals(1, internal.compareTo(CatalogEntryId.ofUnsigned(5)));
    assertEquals(0, CatalogEntryId.ofUnsigned(-1L).compareTo(CatalogEntryId.ofUnsigned(-1L)));
  }

  @Test
  void internalSetsAreThoseAtOrAboveTheBoundary() {
    assertTrue(
        new CatalogSet("internalTables", CatalogSet.INTERNAL_SET_START_OID, List.of())
            .isInternal());
    assertTrue(
        new CatalogSet("internalTables", CatalogSet.INTERNAL_SET_START_OID + 5, List.of())
            .isInternal());
    assertTrue(!new CatalogSet("tables", 42, List.of()).isInternal());
  }

  @Test
  void entryTagsMapToKindsAndRejectEverythingUnserializable() {
    assertEquals(CatalogEntryKind.TABLE, CatalogEntryTags.kindFor(CatalogEntryTags.NODE_TABLE));
    assertEquals(CatalogEntryKind.TABLE, CatalogEntryTags.kindFor(CatalogEntryTags.REL_GROUP));
    assertEquals(CatalogEntryKind.MACRO, CatalogEntryTags.kindFor(CatalogEntryTags.SCALAR_MACRO));
    assertEquals(CatalogEntryKind.SEQUENCE, CatalogEntryTags.kindFor(CatalogEntryTags.SEQUENCE));
    assertEquals(CatalogEntryKind.TYPE, CatalogEntryTags.kindFor(CatalogEntryTags.TYPE));
    assertEquals(CatalogEntryKind.INDEX, CatalogEntryTags.kindFor(CatalogEntryTags.INDEX));
    assertEquals(CatalogEntryKind.GRAPH, CatalogEntryTags.kindFor(CatalogEntryTags.GRAPH));
    assertThrows(FormatException.class, () -> CatalogEntryTags.kindFor(99));
    assertThrows(FormatException.class, () -> CatalogEntryTags.kindFor(21));
    assertTrue(CatalogEntryTags.rejectionReason(CatalogEntryTags.DUMMY).contains("unreachable"));
    assertTrue(
        CatalogEntryTags.rejectionReason(CatalogEntryTags.FOREIGN_TABLE)
            .contains("never serialized"));
    assertTrue(CatalogEntryTags.rejectionReason(25).contains("function entries"));
  }

  @Test
  void logicalTypeFramesPairValidateAndRenderTheBenchmarkTypes() {
    var int64 =
        new LogicalTypeFrame(
            new SerializedLogicalType(23, 2, 0), LogicalTypeFrame.ExtraTypeInfo.None.NONE);
    assertEquals("INT64(INT64)", int64.toString());
    assertTrue(!int64.isValueSupported() || int64.identity().decodableValueBody());
    var decimal =
        new LogicalTypeFrame(
            new SerializedLogicalType(41, 2, 0),
            new LogicalTypeFrame.ExtraTypeInfo.DecimalOpaque(18, 3));
    assertEquals("DECIMAL(18,3)", decimal.toString());
  }

  @Test
  void ddlAndTransactionPlaceholdersFailWithTheirStableDiagnostics() {
    UnsupportedFeatureException create =
        assertThrows(UnsupportedFeatureException.class, () -> CatalogDdl.rejectCreate("t"));
    assertEquals("LBJ-catalog-ddl", create.diagnosticId());
    assertEquals(
        "LBJ-catalog-ddl",
        assertThrows(UnsupportedFeatureException.class, () -> CatalogDdl.rejectAlter("t"))
            .diagnosticId());
    assertEquals(
        "LBJ-catalog-ddl",
        assertThrows(UnsupportedFeatureException.class, () -> CatalogDdl.rejectDrop("t"))
            .diagnosticId());
    assertEquals(
        "LBJ-catalog-ddl",
        assertThrows(UnsupportedFeatureException.class, () -> CatalogDdl.rejectVersionChain("t"))
            .diagnosticId());
    assertEquals(
        "LBJ-catalog-transactions",
        assertThrows(UnsupportedFeatureException.class, CatalogTransactions::rejectBegin)
            .diagnosticId());
    assertEquals(
        "LBJ-catalog-transactions",
        assertThrows(UnsupportedFeatureException.class, CatalogTransactions::rejectCommit)
            .diagnosticId());
    assertEquals(
        "LBJ-catalog-transactions",
        assertThrows(UnsupportedFeatureException.class, CatalogTransactions::rejectRollback)
            .diagnosticId());
  }

  @Test
  void nestedAndExtensionRejectionsCarryTheEntryAndRange() {
    UnsupportedFeatureException nested =
        assertThrows(
            UnsupportedFeatureException.class,
            () -> NestedTypes.reject("STRUCT", "Person", 40, 96));
    assertEquals("LBJ-catalog-nested-types", nested.diagnosticId());
    assertTrue(nested.getMessage().contains("Person"));
    assertTrue(nested.getMessage().contains("[40, 96)"));
    UnsupportedFeatureException extension =
        assertThrows(
            UnsupportedFeatureException.class,
            () -> ExtensionTypes.reject("HNSW", "MyIndex", 8, 64));
    assertEquals("LBJ-catalog-extension-types", extension.diagnosticId());
    assertTrue(extension.getMessage().contains("[8, 64)"));
  }

  @Test
  void snapshotsAreImmutableUnderCallerMutationAttempts() {
    var entries = new java.util.ArrayList<CatalogEntry>();
    entries.add(nodeEntry("Person", 0));
    var set = new CatalogSet("tables", 1, entries);
    entries.clear();
    assertEquals(1, set.entryCount());
    assertThrows(UnsupportedOperationException.class, () -> set.entries().add(nodeEntry("x", 1)));
    var properties = new java.util.LinkedHashMap<Integer, Integer>();
    properties.put(0, 0);
    var definitions = new java.util.ArrayList<CatalogEntry.PropertyDefinition>();
    definitions.add(
        new CatalogEntry.PropertyDefinition(
            0,
            "id",
            new LogicalTypeFrame(
                new SerializedLogicalType(23, 2, 0), LogicalTypeFrame.ExtraTypeInfo.None.NONE),
            null));
    var collection = new CatalogEntry.PropertyCollection(1, 1, definitions, properties);
    definitions.clear();
    assertEquals(1, collection.definitions().size());
    assertThrows(
        UnsupportedOperationException.class, () -> collection.propertyIdToColumnId().put(1, 1));
  }

  @Test
  void snapshotsRejectMisplacedSetNames() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new Catalog(
                new CatalogSet("sequences", 0, List.of()),
                new CatalogSet("tables", 0, List.of()),
                new CatalogSet("functions", 0, List.of()),
                new CatalogSet("types", 0, List.of()),
                new CatalogSet("indexes", 0, List.of()),
                new CatalogSet("macros", 0, List.of()),
                new CatalogSet("internalTables", 0, List.of()),
                new CatalogSet("internalSequences", 0, List.of()),
                new CatalogSet("internalFunctions", 0, List.of()),
                new CatalogSet("graphs", 0, List.of()),
                0L));
  }
}
