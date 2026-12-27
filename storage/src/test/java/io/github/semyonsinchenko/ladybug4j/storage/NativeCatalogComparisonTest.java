package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.Catalog;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.catalog.internal.CatalogEntryTags;
import io.github.semyonsinchenko.ladybug4j.catalog.internal.CatalogNames;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The native-oracle comparison and negative-fixture verification: every committed fixture database
 * decodes through the catalog and metadata readers and must agree with the recorded oracle facts,
 * and every recorded negative mutation must fail at its stage.
 *
 * <p>The manifest ({@code fixtures/native-v49/catalog/catalog-manifest.json}) records the released
 * {@code lbug_cli} v0.22.1 provenance, expected schema facts, captured native output, and the
 * deterministic byte mutations; {@code tools/generate-catalog-fixtures.py --check} verifies hashes
 * and coverage on the Python side.
 */
class NativeCatalogComparisonTest {

  private static final Map<String, String> NEGATIVE_MESSAGE_PARTS =
      Map.ofEntries(
          Map.entry("unknown-entry-tag-99", "unknown catalog entry tag 99"),
          Map.entry("never-serialized-tag-21", "never serialized by version 49"),
          Map.entry("dummy-tag-100", "unreachable on disk"),
          Map.entry("truncated-entry-count", "exceeds the configured maximum"),
          Map.entry("trailing-bytes-before-consumed-end", "invalid bool byte 171"),
          Map.entry(
              "corrupt-rel-src-table-id",
              "references source node table 127 outside the metadata node section"),
          Map.entry("property-type-mismatch-string-physical", "pairs logical type code"),
          Map.entry("duplicate-table-name", "duplicate case-insensitive entry names"),
          Map.entry("storage-format-code-3", "unknown native storage format code 3"),
          Map.entry(
              "column-range-flag-2",
              "node table Person column ID: statistics range flag 2 is neither 0 nor 1"),
          Map.entry(
              "column-range-inverted",
              "node table Person column ID: statistics minimum 4.0 exceeds maximum 1.0"));

  @SuppressWarnings("unchecked")
  private static Map<String, Object> manifest() {
    return (Map<String, Object>)
        FormatLedger.tinyJson(
            new String(
                Fixtures.bytes("catalog/catalog-manifest.json"),
                java.nio.charset.StandardCharsets.UTF_8));
  }

  @Test
  void everyFixtureDatabaseDecodesAndMatchesTheRecordedFacts(@TempDir Path tempDir) {
    Map<String, Object> document = manifest();
    Map<String, Object> databases = (Map<String, Object>) document.get("databases");
    Map<String, Object> expectedSchema = (Map<String, Object>) document.get("expectedSchema");
    for (String name : databases.keySet()) {
      Path database = rebuildDatabase(document, name, tempDir);
      try (PageFile file = PageFile.open(database)) {
        DatabaseHeader header = readHeader(file);
        Catalog catalog = CatalogReader.read(file, header);
        StorageMetadata metadata = StorageMetadataReader.read(file, header, catalog);
        assertCatalogSetsMatch(document, name, catalog);
        assertTablesMatch(expectedSchema, name, catalog);
        assertMetadataMatches(expectedSchema, name, metadata);
        assertEquals(0, file.outstandingLeases());
        assertTrue(file.drainLeakReports().isEmpty());
      }
    }
  }

  /**
   * {@code storage/provider-contract} "Column range matches native": Person's persisted ranges
   * equal, bit for bit, the doubles native {@code v0.22.1} wrote, and its STRING columns persist
   * none.
   */
  @Test
  void personColumnRangesMatchTheNativeBitsAndStringsHaveNone(@TempDir Path tempDir) {
    Map<String, Object> document = manifest();
    Map<String, Object> ranges = null;
    for (Object claim :
        (List<Object>) ((Map<String, Object>) document.get("coverage")).get("claims")) {
      Map<String, Object> entry = (Map<String, Object>) claim;
      if ("columnRanges".equals(entry.get("id"))) {
        ranges = (Map<String, Object>) entry.get("detail");
      }
    }
    assertNotNull(ranges, "the manifest records no columnRanges claim");
    Path database = rebuildDatabase(document, "bench-db", tempDir);
    try (PageFile file = PageFile.open(database)) {
      DatabaseHeader header = readHeader(file);
      Catalog catalog = CatalogReader.read(file, header);
      StorageMetadata metadata = StorageMetadataReader.read(file, header, catalog);
      CatalogEntry person = catalog.tableByName("Person");
      CatalogEntry.PropertyCollection properties =
          ((CatalogEntry.NodeTablePayload) person.payload()).properties();
      StorageMetadata.TableStatsMetadata stats = null;
      for (StorageMetadata.NodeTableStorage storage : metadata.nodeTables()) {
        if (storage.tableId() == person.oid().value()) {
          stats = storage.stats();
        }
      }
      assertNotNull(stats);
      List<String> checked = new ArrayList<>();
      for (Object raw : (List<Object>) ranges.get("personRanges")) {
        Map<String, Object> range = (Map<String, Object>) raw;
        StorageMetadata.ColumnRange decoded =
            stats.ranges().get(columnOf(properties, String.valueOf(range.get("property"))));
        assertNotNull(decoded, String.valueOf(range.get("property")));
        assertEquals(
            Long.parseUnsignedLong(String.valueOf(range.get("minBits")), 16),
            Double.doubleToRawLongBits(decoded.min()),
            range.get("property") + " min");
        assertEquals(
            Long.parseUnsignedLong(String.valueOf(range.get("maxBits")), 16),
            Double.doubleToRawLongBits(decoded.max()),
            range.get("property") + " max");
        checked.add(String.valueOf(range.get("property")));
      }
      assertTrue(checked.containsAll(List.of("ID", "birthday")), checked.toString());
      for (CatalogEntry.PropertyDefinition definition : properties.definitions()) {
        if (definition.type().toString().startsWith("STRING")) {
          assertEquals(
              null,
              stats.ranges().get(properties.columnIdOf(definition.propertyId())),
              definition.name());
        }
      }
    }
  }

  private static int columnOf(CatalogEntry.PropertyCollection properties, String name) {
    for (CatalogEntry.PropertyDefinition definition : properties.definitions()) {
      if (definition.name().equals(name)) {
        return properties.columnIdOf(definition.propertyId());
      }
    }
    throw new AssertionError("Person has no property " + name);
  }

  @Test
  void decodedTableNamesAgreeWithTheCapturedNativeShowTables(@TempDir Path tempDir) {
    Map<String, Object> document = manifest();
    Map<String, Object> expectedSchema = (Map<String, Object>) document.get("expectedSchema");
    Map<String, Object> metadataFacts = (Map<String, Object>) expectedSchema.get("metadata");
    for (String name : List.of("bench-db", "bench-schema-only-db")) {
      Path database = rebuildDatabase(document, name, tempDir);
      List<String> nativeNames = capturedShowTablesNames(name);
      try (PageFile file = PageFile.open(database)) {
        Catalog catalog = CatalogReader.read(file, readHeader(file));
        List<String> decoded = new ArrayList<>();
        for (CatalogEntry entry : catalog.tables().entries()) {
          decoded.add(entry.name());
        }
        // The native CLI truncates long table listings with ellipsis rows, so the captured names
        // are a subset of the decoded catalog, not an equal-size set.
        for (String nativeName : nativeNames) {
          assertTrue(
              decoded.stream().anyMatch(n -> n.equalsIgnoreCase(nativeName)),
              name + ": " + nativeName + " missing from the decoded catalog");
        }
        Map<String, Object> facts = (Map<String, Object>) metadataFacts.get(name);
        assertEquals(
            ((Number) facts.get("numNodeTables")).longValue(), catalog.nodeTables().size(), name);
        assertEquals(
            ((Number) facts.get("numRelGroups")).longValue(), catalog.relGroups().size(), name);
        // The captured footer states the full tuple count even when the CLI truncates the rows:
        // "(31 tuples, 20 shown)". The decoded node + rel table count must equal it exactly.
        String captured =
            new String(
                Fixtures.bytes("catalog/" + name + "/native-show-tables.txt"),
                java.nio.charset.StandardCharsets.UTF_8);
        java.util.regex.Matcher tuples =
            java.util.regex.Pattern.compile("\\((\\d+) tuples").matcher(captured);
        assertTrue(tuples.find(), name + ": no tuple footer in the captured output");
        assertEquals(
            catalog.nodeTables().size() + catalog.relGroups().size(),
            Integer.parseInt(tuples.group(1)),
            name + ": decoded table count differs from the captured native tuple count");
      }
    }
  }

  @Test
  void decodedSchemaAgreesWithTheCapturedNativeTableInfo(@TempDir Path tempDir) {
    Map<String, Object> document = manifest();
    Path database = rebuildDatabase(document, "bench-db", tempDir);
    try (PageFile file = PageFile.open(database)) {
      Catalog catalog = CatalogReader.read(file, readHeader(file));
      assertNodeTableInfoCapture(
          catalog, "Person", captureText("catalog/bench-db/native-table-info-Person.txt"));
      assertNodeTableInfoCapture(
          catalog, "Place", captureText("catalog/bench-db/native-table-info-Place.txt"));
      assertRelTableInfoCapture(
          catalog, "knows", captureText("catalog/bench-db/native-table-info-knows.txt"));
      assertRelTableInfoCapture(
          catalog, "hasMember", captureText("catalog/bench-db/native-table-info-hasMember.txt"));
    }
  }

  /** Asserts one decoded node table against its captured native {@code table_info()} output. */
  private static void assertNodeTableInfoCapture(
      Catalog catalog, String tableName, String capture) {
    CatalogEntry entry = catalog.tableByName(tableName);
    assertNotNull(entry, tableName);
    CatalogEntry.NodeTablePayload payload = (CatalogEntry.NodeTablePayload) entry.payload();
    List<List<String>> data = pipeTableDataRows(capture);
    assertEquals(
        payload.properties().definitions().size(), data.size(), tableName + " property count");
    for (List<String> cells : data) {
      int propertyId = Integer.parseInt(cells.get(0));
      CatalogEntry.PropertyDefinition definition = definitionById(payload.properties(), propertyId);
      assertNotNull(definition, tableName + " property " + propertyId);
      assertEquals(cells.get(1), definition.name(), tableName + " property name");
      assertEquals(
          cells.get(2),
          definition.type().logicalName(),
          tableName + " property " + cells.get(1) + " type");
      assertEquals("NULL", cells.get(3), tableName + " property " + cells.get(1) + " default");
      assertEquals(
          Boolean.parseBoolean(cells.get(4)),
          CatalogNames.equal(definition.name(), payload.primaryKeyName()),
          tableName + " property " + cells.get(1) + " primary-key flag");
    }
    assertTrue(capture.contains("(" + data.size() + " tuple"), capture);
  }

  /**
   * Asserts one decoded relationship group against its captured native {@code table_info()} output.
   * The native CLI truncates the middle type column of wide rel tables, so this grounds the
   * property ids/names, the property count, and the recorded storage direction.
   */
  private static void assertRelTableInfoCapture(Catalog catalog, String tableName, String capture) {
    CatalogEntry entry = catalog.tableByName(tableName);
    assertNotNull(entry, tableName);
    CatalogEntry.RelGroupPayload payload = (CatalogEntry.RelGroupPayload) entry.payload();
    assertTrue(capture.contains("storage_direction"), capture);
    List<List<String>> data = pipeTableDataRows(capture);
    // Native table_info lists the user properties only; the implicit _ID property (property 0,
    // mapped to neighbor-ID column 1) never appears in captured output.
    long userProperties =
        payload.properties().definitions().stream()
            .filter(definition -> definition.propertyId() > 0)
            .count();
    assertEquals(userProperties, data.size(), tableName + " property count");
    String nativeDirection = "";
    for (List<String> cells : data) {
      int propertyId = Integer.parseInt(cells.get(0));
      CatalogEntry.PropertyDefinition definition = definitionById(payload.properties(), propertyId);
      assertNotNull(definition, tableName + " property " + propertyId);
      assertEquals(cells.get(1), definition.name(), tableName + " property name");
      nativeDirection = cells.get(cells.size() - 1);
    }
    assertEquals("both", nativeDirection, tableName + " native storage direction");
    assertEquals("BOTH", payload.storageDirectionName(), tableName + " decoded direction");
    assertTrue(capture.contains("(" + data.size() + " tuple"), capture);
  }

  private static CatalogEntry.PropertyDefinition definitionById(
      CatalogEntry.PropertyCollection properties, int propertyId) {
    for (CatalogEntry.PropertyDefinition definition : properties.definitions()) {
      if (definition.propertyId() == propertyId) {
        return definition;
      }
    }
    return null;
  }

  /** The data rows of one captured native pipe table (skipping the two header rows). */
  private static List<List<String>> pipeTableDataRows(String capture) {
    List<List<String>> rows = new ArrayList<>();
    for (String line : capture.split("\\R", -1)) {
      if (!line.startsWith("│")) {
        continue;
      }
      String[] cells = line.split("│");
      // Java split already drops the trailing empty after the closing │; the first cell is the
      // empty prefix before the opening │.
      List<String> row = new ArrayList<>();
      for (int i = 1; i < cells.length; i++) {
        row.add(cells[i].trim());
      }
      rows.add(row);
    }
    assertTrue(rows.size() >= 3, "capture table is too short to have data rows");
    return rows.subList(2, rows.size());
  }

  private static String captureText(String relativePath) {
    return new String(Fixtures.bytes(relativePath), java.nio.charset.StandardCharsets.UTF_8);
  }

  @Test
  void indexEntryPayloadsMatchTheirRecordedFacts(@TempDir Path tempDir) {
    Map<String, Object> document = manifest();
    Map<String, Object> expectedSchema = (Map<String, Object>) document.get("expectedSchema");
    Map<String, Object> indexFactsByDatabase = (Map<String, Object>) expectedSchema.get("indexes");
    for (Map.Entry<String, Object> databaseFacts : indexFactsByDatabase.entrySet()) {
      String name = databaseFacts.getKey();
      List<Object> recorded = (List<Object>) databaseFacts.getValue();
      Path database = rebuildDatabase(document, name, tempDir);
      try (PageFile file = PageFile.open(database)) {
        Catalog catalog = CatalogReader.read(file, readHeader(file));
        assertEquals(recorded.size(), catalog.indexes().entryCount(), name);
        for (Object item : recorded) {
          Map<String, Object> fact = (Map<String, Object>) item;
          CatalogEntry entry = catalog.indexes().entryByName(String.valueOf(fact.get("entryName")));
          assertNotNull(entry, name + " index entry " + fact.get("entryName"));
          assertEquals(CatalogEntryTags.INDEX, entry.nativeTag(), name);
          Map<String, Object> payloadFacts = (Map<String, Object>) fact.get("payload");
          CatalogEntry.IndexPayload payload = (CatalogEntry.IndexPayload) entry.payload();
          assertEquals(String.valueOf(payloadFacts.get("type")), payload.indexTypeName(), name);
          assertEquals(((Number) payloadFacts.get("tableID")).longValue(), payload.tableId(), name);
          assertEquals(String.valueOf(payloadFacts.get("indexName")), payload.indexName(), name);
          List<Object> propertyIds = (List<Object>) payloadFacts.get("propertyIDs");
          assertEquals(propertyIds.size(), payload.propertyIds().size(), name);
          for (int i = 0; i < propertyIds.size(); i++) {
            assertEquals(
                ((Number) propertyIds.get(i)).intValue(),
                payload.propertyIds().get(i),
                name + " property id " + i);
          }
          assertEquals(
              ((Number) payloadFacts.get("auxBufferSize")).longValue(),
              payload.auxBufferSize(),
              name);
        }
      }
    }
  }

  @Test
  void benchmarkTypeFramesCarryTheirValueSupportStatus(@TempDir Path tempDir) {
    Map<String, Object> document = manifest();
    Path database = rebuildDatabase(document, "bench-db", tempDir);
    try (PageFile file = PageFile.open(database)) {
      Catalog catalog = CatalogReader.read(file, readHeader(file));
      CatalogEntry.NodeTablePayload person =
          (CatalogEntry.NodeTablePayload) catalog.tableByName("Person").payload();
      // Only INT64 and STRING bodies materialize in the shared W0 value vocabulary; DATE and
      // TIMESTAMP frames report W0 value-unsupported, while column scans read the contract table.
      assertTrue(typeOf(person, "ID").isValueSupported());
      assertTrue(typeOf(person, "firstName").isValueSupported());
      assertFalse(typeOf(person, "birthday").isValueSupported());
      assertFalse(typeOf(person, "creationDate").isValueSupported());
      assertEquals("TIMESTAMP", typeOf(person, "creationDate").logicalName());
      // TIMESTAMP is a query-supported type of physical type INT64.
      assertEquals("INT64", typeOf(person, "creationDate").physicalName());
      assertEquals(
          io.github.semyonsinchenko.ladybug4j.common.contract.Types.TypeSupport.QUERY,
          typeOf(person, "creationDate").type().id().support());
    }
  }

  private static io.github.semyonsinchenko.ladybug4j.catalog.LogicalTypeFrame typeOf(
      CatalogEntry.NodeTablePayload payload, String propertyName) {
    for (CatalogEntry.PropertyDefinition definition : payload.properties().definitions()) {
      if (CatalogNames.equal(definition.name(), propertyName)) {
        return definition.type();
      }
    }
    throw new AssertionError("property missing: " + propertyName);
  }

  @Test
  void fixtureSequenceAndMacroEntriesCarryTheirNames(@TempDir Path tempDir) {
    Map<String, Object> document = manifest();
    Path database = rebuildDatabase(document, "bench-db", tempDir);
    try (PageFile file = PageFile.open(database)) {
      Catalog catalog = CatalogReader.read(file, readHeader(file));
      assertNotNull(catalog.sequences().entryByName("bench_seq"));
      assertNotNull(catalog.macros().entryByName("ADD_ONE"));
      // The functions set never serializes entries; its nextOID counts built-in registrations.
      assertEquals(0, catalog.functions().entryCount());
    }
  }

  @Test
  void negativeFixturesFailAtTheirRecordedStage(@TempDir Path tempDir) {
    Map<String, Object> document = manifest();
    List<Object> negatives = (List<Object>) document.get("negatives");
    List<String> seen = new ArrayList<>();
    for (Object item : negatives) {
      Map<String, Object> negative = (Map<String, Object>) item;
      String id = String.valueOf(negative.get("id"));
      String kind = String.valueOf(negative.get("kind"));
      seen.add(id);
      if (kind.equals("rename-probe")) {
        assertRenameProbeDecodes(document, negative, tempDir);
        continue;
      }
      Path database = rebuildMutatedDatabase(document, negative, tempDir);
      try (PageFile file = PageFile.open(database)) {
        DatabaseHeader header = readHeader(file);
        // A corrupt catalog must fail the catalog read; a corrupt metadata section fails the
        // metadata read against the decoded catalog.
        if (String.valueOf(negative.get("sourceSection")).equals("catalog")) {
          FormatException failure =
              assertThrows(FormatException.class, () -> CatalogReader.read(file, header), id);
          String expectedPart = NEGATIVE_MESSAGE_PARTS.get(id);
          if (expectedPart != null) {
            assertTrue(
                failure.getMessage().contains(expectedPart), id + ": " + failure.getMessage());
          }
        } else {
          Catalog catalog = CatalogReader.read(file, header);
          FormatException failure =
              assertThrows(
                  FormatException.class,
                  () -> StorageMetadataReader.read(file, header, catalog),
                  id);
          String expectedPart = NEGATIVE_MESSAGE_PARTS.get(id);
          if (expectedPart != null) {
            assertTrue(
                failure.getMessage().contains(expectedPart), id + ": " + failure.getMessage());
          }
        }
      }
    }
    // The spec requires every negative class to be covered.
    for (String required : NEGATIVE_MESSAGE_PARTS.keySet()) {
      assertTrue(
          seen.contains(required), "negative fixture missing from the manifest: " + required);
    }
  }

  private static void assertRenameProbeDecodes(
      Map<String, Object> document, Map<String, Object> negative, Path tempDir) {
    String id = String.valueOf(negative.get("id"));
    Path database = rebuildMutatedDatabase(document, negative, tempDir);
    try (PageFile file = PageFile.open(database)) {
      Catalog catalog = CatalogReader.read(file, readHeader(file));
      // The probe renamed one property with a case variant; the decode must succeed and expose
      // the new name (native case-insensitive comparison keeps it a valid schema).
      String mutated = mutatedFileName(negative);
      assertTrue(catalog.tables().entryCount() > 0, id);
      assertNotNull(catalog.tableByName("Person"), id + ": " + mutated);
    }
  }

  private static String mutatedFileName(Map<String, Object> negative) {
    return String.valueOf(negative.get("fixtureFile"));
  }

  @SuppressWarnings("unchecked")
  private static void assertCatalogSetsMatch(
      Map<String, Object> document, String name, Catalog catalog) {
    Map<String, Object> expectedSchema = (Map<String, Object>) document.get("expectedSchema");
    Map<String, Object> sets = (Map<String, Object>) expectedSchema.get("catalogSets");
    Map<String, Object> facts = (Map<String, Object>) sets.get(name);
    for (String setName : Catalog.SET_ORDER) {
      Map<String, Object> setFacts = (Map<String, Object>) facts.get(setName);
      var set = catalog.setByName(setName);
      assertEquals(
          u64Fact(setFacts.get("nextOID")), set.nextOid(), name + "/" + setName + " nextOID");
      assertEquals(
          ((Number) setFacts.get("entryCount")).longValue(),
          set.entryCount(),
          name + "/" + setName + " entryCount");
      Map<String, Object> kinds = (Map<String, Object>) setFacts.get("entryKinds");
      Map<Integer, Integer> actual = new LinkedHashMap<>();
      for (CatalogEntry entry : set.entries()) {
        actual.merge(entry.nativeTag(), 1, Integer::sum);
      }
      assertEquals(kinds.size(), actual.size(), name + "/" + setName + " kind histogram size");
      for (Map.Entry<String, Object> kind : kinds.entrySet()) {
        assertEquals(
            ((Number) kind.getValue()).longValue(),
            actual.getOrDefault(nativeTagName(kind.getKey()), 0).longValue(),
            name + "/" + setName + " kind " + kind.getKey());
      }
    }
  }

  /**
   * Reads one unsigned 64-bit fact from the manifest. Values above {@code 2^53} (the internal-set
   * boundary) are recorded as JSON strings because a double would lose the low bits.
   */
  private static long u64Fact(Object value) {
    if (value instanceof String text) {
      return Long.parseUnsignedLong(text);
    }
    if (value instanceof Number number) {
      return number.longValue();
    }
    throw new AssertionError("expected a numeric manifest fact: " + value);
  }

  private static int nativeTagName(String nativeName) {
    return switch (nativeName) {
      case "NODE_TABLE_ENTRY" -> CatalogEntryTags.NODE_TABLE;
      case "REL_GROUP_ENTRY" -> CatalogEntryTags.REL_GROUP;
      case "SCALAR_MACRO_ENTRY" -> CatalogEntryTags.SCALAR_MACRO;
      case "SEQUENCE_ENTRY" -> CatalogEntryTags.SEQUENCE;
      case "TYPE_ENTRY" -> CatalogEntryTags.TYPE;
      case "INDEX_ENTRY" -> CatalogEntryTags.INDEX;
      case "GRAPH_ENTRY" -> CatalogEntryTags.GRAPH;
      default -> throw new AssertionError("unexpected native kind in manifest: " + nativeName);
    };
  }

  @SuppressWarnings("unchecked")
  private static void assertTablesMatch(
      Map<String, Object> expectedSchema, String name, Catalog catalog) {
    List<Object> tables = (List<Object>) expectedSchema.get("tables");
    for (Object item : tables) {
      Map<String, Object> table = (Map<String, Object>) item;
      String tableName = String.valueOf(table.get("name"));
      CatalogEntry entry = catalog.tableByName(tableName);
      assertNotNull(entry, name + "/" + tableName);
      assertEquals(
          ((Number) table.get("oid")).longValue(),
          entry.oid().value(),
          name + "/" + tableName + " oid");
      CatalogEntry.PropertyCollection properties = entry.payload().properties();
      assertEquals(
          ((Number) table.get("nextColumnID")).longValue(),
          properties.nextColumnId(),
          name + "/" + tableName + " nextColumnID");
      assertEquals(
          ((Number) table.get("nextPropertyID")).longValue(),
          properties.nextPropertyId(),
          name + "/" + tableName + " nextPropertyID");
      List<Object> expectedProperties = (List<Object>) table.get("properties");
      assertEquals(
          expectedProperties.size(),
          properties.definitions().size(),
          name + "/" + tableName + " property count");
      for (int i = 0; i < expectedProperties.size(); i++) {
        Map<String, Object> expectedProperty = (Map<String, Object>) expectedProperties.get(i);
        CatalogEntry.PropertyDefinition actual = properties.definitions().get(i);
        assertEquals(
            ((Number) expectedProperty.get("id")).longValue(),
            actual.propertyId(),
            name + "/" + tableName + " property id");
        assertEquals(
            String.valueOf(expectedProperty.get("name")),
            actual.name(),
            name + "/" + tableName + " property name");
        assertTrue(
            actual.type().logicalName().equals(expectedProperty.get("logicalType")),
            name + "/" + tableName + " property " + actual.name() + " logical type");
        assertTrue(
            actual.type().physicalName().equals(expectedProperty.get("physicalType")),
            name + "/" + tableName + " property " + actual.name() + " physical type");
      }
      if (table.containsKey("primaryKey")) {
        CatalogEntry.NodeTablePayload nodePayload = (CatalogEntry.NodeTablePayload) entry.payload();
        assertEquals(
            String.valueOf(table.get("primaryKey")),
            nodePayload.primaryKeyName(),
            name + "/" + tableName + " primary key");
      }
      if (table.containsKey("relGroup")) {
        Map<String, Object> relFacts = (Map<String, Object>) table.get("relGroup");
        CatalogEntry.RelGroupPayload payload = (CatalogEntry.RelGroupPayload) entry.payload();
        assertEquals(
            ((Number) relFacts.get("storageDirection")).intValue(),
            payload.storageDirectionCode(),
            name + "/" + tableName + " direction");
        List<Object> innerInfos = (List<Object>) relFacts.get("innerInfos");
        assertEquals(
            innerInfos.size(),
            payload.relTableInfos().size(),
            name + "/" + tableName + " inner info count");
        for (int i = 0; i < innerInfos.size(); i++) {
          Map<String, Object> expectedInfo = (Map<String, Object>) innerInfos.get(i);
          CatalogEntry.RelTableInfo actualInfo = payload.relTableInfos().get(i);
          assertEquals(
              ((Number) expectedInfo.get("srcTableID")).longValue(),
              actualInfo.srcTableId(),
              name + "/" + tableName + " src");
          assertEquals(
              ((Number) expectedInfo.get("dstTableID")).longValue(),
              actualInfo.dstTableId(),
              name + "/" + tableName + " dst");
          assertEquals(
              ((Number) expectedInfo.get("oid")).longValue(),
              actualInfo.relTableOid(),
              name + "/" + tableName + " inner oid");
          assertEquals(
              ((Number) expectedInfo.get("srcMultiplicity")).intValue(),
              actualInfo.srcMultiplicityCode(),
              name + "/" + tableName + " src multiplicity");
          assertEquals(
              ((Number) expectedInfo.get("dstMultiplicity")).intValue(),
              actualInfo.dstMultiplicityCode(),
              name + "/" + tableName + " dst multiplicity");
        }
      }
    }
  }

  @SuppressWarnings("unchecked")
  private static void assertMetadataMatches(
      Map<String, Object> expectedSchema, String name, StorageMetadata metadata) {
    Map<String, Object> metadataFacts = (Map<String, Object>) expectedSchema.get("metadata");
    Map<String, Object> facts = (Map<String, Object>) metadataFacts.get(name);
    assertEquals(
        ((Number) facts.get("numNodeTables")).longValue(),
        metadata.nodeTables().size(),
        name + " node table count");
    assertEquals(
        ((Number) facts.get("numRelGroups")).longValue(),
        metadata.relGroups().size(),
        name + " rel group count");
    List<Object> nodeTables = (List<Object>) facts.get("nodeTables");
    for (Object item : nodeTables) {
      Map<String, Object> table = (Map<String, Object>) item;
      long tableId = ((Number) table.get("tableID")).longValue();
      StorageMetadata.NodeTableStorage storage = findNodeTable(metadata, tableId);
      assertNotNull(storage, name + " node table " + tableId);
      assertEquals(
          ((Number) table.get("numNodeGroups")).longValue(),
          storage.nodeGroups().size(),
          name + " node table " + tableId + " groups");
      assertEquals(
          ((Number) table.get("cardinality")).longValue(),
          storage.declaredCardinality(),
          name + " node table " + tableId + " cardinality");
      List<Object> indexInfos = (List<Object>) table.get("indexInfos");
      assertEquals(
          indexInfos.size(),
          storage.indexes().size(),
          name + " node table " + tableId + " index count");
      for (int i = 0; i < indexInfos.size(); i++) {
        Map<String, Object> expectedIndex = (Map<String, Object>) indexInfos.get(i);
        StorageMetadata.IndexStorageInfo actualIndex = storage.indexes().get(i);
        assertEquals(
            String.valueOf(expectedIndex.get("name")),
            actualIndex.name(),
            name + " node table " + tableId + " index name");
        assertEquals(
            String.valueOf(expectedIndex.get("type")),
            actualIndex.indexType(),
            name + " node table " + tableId + " index type");
        assertTrue(
            actualIndex.primary() == (Boolean) expectedIndex.get("isPrimary"),
            name + " node table " + tableId + " index primary");
        assertEquals(
            ((Number) expectedIndex.get("storageInfoSize")).longValue(),
            actualIndex.opaqueStorageBufferSize(),
            name + " node table " + tableId + " index storage size");
      }
    }
    List<Object> relGroups = (List<Object>) facts.get("relGroups");
    for (Object item : relGroups) {
      Map<String, Object> group = (Map<String, Object>) item;
      long groupId = ((Number) group.get("groupID")).longValue();
      StorageMetadata.RelGroupStorage storage = findRelGroup(metadata, groupId);
      assertNotNull(storage, name + " rel group " + groupId);
      List<Object> innerTables = (List<Object>) group.get("innerTables");
      assertEquals(
          innerTables.size(),
          storage.inners().size(),
          name + " rel group " + groupId + " inner count");
      for (int i = 0; i < innerTables.size(); i++) {
        Map<String, Object> expectedInner = (Map<String, Object>) innerTables.get(i);
        StorageMetadata.InnerRelStorage actualInner = storage.inners().get(i);
        assertEquals(
            ((Number) expectedInner.get("srcTableID")).longValue(),
            actualInner.srcTableId(),
            name + " rel group " + groupId + " src");
        assertEquals(
            ((Number) expectedInner.get("dstTableID")).longValue(),
            actualInner.dstTableId(),
            name + " rel group " + groupId + " dst");
        assertEquals(
            ((Number) expectedInner.get("oid")).longValue(),
            actualInner.relTableId(),
            name + " rel group " + groupId + " inner oid");
        assertEquals(
            ((Number) expectedInner.get("nextRelOffset")).longValue(),
            actualInner.nextRelOffset(),
            name + " rel group " + groupId + " next offset");
        StorageMetadata.RelDirectionStorage fwd = actualInner.direction(RelDirection.FWD);
        StorageMetadata.RelDirectionStorage bwd = actualInner.direction(RelDirection.BWD);
        assertEquals(
            ((Number) expectedInner.get("fwdNumNodeGroups")).longValue(),
            fwd == null ? 0 : fwd.nodeGroups().size(),
            name + " rel group " + groupId + " fwd groups");
        assertEquals(
            ((Number) expectedInner.get("bwdNumNodeGroups")).longValue(),
            bwd == null ? 0 : bwd.nodeGroups().size(),
            name + " rel group " + groupId + " bwd groups");
      }
    }
    List<Object> pageManager = (List<Object>) facts.get("pageManager");
    assertEquals(
        pageManager.size(),
        metadata.pageManagerFreeRanges().size(),
        name + " page-manager entry count");
  }

  private static StorageMetadata.NodeTableStorage findNodeTable(
      StorageMetadata metadata, long tableId) {
    return metadata.nodeTables().stream()
        .filter(t -> t.tableId() == tableId)
        .findFirst()
        .orElse(null);
  }

  private static StorageMetadata.RelGroupStorage findRelGroup(
      StorageMetadata metadata, long groupId) {
    return metadata.relGroups().stream()
        .filter(g -> g.groupId() == groupId)
        .findFirst()
        .orElse(null);
  }

  private static List<String> capturedShowTablesNames(String databaseName) {
    String captured =
        new String(
            Fixtures.bytes("catalog/" + databaseName + "/native-show-tables.txt"),
            java.nio.charset.StandardCharsets.UTF_8);
    List<String> names = new ArrayList<>();
    for (String line : captured.split("\\R", -1)) {
      // Rows look like: | 31 | organisationIsLocatedIn | REL | main(graph) | |
      if (!line.startsWith("│")) {
        continue;
      }
      String[] cells = line.split("│");
      if (cells.length < 4) {
        continue;
      }
      String id = cells[1].trim();
      String name = cells[2].trim();
      if (id.matches("[0-9]+") && !name.isEmpty()) {
        names.add(name);
      }
    }
    return names;
  }

  /** Rebuilds one fixture database file from the recorded header and extracted page ranges. */
  @SuppressWarnings("unchecked")
  private static Path rebuildDatabase(Map<String, Object> document, String name, Path tempDir) {
    Map<String, Object> databases = (Map<String, Object>) document.get("databases");
    Map<String, Object> database = (Map<String, Object>) databases.get(name);
    return rebuild((Map<String, Object>) database.get("header"), name, tempDir);
  }

  private static Path rebuildMutatedDatabase(
      Map<String, Object> document, Map<String, Object> negative, Path tempDir) {
    String fixtureFile = String.valueOf(negative.get("fixtureFile"));
    String section = String.valueOf(negative.get("sourceSection"));
    Map<String, Object> mutation = (Map<String, Object>) negative.get("mutation");
    long offset = ((Number) mutation.get("offset")).longValue();
    String relativeTo = String.valueOf(mutation.get("offsetRelativeTo"));
    byte[] mutatedSection = Fixtures.bytes("catalog/" + fixtureFile);
    // Rebuild the pristine database, then splice the mutated section in. All recorded negatives
    // mutate the bench-db bytes.
    String dbName = "bench-db";
    Path pristine = rebuildDatabase(document, dbName, tempDir);
    byte[] file;
    try {
      file = Files.readAllBytes(pristine);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    Map<String, Object> databases = (Map<String, Object>) document.get("databases");
    Map<String, Object> database = (Map<String, Object>) databases.get(dbName);
    Map<String, Object> header = (Map<String, Object>) database.get("header");
    int sectionStartPage =
        (int)
            (section.equals("catalog")
                ? ((Number) header.get("catalogStart")).longValue()
                : ((Number) header.get("metadataStart")).longValue());
    int spliceAt = sectionStartPage * NativeFormat.PAGE_SIZE + (int) offset;
    byte[] replacement =
        java.util.HexFormat.of().parseHex(String.valueOf(mutation.get("replacementBytes")));
    System.arraycopy(replacement, 0, file, spliceAt, replacement.length);
    return CatalogFixtures.write(file, mutatedFileFor(fixtureFile), tempDir);
  }

  private static String mutatedFileFor(String fixtureFile) {
    return fixtureFile.replace('/', '_');
  }

  private static Path rebuild(Map<String, Object> header, String name, Path tempDir) {
    return CatalogFixtures.rebuild(header, name, tempDir);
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
}
