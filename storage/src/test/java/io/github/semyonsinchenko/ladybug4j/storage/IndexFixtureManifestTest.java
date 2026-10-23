package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Fails before index tests when fixture provenance, hashes, or required cases are incomplete. */
class IndexFixtureManifestTest {

  @Test
  void manifestProvenanceHashesAndCoverageAreComplete() {
    IndexFixtures.verifyManifest();
    Map<String, Object> manifest = IndexFixtures.manifest();
    assertEquals("ladybug4j.index-fixture-manifest/1", manifest.get("schema"));
    Map<String, Object> oracle = IndexFixtures.asMap(manifest.get("oracle"));
    assertEquals(
        "https://github.com/LadybugDB/ladybug/releases/download/v0.21.1/lbug_cli-linux-x86_64.tar.gz",
        oracle.get("assetUrl"));
    assertEquals(
        "4c33bfaba2c0f835bdfb3fd518585c9515d9e1ab53d942452c1e2e71945dacac",
        oracle.get("assetSha256"));
    Map<String, Object> required = IndexFixtures.asMap(manifest.get("requiredCases"));
    for (String name :
        List.of(
            "hashEmpty",
            "hashSingle",
            "hashMultiSlot",
            "hashChained",
            "artSingleNode",
            "artMultiNode",
            "duplicateKeys",
            "fixedWidthKey",
            "dateKey",
            "stringKey",
            "minKey",
            "maxKey",
            "corruptNegatives")) {
      assertEquals(Boolean.TRUE, required.get(name), name);
    }
    assertFalse(IndexFixtures.asList(manifest.get("oracleCaptures")).isEmpty());
    assertFalse(IndexFixtures.asList(manifest.get("negatives")).isEmpty());
    for (Object raw : IndexFixtures.asList(manifest.get("negatives"))) {
      Map<String, Object> negative = IndexFixtures.asMap(raw);
      assertTrue(
          IndexFixtures.readBytes(IndexFixtures.negative(String.valueOf(negative.get("name"))))
                  .length
              > 0);
    }
  }
}
