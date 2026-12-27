package io.github.semyonsinchenko.ladybug4j.storage;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.Catalog;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSet;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.LogicalTypeFrame;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.SerializedLogicalType;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.spi.NodeTableSource;
import io.github.semyonsinchenko.ladybug4j.storage.spi.RelTableSource;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Build validation of {@link InMemoryTables}: every refusal fails before any table exists. */
class InMemoryTablesTest {

  private static TestCatalog schema() {
    return new TestCatalog()
        .node(
            "Person",
            "id",
            property("id", LogicalTypeId.INT64),
            property("age", LogicalTypeId.INT8),
            property("name", LogicalTypeId.STRING))
        .rel("Knows", "Person", "Person", property("since", LogicalTypeId.INT64));
  }

  private static InMemoryTables.Builder people() {
    return InMemoryTables.builder(schema())
        .column("Person", "id", 1L, 2L, 3L)
        .column("Person", "age", 30, null, 41)
        .column("Person", "name", "Ada", "Bo", null);
  }

  private static String failure(InMemoryTables.Builder builder) {
    return assertThrows(IllegalArgumentException.class, builder::build).getMessage();
  }

  @Test
  void buildsTablesFromColumnsAndEdges() {
    InMemoryTables tables =
        people().edge("Knows", 0, 1, 2020L).edge("Knows", 2, 0, (Object) null).build();
    NodeTableSource person = tables.nodeTable("Person");
    assertEquals(3, person.cardinality());
    assertEquals(1, person.numNodeGroups());
    assertEquals(0, person.primaryKeyColumnId());
    RelTableSource knows = tables.relTable("Knows");
    assertEquals(List.of(RelDirection.FWD, RelDirection.BWD), knows.storedDirections());
    assertEquals(3, knows.columnCount());
    assertEquals("since", knows.columnName(2));
    assertEquals(41L, tables.value("Person", "age", 2));
    assertEquals(null, tables.value("Person", "name", 2));
  }

  @Test
  void rejectsAPropertyTypeTheNativeScanDoesNotDecode() {
    // TestCatalog refuses such a type, so the snapshot is edited to carry one.
    CatalogSnapshot snapshot = schema().build();
    List<CatalogEntry> entries = new ArrayList<>();
    for (CatalogEntry entry : snapshot.catalog().tables().entries()) {
      if (entry.payload() instanceof CatalogEntry.NodeTablePayload node) {
        List<CatalogEntry.PropertyDefinition> definitions =
            new ArrayList<>(node.properties().definitions());
        CatalogEntry.PropertyDefinition age = definitions.get(1);
        LogicalTypeFrame uuid =
            LogicalTypeFrame.scalar(
                LogicalTypeId.UUID.nativeCode(),
                LogicalTypeId.UUID.physicalType().nativeCode(),
                SerializedLogicalType.CATEGORY_INTERNAL);
        definitions.set(
            1,
            new CatalogEntry.PropertyDefinition(
                age.propertyId(), age.name(), uuid, age.defaultExpression()));
        CatalogEntry.PropertyCollection properties =
            new CatalogEntry.PropertyCollection(
                node.properties().nextColumnId(),
                node.properties().nextPropertyId(),
                definitions,
                node.properties().propertyIdToColumnId());
        entry =
            new CatalogEntry(
                entry.nativeTag(),
                entry.kind(),
                entry.name(),
                entry.oid(),
                entry.hasParent(),
                entry.sourceOffset(),
                new CatalogEntry.NodeTablePayload(
                    "",
                    properties,
                    node.primaryKeyName(),
                    node.sortedByProperties(),
                    node.csr(),
                    node.csrChangeEpoch(),
                    node.storage(),
                    node.storageFormatCode(),
                    node.partitioning(),
                    node.partitionChild()));
      }
      entries.add(entry);
    }
    Catalog original = snapshot.catalog();
    Catalog edited =
        new Catalog(
            new CatalogSet("tables", original.tables().nextOid(), entries),
            original.sequences(),
            original.functions(),
            original.types(),
            original.indexes(),
            original.macros(),
            original.internalTables(),
            original.internalSequences(),
            original.internalFunctions(),
            original.graphs(),
            original.consumedBytes());
    String message =
        failure(
            InMemoryTables.builder(new CatalogSnapshot(edited, snapshot.version()))
                .column("Person", "id", 1L)
                .column("Person", "age", 1L)
                .column("Person", "name", "a"));
    assertEquals(
        "table Person: property age has type UUID(INT128), which the native node scan does not"
            + " decode",
        message);
  }

  @Test
  void rejectsASerialColumnTheCatalogDeclares() {
    TestCatalog schema =
        new TestCatalog()
            .node(
                "Item",
                "id",
                property("id", LogicalTypeId.INT64),
                property("seq", LogicalTypeId.SERIAL));
    String message =
        failure(
            InMemoryTables.builder(schema.build())
                .column("Item", "id", 1L)
                .column("Item", "seq", 1L));
    assertTrue(message.startsWith("table Item: property seq has type "), message);
    assertTrue(message.endsWith(", which the native node scan does not decode"), message);
  }

  @Test
  void rejectsAColumnWhoseLengthDiffersFromItsTable() {
    String message =
        failure(
            InMemoryTables.builder(schema())
                .column("Person", "id", 1L, 2L, 3L)
                .column("Person", "age", 30, 31)
                .column("Person", "name", "a", "b", "c"));
    assertEquals("table Person: column age has 2 rows but column id has 3", message);
  }

  @Test
  void rejectsANullPrimaryKey() {
    String message =
        failure(
            InMemoryTables.builder(schema())
                .column("Person", "id", 1L, null)
                .column("Person", "age", 1, 2)
                .column("Person", "name", "a", "b"));
    assertEquals("table Person: primary key id is null at row offset 1", message);
  }

  @Test
  void rejectsADuplicatePrimaryKeyNamingBothRows() {
    String message =
        failure(
            InMemoryTables.builder(schema())
                .column("Person", "id", 7L, 8L, 7L)
                .column("Person", "age", 1, 2, 3)
                .column("Person", "name", "a", "b", "c"));
    assertEquals(
        "table Person: primary key id value 7 is duplicated at row offsets 0 and 2", message);
  }

  @Test
  void aDeletedRowFreesItsPrimaryKey() {
    InMemoryTables tables =
        InMemoryTables.builder(schema())
            .column("Person", "id", 7L, null, 7L)
            .column("Person", "age", 1, 2, 3)
            .column("Person", "name", "a", "b", "c")
            .deleted("Person", 0, 1)
            .build();
    assertEquals(false, tables.nodeTable("Person").isVisible(0));
    assertEquals(true, tables.nodeTable("Person").isVisible(2));
  }

  @Test
  void rejectsAValueOutOfRangeForItsType() {
    String message =
        failure(
            InMemoryTables.builder(schema())
                .column("Person", "id", 1L)
                .column("Person", "age", 300)
                .column("Person", "name", "a"));
    assertEquals(
        "table Person property age row 0: value 300 (Integer) does not fit type INT8", message);
  }

  @Test
  void rejectsAValueOfTheWrongJavaType() {
    String message =
        failure(
            InMemoryTables.builder(schema())
                .column("Person", "id", "one")
                .column("Person", "age", 1)
                .column("Person", "name", "a"));
    assertEquals(
        "table Person property id row 0: value one (String) does not fit type INT64", message);
  }

  @Test
  void rejectsADanglingEdgeNamingItsPosition() {
    String message = failure(people().edge("Knows", 0, 1, 1L).edge("Knows", 1, 3, 2L));
    assertEquals(
        "table Knows: edge 1 names destination offset 3 beyond the 3 rows of Person", message);
  }

  @Test
  void rejectsAnEdgeToADeletedRow() {
    String message = failure(people().deleted("Person", 2).edge("Knows", 0, 2, 1L));
    assertEquals(
        "table Knows: edge 0 names destination offset 2, a deleted row of Person", message);
  }

  @Test
  void aDeletedEdgeMayNameADeletedRow() {
    InMemoryTables tables =
        people().deleted("Person", 2).edge("Knows", 0, 2, 1L).deletedEdges("Knows", 0).build();
    assertEquals(
        0,
        tables
            .relTable("Knows")
            .degree(InMemoryReads.snapshot(), InMemoryReads.MEMORY, RelDirection.FWD, 0));
  }
}
