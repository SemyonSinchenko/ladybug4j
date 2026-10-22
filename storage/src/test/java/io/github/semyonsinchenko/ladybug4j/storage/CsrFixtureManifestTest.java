package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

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

  @SuppressWarnings("unchecked")
  @Test
  void manifestProvenanceHashesAndCoverageAreComplete() throws Exception {
    Map<String, Object> manifest = (Map<String, Object>) CsrFixtures.manifest();
    assertEquals("ladybug4j.csr-scan-fixture-manifest/1", manifest.get("schema"));
    Map<String, Object> target = (Map<String, Object>) manifest.get("target");
    assertEquals("v0.21.1", target.get("tag"));
    assertEquals(47, ((Number) target.get("storageVersion")).intValue());
    Map<String, Object> oracle = (Map<String, Object>) manifest.get("oracle");
    assertEquals(
        "https://github.com/LadybugDB/ladybug/releases/download/v0.21.1/"
            + "lbug_cli-linux-x86_64.tar.gz",
        oracle.get("assetUrl"));
    assertEquals(
        "4c33bfaba2c0f835bdfb3fd518585c9515d9e1ab53d942452c1e2e71945dacac",
        oracle.get("assetSha256"));

    Map<String, Object> files = (Map<String, Object>) manifest.get("files");
    assertFalse(files.isEmpty());
    for (Map.Entry<String, Object> entry : files.entrySet()) {
      Path path = CsrFixtures.root().resolve(entry.getKey());
      assertTrue(Files.isRegularFile(path), "missing fixture " + entry.getKey());
      Map<String, Object> expected = (Map<String, Object>) entry.getValue();
      assertEquals(
          expected.get("sha256"), CsrFixtures.sha256(path), "hash mismatch for " + entry.getKey());
      assertEquals(
          ((Number) expected.get("size")).longValue(),
          Files.size(path),
          "size mismatch for " + entry.getKey());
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
