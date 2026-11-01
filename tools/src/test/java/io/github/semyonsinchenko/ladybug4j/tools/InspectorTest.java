package io.github.semyonsinchenko.ladybug4j.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.storage.FormatInspector;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class InspectorTest {

  private static final String EXPECTED_JSON =
"""
{
  "compatibilityLevel": "F0",
  "nativeTag": "v0.22.1",
  "storageVersion": 49,
  "headerFormatVersion": 2,
  "databaseId": "9161d910-b29b-4756-9ef9-51a03e15939f",
  "fileSizeBytes": 81920,
  "pageSize": 4096,
  "filePageCount": 20,
  "dataFileNumPages": 20,
  "deliveredScope": "F1 catalog/metadata slice on F0: version-49 catalog sets, storage metadata, and page ranges decode; column payloads, index content, WAL replay, and queries stay unsupported",
  "opaqueRanges": [
    {"role": "catalog", "startPageIdx": 17, "numPages": 1, "decoded": true, "consumedBytes": 449, "unverifiedTailBytes": 3647},
    {"role": "metadata", "startPageIdx": 18, "numPages": 2, "decoded": true, "consumedBytes": 704, "unverifiedTailBytes": 7488}
  ]
  ,"catalog": {
    "sets": [
      {"name": "tables", "nextOid": "1", "internal": false, "entryCount": 1, "entries": [{"tag": 0, "kind": "TABLE", "name": "Person", "oid": "0", "hasParent": false, "offset": 16, "support": "metadata decoded; column payloads are later-stage scope", "nodeTable": {"primaryKey": "name", "storage": "", "storageFormat": "NONE", "csr": false, "nextColumnId": 2, "nextPropertyId": 2, "partitioned": false, "partitionChild": false, "properties": [{"name": "name", "type": "STRING(STRING)", "category": "INTERNAL", "valueSupported": true, "propertyId": 0, "columnId": 0, "default": "NULL"}, {"name": "age", "type": "INT64(INT64)", "category": "INTERNAL", "valueSupported": true, "propertyId": 1, "columnId": 1, "default": "NULL"}]}}]},
      {"name": "sequences", "nextOid": "0", "internal": false, "entryCount": 0, "entries": []},
      {"name": "functions", "nextOid": "280", "internal": false, "entryCount": 0, "entries": []},
      {"name": "types", "nextOid": "1", "internal": false, "entryCount": 1, "entries": [{"tag": 41, "kind": "TYPE", "name": "JSON", "oid": "0", "hasParent": false, "offset": 303, "support": "type entry decoded; user-defined type semantics are placeholders", "type": "JSON(JSON)", "category": "INTERNAL", "valueSupported": false}]},
      {"name": "indexes", "nextOid": "0", "internal": false, "entryCount": 0, "entries": []},
      {"name": "macros", "nextOid": "0", "internal": false, "entryCount": 0, "entries": []},
      {"name": "internalTables", "nextOid": "9223372036854775808", "internal": true, "entryCount": 0, "entries": []},
      {"name": "internalSequences", "nextOid": "9223372036854775808", "internal": true, "entryCount": 0, "entries": []},
      {"name": "internalFunctions", "nextOid": "9223372036854775808", "internal": true, "entryCount": 0, "entries": []},
      {"name": "graphs", "nextOid": "1", "internal": false, "entryCount": 1, "entries": [{"tag": 50, "kind": "GRAPH", "name": "Person", "oid": "0", "hasParent": false, "offset": 424, "support": "graph entry decoded; graph queries are later-stage scope", "graph": {"isAnyGraph": false}}]}]
  }
  ,"storageMetadata": {
    "nodeTables": [
      {"tableId": "0", "source": "page 18 offset 8", "nodeGroupCount": 1, "cardinality": 3, "columnStatCount": 2, "columnChunks": [{"group": 0, "chunk": 0, "type": "STRING(STRING)", "startPageIdx": 4294967295, "numPages": 0, "numValues": 3, "compression": "UNCOMPRESSED", "source": "page 18 offset 52"}, {"group": 0, "chunk": 1, "type": "INT64(INT64)", "startPageIdx": 4, "numPages": 1, "numValues": 3, "compression": "INTEGER_BITPACKING", "source": "page 18 offset 326"}], "indexes": [{"name": "_PK", "indexType": "HASH", "columnIds": [0], "keyDataTypeCodes": [20], "primary": true, "builtin": true, "opaqueStorageBufferSize": 8}]}
    ],
    "relGroups": [
    ],
    "pageManager": {"freeRangeCount": 0, "consumedAsOpaqueTail": true}}
  ,"nodeScan": {
    "scope": "node columns of clean v0.22.1 files: INT64/DATE/BOOL/STRING plus other fixed-width bodies under uncompressed, constant, integer bit-packing, and boolean bit-packing codecs; no writes, CSR rows, local storage, nested columns, or index content",
    "tables": [
      {"tableName": "Person", "nodeGroups": 1, "rows": 3, "columnCodecs": ["0:CONSTANT/UNCOMPRESSED", "1:CONSTANT/INTEGER_BITPACKING"]}
    ]
  }
  ,"csrScan": {
    "scope": "directional CSR relationship metadata of clean v0.22.1 files: stored directions, node-group and header geometry, data rows, and per-column codec sets; data pages, writes, recovery, and query execution are not inspected",
    "supportStatus": "IMPLEMENTED",
    "groups": []
  }
  ,"indexes": {
    "scope": "index declarations and bounded storage info of clean v0.22.1 files: key types, storage entries/page ranges, tree sizes, planned capabilities, planned/effective access modes, and unsupported reasons; no hash slot or ART tree page is decoded",
    "indexes": [
      {"tableName": "Person", "indexName": "_PK", "indexType": "HASH", "keyType": "STRING", "primary": true, "storageForm": "HASH", "storageInfoBytes": 8, "treeSize": 0, "storageEntries": [{"component": "hash_index_headers", "startPageIdx": 11, "numPages": 2, "sizeBytes": 8192}, {"component": "string_overflow_header", "startPageIdx": 16, "numPages": 1, "sizeBytes": 4096}], "capability": "I0", "plannedMode": "REBUILT", "accessMode": "SCAN", "accessReason": "native STRING hash overflow layout is not established; rebuilt from committed node scan", "unsupportedReason": ""}
    ]
  }
}
""";
  ;

  private record Output(int exit, String out, String err) {}

  private static Output run(String... args) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    int exit =
        Inspector.run(
            args,
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8));
    return new Output(
        exit, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
  }

  @Test
  void jsonRenderingIsStableAndComplete(@TempDir Path tempDir) {
    Path copy = Fixtures.copy("databases/fixture-db", tempDir);
    Output first = run(copy.toString(), "--json");
    Output second = run(copy.toString(), "--json");
    assertEquals(0, first.exit());
    assertEquals(first.out(), second.out());
    // The full document is pinned, field for field, in deterministic order.
    assertEquals(EXPECTED_JSON, first.out());
  }

  @Test
  void humanRenderingCarriesTheSameFacts(@TempDir Path tempDir) {
    Path copy = Fixtures.copy("databases/fixture-db-multi", tempDir);
    Output result = run(copy.toString());
    assertEquals(0, result.exit());
    assertTrue(result.out().contains("compatibility:      F0"));
    assertTrue(result.out().contains("storage version:    49"));
    assertTrue(result.out().contains("database id:"));
    assertTrue(result.out().contains("file pages:         44"));
    assertTrue(result.out().contains("catalog pages 41..41 (decoded)"));
    assertTrue(result.out().contains("metadata pages 42..43 (decoded)"));
    assertTrue(result.out().contains("catalog sets:       tables=2, sequences=0, functions=0"));
    assertTrue(result.out().contains("storage metadata:   node tables=1, rel groups=1"));
    assertTrue(result.out().contains("csr scan:"));
    assertTrue(result.out().contains(FormatInspector.F1_METADATA_SCOPE));
  }

  @Test
  void humanIndexSectionCarriesStorageEntriesAndPageRanges() throws Exception {
    requireIndexDatabaseMatchesManifest();
    Output result = run(Fixtures.path("indexes/index-db").toString());
    assertEquals(0, result.exit(), result.err());
    assertTrue(result.out().contains("indexes:"));
    assertTrue(result.out().contains("Person._PK"));
    assertTrue(result.out().contains("hash_index_headers "));
    assertTrue(result.out().contains("Person.personBirthday"));
    assertTrue(result.out().contains("tree "));
    assertTrue(result.out().contains(" B)"));
  }

  /** The index fixture is consumed only when its bytes match the manifest hash. */
  private static void requireIndexDatabaseMatchesManifest() throws Exception {
    String manifest = Files.readString(Fixtures.path("indexes/index-manifest.json"));
    java.util.regex.Matcher matcher =
        java.util.regex.Pattern.compile(
                "\"dbFile\"\\s*:\\s*\\{[^}]*\"sha256\"\\s*:\\s*\"([0-9a-f]{64})\"")
            .matcher(manifest);
    assertTrue(matcher.find(), "index manifest records no database hash");
    byte[] digest = MessageDigest.getInstance("SHA-256").digest(Fixtures.bytes("indexes/index-db"));
    assertEquals(matcher.group(1), java.util.HexFormat.of().formatHex(digest));
  }

  @Test
  void populatedCsrSectionRendersInJsonAndHuman() {
    Path db = Fixtures.path("csr-scan/csr-scan-db/csr-scan-db");
    Output json = run(db.toString(), "--json");
    assertEquals(0, json.exit(), json.err());
    assertTrue(json.out().contains("\"csrScan\": {"));
    assertTrue(json.out().contains("\"groupName\": \"knows\""));
    assertTrue(json.out().contains("\"direction\": \"fwd\""));
    assertTrue(json.out().contains("\"direction\": \"bwd\""));
    assertTrue(json.out().contains("\"headerValues\": "));
    assertTrue(json.out().contains("\"dataRows\": "));
    assertTrue(json.out().contains("\"columnCodecs\": ["));

    Output human = run(db.toString());
    assertEquals(0, human.exit(), human.err());
    assertTrue(human.out().contains("group knows"));
    assertTrue(human.out().contains("fwd: node groups"));
    assertTrue(human.out().contains("bwd: node groups"));
  }

  @Test
  void absentRangesRenderAsNoOpaquePayloads() {
    var report =
        new FormatInspector.Report(
            "F0",
            "v0.22.1",
            49,
            2,
            "id",
            4096,
            4096,
            1,
            1,
            FormatInspector.F0_ONLY_SCOPE,
            java.util.List.of(),
            null,
            null,
            null,
            null,
            null);
    assertTrue(report.deliveredScope().contains("F0"));
    assertTrue(Inspector.Json.render(report).contains("\"opaqueRanges\": [\n  ]"));
    assertTrue(Inspector.Human.render(report).contains("opaque ranges:      none"));
  }

  @Test
  void failuresRenderDeterministicallyForBothPresentations(@TempDir Path tempDir) {
    Path corrupt = Fixtures.copy("header/corrupt-magic.bin", tempDir);
    Output human = run(corrupt.toString());
    assertEquals(1, human.exit());
    assertEquals(
        "inspect: invalid-format: file does not start with the LBUG magic bytes\n", human.err());
    assertTrue(human.out().isEmpty());
    Output json = run(corrupt.toString(), "--json");
    assertEquals(1, json.exit());
    assertEquals(
        "{\"error\": {\"kind\": \"invalid-format\", \"message\": "
            + "\"file does not start with the LBUG magic bytes\"}}\n",
        json.err());
  }

  @Test
  void unsupportedVersionIsReportedAsItsOwnKind(@TempDir Path tempDir) {
    Path v48 = Fixtures.copy("header/storage-version-48.bin", tempDir);
    Output json = run(v48.toString(), "--json");
    assertEquals(1, json.exit());
    assertTrue(json.err().contains("\"kind\": \"unsupported-format\""), json.err());
    assertTrue(json.err().contains("storage version 48"));
  }

  @Test
  void usageErrorsExitTwoWithoutInspecting(@TempDir Path tempDir) {
    assertEquals(2, run().exit());
    assertEquals(2, run("--bogus", "x").exit());
    assertEquals(2, run(tempDir.toString(), tempDir.toString()).exit());
    Output jsonUsage = run("--json");
    assertEquals(2, jsonUsage.exit());
    assertTrue(jsonUsage.err().startsWith("{\"error\": {\"kind\": \"usage\""));
  }

  @Test
  void inspectionNeverModifiesTheInspectedCopy(@TempDir Path tempDir) throws Exception {
    MessageDigest digest = MessageDigest.getInstance("SHA-256");
    for (String fixture :
        new String[] {
          "databases/fixture-db",
          "databases/fixture-db-multi",
          "header/storage-version-48.bin",
          "header/corrupt-magic.bin"
        }) {
      Path copy = Fixtures.copy(fixture, tempDir);
      byte[] before = Files.readAllBytes(copy);
      run(copy.toString(), "--json");
      assertTrue(
          java.util.Arrays.equals(before, Files.readAllBytes(copy)),
          fixture + " changed under inspection");
      assertEquals(
          MessageDigest.getInstance("SHA-256").digest(before).length, digest.digest(before).length);
    }
  }

  @Test
  void inspectorContractIsRegisteredAsPartial() {
    assertEquals("LBJ-tools-inspector", ToolsContracts.INSPECTOR.diagnosticId());
    assertTrue(ToolsContracts.INSPECTOR.supportedScope().contains("F0"));
  }
}
