package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies the committed CSR fixture manifest before any scan test consumes a database: oracle
 * provenance, per-file hashes, and the required-coverage checklist. A deliberately removed case
 * must be reported as missing, so a fixture corpus cannot silently shrink.
 */
class CsrFixtureManifestTest {

  private static final Set<String> REQUIRED_CASES =
      new LinkedHashSet<>(
          List.of(
              "empty-list",
              "single-list",
              "mixed-list",
              "degree-2047",
              "degree-2048",
              "degree-2049",
              "tail-list",
              "batch-spanning-list",
              "both-directions",
              "fwd-only-storage",
              "bwd-only-storage",
              "self-edge",
              "checkpointed-delete",
              "multi-node-group",
              "int64-property",
              "string-property",
              "timestamp-placeholder",
              "packed-csr-gap",
              "short-header",
              "constant-header",
              "bitpacked-header",
              "header-offset-negative",
              "header-length-negative",
              "data-row-negative",
              "data-column-negative",
              "page-range-negative",
              "header-count-negative"));

  /** Every required manifest case names at least one executable test that consumes it. */
  private static final Map<String, String> CONSUMED_BY =
      Map.ofEntries(
          Map.entry(
              "empty-list", "CsrScanDifferentialTest#zeroChildParentsAreOmittedFromThePackedBatch"),
          Map.entry("single-list", "CsrScanDifferentialTest#capturedOracleRowsMatchExpansion"),
          Map.entry(
              "mixed-list", "CsrScanDifferentialTest#degreeAndCountAreExactAndAgreeWithExpansion"),
          Map.entry(
              "degree-2047", "CsrScanDifferentialTest#fwdHighDegreeListsMatchReferenceExactly"),
          Map.entry(
              "degree-2048", "CsrScanDifferentialTest#fwdHighDegreeListsMatchReferenceExactly"),
          Map.entry(
              "degree-2049", "CsrScanDifferentialTest#fwdHighDegreeListsMatchReferenceExactly"),
          Map.entry(
              "tail-list", "CsrScanDifferentialTest#degreeAndCountAreExactAndAgreeWithExpansion"),
          Map.entry(
              "batch-spanning-list",
              "CsrScanDifferentialTest#fwdHighDegreeListsMatchReferenceExactly"),
          Map.entry(
              "both-directions", "CsrScanDifferentialTest#sameNodeSelfEdgeExpandsBothDirections"),
          Map.entry(
              "fwd-only-storage", "CsrScanDifferentialTest#fwdOnlyExpansionMatchesExpectedLists"),
          Map.entry(
              "bwd-only-storage", "SyntheticCsrTableTest#persistedDirectionVariantsAreHonored"),
          Map.entry("self-edge", "CsrScanDifferentialTest#sameNodeSelfEdgeExpandsBothDirections"),
          Map.entry(
              "checkpointed-delete",
              "CsrScanDifferentialTest#deletedExpansionMatchesExpectedLists"),
          Map.entry(
              "multi-node-group",
              "CsrScanDifferentialTest#multiNodeGroupExpansionPublishesOrderedParents"),
          Map.entry("int64-property", "CsrScanDifferentialTest#capturedOracleRowsMatchExpansion"),
          Map.entry("string-property", "CsrScanDifferentialTest#capturedOracleRowsMatchExpansion"),
          Map.entry(
              "timestamp-placeholder",
              "CsrScanDifferentialTest#timestampPropertyIsRejectedBeforePages"),
          Map.entry(
              "packed-csr-gap", "CsrScanDifferentialTest#fwdHighDegreeListsMatchReferenceExactly"),
          Map.entry("short-header", "CsrScanDifferentialTest#shortHeaderTailNodesAreEmpty"),
          Map.entry("constant-header", "SyntheticCsrTableTest#supportedHeaderAndDataCodecsDecode"),
          Map.entry("bitpacked-header", "SyntheticCsrTableTest#supportedHeaderAndDataCodecsDecode"),
          Map.entry(
              "header-offset-negative", "CsrNegativeTest#eachMutatedFixtureFailsBeforePublication"),
          Map.entry(
              "header-length-negative", "CsrNegativeTest#eachMutatedFixtureFailsBeforePublication"),
          Map.entry(
              "data-row-negative", "CsrNegativeTest#eachMutatedFixtureFailsBeforePublication"),
          Map.entry(
              "data-column-negative", "CsrNegativeTest#eachMutatedFixtureFailsBeforePublication"),
          Map.entry(
              "page-range-negative", "CsrNegativeTest#eachMutatedFixtureFailsBeforePublication"),
          Map.entry(
              "header-count-negative", "CsrNegativeTest#eachMutatedFixtureFailsBeforePublication"));

  @Test
  void everyRequiredCaseNamesAnExistingConsumingTest() throws Exception {
    assertEquals(REQUIRED_CASES, CONSUMED_BY.keySet());
    String packageName = CsrFixtureManifestTest.class.getPackageName();
    for (Map.Entry<String, String> entry : CONSUMED_BY.entrySet()) {
      String[] reference = entry.getValue().split("#");
      assertEquals(2, reference.length, entry.getKey());
      Class<?> testClass = Class.forName(packageName + "." + reference[0]);
      boolean found =
          java.util.Arrays.stream(testClass.getDeclaredMethods())
              .anyMatch(method -> method.getName().equals(reference[1]));
      assertTrue(found, "missing consuming test " + entry.getValue());
    }
  }

  @SuppressWarnings("unchecked")
  @Test
  void manifestProvenanceHashesAndCoverageAreComplete() throws Exception {
    Map<String, Object> manifest = (Map<String, Object>) CsrFixtures.manifest();
    assertEquals("ladybug4j.csr-scan-fixture-manifest/1", manifest.get("schema"));
    Map<String, Object> target = (Map<String, Object>) manifest.get("target");
    assertEquals("v0.22.1", target.get("tag"));
    assertEquals("linux-x86_64", target.get("platform"));
    assertEquals(49, ((Number) target.get("storageVersion")).intValue());
    Map<String, Object> oracle = (Map<String, Object>) manifest.get("oracle");
    assertEquals(
        "https://github.com/LadybugDB/ladybug/releases/download/v0.22.1/"
            + "lbug_cli-linux-x86_64.tar.gz",
        oracle.get("assetUrl"));
    assertEquals(
        "554b279fd8dbab84451761beff803590235436d424bfdc54c216e27005195050",
        oracle.get("assetSha256"));
    assertEquals("linux-x86_64", oracle.get("platform"));

    Map<String, Object> files = (Map<String, Object>) manifest.get("files");
    assertFalse(files.isEmpty());
    for (String consumed :
        List.of(
            "csr-scan-db/csr-scan-db",
            "csr-direction-db/csr-direction-db",
            "csr-deletes-db/csr-deletes-db")) {
      assertTrue(files.containsKey(consumed), "manifest omits consumed fixture " + consumed);
    }
    for (Map.Entry<String, Object> entry : files.entrySet()) {
      CsrFixtures.verifyManifestEntry(entry.getKey(), CsrFixtures.root().resolve(entry.getKey()));
    }

    Map<String, Object> coverage = (Map<String, Object>) manifest.get("coverage");
    List<Map<String, Object>> checks = (List<Map<String, Object>>) coverage.get("checks");
    Set<String> present = new LinkedHashSet<>();
    for (Map<String, Object> check : checks) {
      if (Boolean.TRUE.equals(check.get("present"))) {
        present.add((String) check.get("case"));
      }
    }
    assertEquals(REQUIRED_CASES, present);
    assertEquals(List.of(), missingCases(checks), "manifest carries every required case");

    List<Map<String, Object>> damaged = new ArrayList<>(checks);
    damaged.removeIf(check -> "degree-2049".equals(check.get("case")));
    assertEquals(
        List.of("degree-2049"),
        missingCases(damaged),
        "a removed fixture case must fail coverage before any scan runs");
  }

  /**
   * The change-113 {@code graphValues} section: the same released shell as the CSR databases, the
   * released {@code liblbug} for Arrow schemas, the table list and build statements, and the {@code
   * graph-values-db/queries.json} index the main and Python tests read agrees with the manifest's
   * captures, refusals and schemas.
   */
  @SuppressWarnings("unchecked")
  @Test
  void graphValuesSectionAgreesWithItsOraclesAndQueryIndex() {
    Map<String, Object> manifest = (Map<String, Object>) CsrFixtures.manifest();
    Map<String, Object> oracle = (Map<String, Object>) manifest.get("oracle");
    Map<String, Object> graph = (Map<String, Object>) manifest.get("graphValues");
    assertNotNull(graph, "manifest has a graphValues section");

    Map<String, Object> shell = (Map<String, Object>) graph.get("oracle");
    for (String key : List.of("assetUrl", "assetSha256", "reportedVersion", "platform")) {
      assertEquals(oracle.get(key), shell.get(key), "graphValues.oracle." + key);
    }
    Map<String, Object> arrow = (Map<String, Object>) graph.get("arrowOracle");
    assertEquals("liblbug-linux-x86_64.tar.gz", arrow.get("asset"));
    assertEquals(
        "https://github.com/LadybugDB/ladybug/releases/download/v0.22.1/"
            + "liblbug-linux-x86_64.tar.gz",
        arrow.get("assetUrl"));
    assertTrue(((String) arrow.get("assetSha256")).matches("[0-9a-f]{64}"), arrow.toString());
    assertEquals("0.22.1", arrow.get("reportedVersion"));

    Map<String, Object> files = (Map<String, Object>) manifest.get("files");
    String database = (String) graph.get("database");
    assertEquals("graph-values-db/graph-values-db", database);
    assertEquals(
        ((Map<String, Object>) files.get(database)).get("sha256"), graph.get("databaseSha256"));

    Map<String, Object> tables = (Map<String, Object>) graph.get("tables");
    assertEquals(
        List.of("P", "Q", "M", "T", "KNOWS", "LIKES", "TAGGED", "S", "RATED", "FOLLOWS"),
        new ArrayList<>(tables.keySet()));
    List<Map<String, Object>> sessions = (List<Map<String, Object>>) graph.get("sessions");
    assertEquals(1, sessions.size());
    List<String> statements = (List<String>) sessions.get(0).get("statements");
    for (String table : tables.keySet()) {
      String kind = ((Map<String, Object>) tables.get(table)).containsKey("pairs") ? "REL" : "NODE";
      assertTrue(
          statements.stream()
              .anyMatch(s -> s.startsWith("CREATE " + kind + " TABLE " + table + "(")),
          "build creates " + table);
      assertTrue(
          statements.stream().anyMatch(s -> s.startsWith("COPY " + table + " FROM '<")),
          "build copies " + table + " from a placeholder path");
    }
    // S and RATED, then FOLLOWS, come last, so the earlier tables keep their table IDs.
    int tagged = indexOfPrefix(statements, "CREATE REL TABLE TAGGED(");
    assertTrue(tagged < indexOfPrefix(statements, "CREATE NODE TABLE S("));
    assertTrue(tagged < indexOfPrefix(statements, "CREATE REL TABLE RATED("));
    assertTrue(
        indexOfPrefix(statements, "CREATE REL TABLE RATED(")
            < indexOfPrefix(statements, "CREATE REL TABLE FOLLOWS("));
    assertTrue(statements.stream().noneMatch(s -> s.contains("/")), "no build-time path");

    Map<String, Object> index =
        (Map<String, Object>)
            NodeScanFixtures.MiniJson.parse(
                CsrFixtures.root().resolve("graph-values-db/queries.json"));
    List<Map<String, Object>> captures = (List<Map<String, Object>>) graph.get("captures");
    List<Map<String, Object>> indexed = (List<Map<String, Object>>) index.get("captures");
    assertEquals(captures.size(), indexed.size());
    for (int i = 0; i < captures.size(); i++) {
      Map<String, Object> capture = captures.get(i);
      for (String key : List.of("label", "statement", "expectedRowsFile")) {
        assertEquals(capture.get(key), indexed.get(i).get(key), "capture " + i + " " + key);
      }
      for (String key : List.of("rawFile", "normalizedFile", "expectedRowsFile")) {
        assertTrue(files.containsKey((String) capture.get(key)), capture.get(key) + " hashed");
      }
    }
    assertTrue(
        captures.stream()
            .map(capture -> capture.get("label"))
            .toList()
            .containsAll(List.of("node-p", "rel-knows", "node-s", "rel-rated")));
    assertEquals(graph.get("refusals"), index.get("refusals"));
    assertEquals(graph.get("arrowSchemas"), index.get("arrowSchemas"));
    for (Map<String, Object> schema : (List<Map<String, Object>>) graph.get("arrowSchemas")) {
      assertTrue(files.containsKey((String) schema.get("file")), schema.get("file") + " hashed");
    }
    assertTrue(files.containsKey("graph-values-db/queries.json"));
  }

  private static int indexOfPrefix(List<String> statements, String prefix) {
    for (int i = 0; i < statements.size(); i++) {
      if (statements.get(i).startsWith(prefix)) {
        return i;
      }
    }
    throw new AssertionError("no statement " + prefix);
  }

  @Test
  void hashMismatchIsRejected(@TempDir Path tempDir) throws Exception {
    Map<String, Object> manifest = (Map<String, Object>) CsrFixtures.manifest();
    Map<String, Object> files = (Map<String, Object>) manifest.get("files");
    String name = "csr-scan-db/csr-scan-db";
    byte[] bytes = Files.readAllBytes(CsrFixtures.root().resolve(name));
    bytes[bytes.length / 2] ^= 1;
    Path mutated = tempDir.resolve("mutated-db");
    Files.write(mutated, bytes);
    AssertionError failure =
        assertThrows(AssertionError.class, () -> CsrFixtures.verifyManifestEntry(name, mutated));
    assertTrue(failure.getMessage().contains("hash mismatch"));
    assertThrows(AssertionError.class, () -> CsrFixtures.openPath(mutated, "knows", name));
  }

  private static List<String> missingCases(List<Map<String, Object>> checks) {
    Set<String> present = new LinkedHashSet<>();
    for (Map<String, Object> check : checks) {
      if (Boolean.TRUE.equals(check.get("present"))) {
        present.add((String) check.get("case"));
      }
    }
    List<String> missing = new ArrayList<>();
    for (String required : REQUIRED_CASES) {
      if (!present.contains(required)) {
        missing.add(required);
      }
    }
    return missing;
  }

  @SuppressWarnings("unchecked")
  @Test
  void negativeFixturesRecordDeterministicMutations() {
    Map<String, Object> manifest = (Map<String, Object>) CsrFixtures.manifest();
    List<Map<String, Object>> negatives = (List<Map<String, Object>>) manifest.get("negatives");
    assertEquals(7, negatives.size());
    for (Map<String, Object> negative : negatives) {
      assertNotNull(negative.get("expectedViolation"));
      assertNotNull(negative.get("reproduced"));
      assertNotNull(negative.get("sha256"));
      assertFalse(((List<Object>) negative.get("mutations")).isEmpty());
    }
  }
}
