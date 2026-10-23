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
    assertEquals("v0.21.1", target.get("tag"));
    assertEquals("linux-x86_64", target.get("platform"));
    assertEquals(47, ((Number) target.get("storageVersion")).intValue());
    Map<String, Object> oracle = (Map<String, Object>) manifest.get("oracle");
    assertEquals(
        "https://github.com/LadybugDB/ladybug/releases/download/v0.21.1/"
            + "lbug_cli-linux-x86_64.tar.gz",
        oracle.get("assetUrl"));
    assertEquals(
        "4c33bfaba2c0f835bdfb3fd518585c9515d9e1ab53d942452c1e2e71945dacac",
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
