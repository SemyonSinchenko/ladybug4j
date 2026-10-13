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
        "nativeTag": "v0.21.1",
        "storageVersion": 47,
        "headerFormatVersion": 2,
        "databaseId": "4e791bef-4e18-44ab-8dc6-94365d4c0a01",
        "fileSizeBytes": 81920,
        "pageSize": 4096,
        "filePageCount": 20,
        "dataFileNumPages": 20,
        "opaqueRanges": [
          {"role": "catalog", "startPageIdx": 17, "numPages": 1, "decoded": false},
          {"role": "metadata", "startPageIdx": 18, "numPages": 2, "decoded": false}
        ]
      }
      """;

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
    assertTrue(result.out().contains("storage version:    47"));
    assertTrue(result.out().contains("database id:"));
    assertTrue(result.out().contains("file pages:         44"));
    assertTrue(result.out().contains("catalog pages 41..41 (undecoded, outside F0 scope)"));
    assertTrue(result.out().contains("metadata pages 42..43 (undecoded, outside F0 scope)"));
  }

  @Test
  void absentRangesRenderAsNoOpaquePayloads() {
    var report =
        new FormatInspector.Report(
            "F0", "v0.21.1", 47, 2, "id", 4096, 4096, 1, 1, java.util.List.of());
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
