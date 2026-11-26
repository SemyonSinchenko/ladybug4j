package io.github.semyonsinchenko.ladybug4j.catalog.testing;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.catalog.Catalog;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.Multiplicity;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.StoredDirections;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType.StructField;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class TestCatalogTest {

  private static CatalogSnapshot twoNodesOneRel() {
    return new TestCatalog()
        .node(
            "Person",
            "id",
            property("id", LogicalTypeId.INT64),
            property("name", LogicalTypeId.STRING))
        .node("City", "name", property("name", LogicalTypeId.STRING))
        .rel(
            "LivesIn",
            "Person",
            "City",
            StoredDirections.FWD,
            Multiplicity.MANY,
            Multiplicity.ONE,
            property("since", LogicalTypeId.DATE))
        .build();
  }

  @Test
  void assignsIdentifiersInDeclarationOrderAsNativeDdlDoes() {
    Catalog catalog = twoNodesOneRel().catalog();
    assertEquals(4, catalog.tables().nextOid());
    assertEquals(0, catalog.tableByName("Person").oid().value());
    assertEquals(1, catalog.tableByName("City").oid().value());
    CatalogEntry livesIn = catalog.tableByName("LivesIn");
    // The inner table takes its OID before the group.
    assertEquals(3, livesIn.oid().value());
    CatalogEntry.RelGroupPayload rel = (CatalogEntry.RelGroupPayload) livesIn.payload();
    assertEquals(List.of(new CatalogEntry.RelTableInfo(0, 1, 2, 0, 1)), rel.relTableInfos());
    assertEquals(0, rel.srcMultiplicityCode());
    assertEquals(1, rel.dstMultiplicityCode());
    assertEquals("FWD", rel.storageDirectionName());
    assertEquals(2, catalog.nodeTables().size());
    assertEquals(1, catalog.relGroups().size());
  }

  @Test
  void nodePropertiesUseTheirDeclarationIndexAsPropertyAndColumnId() {
    CatalogEntry.NodeTablePayload person =
        (CatalogEntry.NodeTablePayload) twoNodesOneRel().catalog().tableByName("Person").payload();
    assertEquals("id", person.primaryKeyName());
    CatalogEntry.PropertyCollection properties = person.properties();
    assertEquals(2, properties.nextColumnId());
    assertEquals(2, properties.nextPropertyId());
    assertEquals(Map.of(0, 0, 1, 1), properties.propertyIdToColumnId());
    CatalogEntry.PropertyDefinition name = properties.definitions().get(1);
    assertEquals(1, name.propertyId());
    assertEquals("name", name.name());
    assertEquals(LogicalTypeId.STRING.nativeCode(), name.type().logicalCode());
    assertEquals(LogicalTypeId.STRING.physicalType().nativeCode(), name.type().physicalCode());
    assertEquals("NULL", name.defaultExpression().toString());
  }

  @Test
  void relationshipPropertiesFollowTheImplicitIdColumn() {
    CatalogEntry.PropertyCollection properties =
        twoNodesOneRel().catalog().tableByName("LivesIn").payload().properties();
    assertEquals(3, properties.nextColumnId());
    assertEquals(2, properties.nextPropertyId());
    assertEquals(Map.of(0, 1, 1, 2), properties.propertyIdToColumnId());
    assertEquals("_ID", properties.definitions().get(0).name());
    assertEquals(
        LogicalTypeId.INTERNAL_ID.nativeCode(),
        properties.definitions().get(0).type().logicalCode());
    CatalogEntry.PropertyDefinition since = properties.definitions().get(1);
    assertEquals("since", since.name());
    assertEquals(LogicalTypeId.DATE.nativeCode(), since.type().logicalCode());
    assertEquals(LogicalTypeId.INT32.physicalType().nativeCode(), since.type().physicalCode());
  }

  @Test
  void defaultRelationshipStoresBothDirectionsManyToMany() {
    CatalogEntry.RelGroupPayload rel =
        (CatalogEntry.RelGroupPayload)
            new TestCatalog()
                .node("N", "id", property("id", LogicalTypeId.INT64))
                .rel("E", "N", "N")
                .build()
                .catalog()
                .tableByName("E")
                .payload();
    assertEquals("BOTH", rel.storageDirectionName());
    assertEquals(0, rel.srcMultiplicityCode());
    assertEquals(0, rel.dstMultiplicityCode());
  }

  @Test
  void equalDeclarationsBuildEqualSnapshots() {
    assertEquals(twoNodesOneRel(), twoNodesOneRel());
    assertFalse(
        twoNodesOneRel()
            .version()
            .equals(
                new TestCatalog()
                    .node("Person", "id", property("id", LogicalTypeId.INT64))
                    .build()
                    .version()));
  }

  @Test
  void completeTypesAreTheFrameTypesOfNodeAndRelationshipProperties() {
    List<LogicalType> nodeTypes =
        List.of(
            LogicalType.decimal(18, 3),
            LogicalType.list(LogicalType.INT64),
            LogicalType.struct(
                List.of(
                    new StructField("a", LogicalType.INT64),
                    new StructField("b", LogicalType.STRING))),
            LogicalType.map(LogicalType.STRING, LogicalType.INT64),
            LogicalType.union(
                List.of(
                    new StructField("x", LogicalType.INT64),
                    new StructField("y", LogicalType.STRING))),
            LogicalType.of(LogicalTypeId.INTERVAL),
            LogicalType.of(LogicalTypeId.SERIAL));
    List<LogicalType> relTypes =
        List.of(LogicalType.decimal(18, 3), LogicalType.of(LogicalTypeId.INTERVAL));
    List<TestCatalog.Property> nodeProperties = new ArrayList<>();
    nodeProperties.add(property("id", LogicalTypeId.INT64));
    for (int i = 0; i < nodeTypes.size(); i++) {
      nodeProperties.add(property("p" + i, nodeTypes.get(i)));
    }
    Catalog catalog =
        new TestCatalog()
            .node("N", "id", nodeProperties.toArray(TestCatalog.Property[]::new))
            .rel("E", "N", "N", property("d", relTypes.get(0)), property("i", relTypes.get(1)))
            .build()
            .catalog();
    List<CatalogEntry.PropertyDefinition> node =
        catalog.tableByName("N").payload().properties().definitions();
    for (int i = 0; i < nodeTypes.size(); i++) {
      CatalogEntry.PropertyDefinition definition = node.get(i + 1);
      assertEquals("p" + i, definition.name());
      assertEquals(nodeTypes.get(i), definition.type().type(), definition.name());
      assertEquals(nodeTypes.get(i).id().nativeCode(), definition.type().logicalCode());
    }
    List<CatalogEntry.PropertyDefinition> rel =
        catalog.tableByName("E").payload().properties().definitions();
    // Definition 0 is the implicit _ID.
    for (int i = 0; i < relTypes.size(); i++) {
      CatalogEntry.PropertyDefinition definition = rel.get(i + 1);
      assertEquals(relTypes.get(i), definition.type().type(), definition.name());
      assertEquals(relTypes.get(i).id().nativeCode(), definition.type().logicalCode());
    }
  }

  @Test
  void rejectsASerialNestedInAList() {
    LogicalType serials = LogicalType.list(LogicalType.of(LogicalTypeId.SERIAL));
    IllegalArgumentException failure =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                new TestCatalog()
                    .node("T", "id", property("id", LogicalTypeId.INT64), property("p", serials)));
    assertEquals(
        "table T: property p has type " + serials + ", which the native node scan does not decode",
        failure.getMessage());
  }

  @Test
  void rejectsAPropertyTypeTheNodeScanDoesNotDecode() {
    IllegalArgumentException failure =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                new TestCatalog()
                    .node(
                        "Event",
                        "id",
                        property("id", LogicalTypeId.INT64),
                        property("token", LogicalTypeId.UUID)));
    assertEquals(
        "table Event: property token has type UUID, which the native node scan does not decode",
        failure.getMessage());
  }

  @Test
  void rejectsAnUnknownEndpointTable() {
    IllegalArgumentException failure =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                new TestCatalog()
                    .node("Person", "id", property("id", LogicalTypeId.INT64))
                    .rel("Knows", "Person", "Robot"));
    assertEquals(
        "table Knows: destination Robot is not a declared node table", failure.getMessage());
  }

  @Test
  void rejectsAPrimaryKeyThatIsNotAProperty() {
    IllegalArgumentException failure =
        assertThrows(
            IllegalArgumentException.class,
            () -> new TestCatalog().node("Person", "uuid", property("id", LogicalTypeId.INT64)));
    assertEquals(
        "table Person: primary key uuid is not a property of the table", failure.getMessage());
  }

  @Test
  void rejectsDuplicateTablesAndProperties() {
    TestCatalog catalog =
        new TestCatalog().node("Person", "id", property("id", LogicalTypeId.INT64));
    assertThrows(
        IllegalArgumentException.class,
        () -> catalog.node("person", "id", property("id", LogicalTypeId.INT64)));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new TestCatalog()
                .node(
                    "City",
                    "id",
                    property("id", LogicalTypeId.INT64),
                    property("ID", LogicalTypeId.STRING)));
  }
}
