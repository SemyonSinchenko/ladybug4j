package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.Catalog;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatReader;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The parameterized-type declaration fixture {@code typed-decl-db}, written by the released {@code
 * lbug_cli} v0.22.1: every property decodes to the native type name the oracle reported, the nested
 * column chunks validate at open, and every parameterized column refuses a scan before any page is
 * read.
 */
class ParameterizedTypeFixtureTest {

  private static final String DATABASE = "typed-decl-db";

  @SuppressWarnings("unchecked")
  private static Map<String, Object> parameterizedTypes() {
    Map<String, Object> manifest =
        (Map<String, Object>)
            FormatLedger.tinyJson(
                new String(
                    Fixtures.bytes("catalog/catalog-manifest.json"), StandardCharsets.UTF_8));
    return (Map<String, Object>) manifest.get("parameterizedTypes");
  }

  @SuppressWarnings("unchecked")
  private static Path rebuild(Path tempDir) {
    Map<String, Object> record = parameterizedTypes();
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

  private static CatalogEntry table(Catalog catalog) {
    String name = String.valueOf(parameterizedTypes().get("table"));
    return catalog.tableEntriesById().values().stream()
        .filter(entry -> entry.name().equals(name))
        .findFirst()
        .orElseThrow();
  }

  @Test
  @SuppressWarnings("unchecked")
  void everyPropertyDecodesToTheNativeTypeName(@TempDir Path tempDir) {
    Map<String, Object> expected =
        (Map<String, Object>) parameterizedTypes().get("nativeTypeNames");
    try (PageFile file = PageFile.open(rebuild(tempDir))) {
      Catalog catalog = CatalogReader.read(file, readHeader(file));
      Map<String, String> decoded = new LinkedHashMap<>();
      for (CatalogEntry.PropertyDefinition definition :
          table(catalog).payload().properties().definitions()) {
        decoded.put(definition.name(), definition.type().type().toString());
      }
      assertEquals(expected, decoded);
      assertEquals(
          List.of("id", "d", "d38", "l", "a", "s", "m", "u", "n"), List.copyOf(decoded.keySet()));
    }
  }

  @Test
  void parameterizedColumnsOpenAndValidateDecodedLayouts(@TempDir Path tempDir) {
    try (NodeScanFixtures.Opened opened = NodeScanFixtures.openPath(rebuild(tempDir), "T")) {
      NodeTable table = opened.table();
      assertEquals(9, table.columnCount());
      for (int columnId = 1; columnId < table.columnCount(); columnId++) {
        String name = table.columnName(columnId);
        if (Set.of("l", "a", "s", "m", "u", "n").contains(name)) {
          // Changes 109/112: the nested columns decode; this rebuilt catalog fixture has no value
          // pages, so only their layouts are checked here and the list/struct scan fixtures scan
          // real values.
          VectorLayout.Form expected =
              switch (name) {
                case "l", "m", "n" -> VectorLayout.Form.LIST;
                case "a" -> VectorLayout.Form.FIXED_LIST;
                case "s" -> VectorLayout.Form.STRUCT;
                default -> VectorLayout.Form.DENSE_UNION;
              };
          assertEquals(
              expected, table.scanVectorLayouts(new int[] {columnId}).getFirst().form(), name);
          continue;
        }
        long loadsBefore = opened.cache().status().loads();
        int projected = columnId;
        UnsupportedFeatureException failure =
            assertThrows(
                UnsupportedFeatureException.class,
                () -> TestReads.scan(table, List.of(projected)).close(),
                table.columnName(columnId));
        assertEquals("NodeTable", failure.contract(), table.columnName(columnId));
        assertTrue(failure.getMessage().contains("no decodable value body"), failure.getMessage());
        assertEquals(loadsBefore, opened.cache().status().loads(), table.columnName(columnId));
      }
    }
  }
}
