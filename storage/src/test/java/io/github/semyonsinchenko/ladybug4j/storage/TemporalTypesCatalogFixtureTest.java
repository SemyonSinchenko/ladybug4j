package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.catalog.Catalog;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.catalog.LogicalTypeFrame;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatReader;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.SerializedLogicalType;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.TypeSupport;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Change 124: the catalog fixture {@code temporal-types-schema-only-db}, written by the released
 * {@code lbug_cli} v0.22.1, declares a property of every timestamp type, one of them as {@code
 * TIMESTAMP_S}. Each decodes to its own logical type with physical type {@code INT64}, and its
 * column opens as an 8-byte fixed-width layout.
 */
class TemporalTypesCatalogFixtureTest {

  private static final String DATABASE = "temporal-types-schema-only-db";

  @SuppressWarnings("unchecked")
  private static Map<String, Object> temporalTypes() {
    Map<String, Object> manifest =
        (Map<String, Object>)
            FormatLedger.tinyJson(
                new String(
                    Fixtures.bytes("catalog/catalog-manifest.json"), StandardCharsets.UTF_8));
    return (Map<String, Object>) manifest.get("temporalTypes");
  }

  @SuppressWarnings("unchecked")
  private static Path rebuild(Path tempDir) {
    Map<String, Object> record = temporalTypes();
    assertEquals(DATABASE, record.get("database"));
    return CatalogFixtures.rebuild((Map<String, Object>) record.get("header"), DATABASE, tempDir);
  }

  private static DatabaseHeader readHeader(PageFile file) {
    byte[] pageZero;
    try (PageFile.Lease lease = file.leaseHeaderPage()) {
      pageZero = lease.readPage(0);
    }
    return DatabaseHeader.decode(FormatReader.over(pageZero, 0, DatabaseHeader.NATIVE_BYTE_WIDTH));
  }

  @Test
  @SuppressWarnings("unchecked")
  void everyTimestampUnitIsReportedWithItsOwnTypeAndPhysicalInt64(@TempDir Path tempDir) {
    Map<String, Object> expected = (Map<String, Object>) temporalTypes().get("nativeTypeNames");
    Map<String, LogicalTypeId> timestamps =
        Map.of(
            "ts", LogicalTypeId.TIMESTAMP,
            "sec", LogicalTypeId.TIMESTAMP_SEC,
            "s", LogicalTypeId.TIMESTAMP_SEC,
            "ms", LogicalTypeId.TIMESTAMP_MS,
            "ns", LogicalTypeId.TIMESTAMP_NS,
            "tz", LogicalTypeId.TIMESTAMP_TZ);
    try (PageFile file = PageFile.open(rebuild(tempDir))) {
      Catalog catalog = CatalogReader.read(file, readHeader(file));
      CatalogEntry table = catalog.tableByName(String.valueOf(temporalTypes().get("table")));
      Map<String, String> decoded = new LinkedHashMap<>();
      for (CatalogEntry.PropertyDefinition definition :
          table.payload().properties().definitions()) {
        LogicalTypeFrame type = definition.type();
        decoded.put(definition.name(), type.type().toString());
        LogicalTypeId id = timestamps.get(definition.name());
        if (id == null) {
          continue;
        }
        assertEquals(id, type.type().id(), definition.name());
        assertEquals(id.name(), type.identity().logicalName(), definition.name());
        assertEquals(PhysicalTypeId.INT64.nativeCode(), type.physicalCode(), definition.name());
        assertEquals("INT64", type.identity().physicalName(), definition.name());
        assertEquals(SerializedLogicalType.CATEGORY_INTERNAL, type.categoryCode());
        assertEquals(TypeSupport.QUERY, type.type().id().support(), definition.name());
      }
      assertEquals(expected, decoded);
      assertEquals(
          List.of("id", "i64", "str", "d", "ts", "sec", "s", "ms", "ns", "tz"),
          List.copyOf(decoded.keySet()));
    }
  }

  @Test
  void timestampColumnsOpenAsEightByteIntegers(@TempDir Path tempDir) {
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.openPath(rebuild(tempDir), "T")) {
      NodeTable table = opened.table();
      for (int columnId = 4; columnId < table.columnCount(); columnId++) {
        assertEquals(
            VectorLayout.fixedWidth(8, true),
            table.scanVectorLayouts(new int[] {columnId}).getFirst(),
            table.columnName(columnId));
      }
    }
  }
}
