package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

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
    assertEquals("linux x86_64", IndexFixtures.asMap(manifest.get("target")).get("platform"));
    Map<String, Object> required = IndexFixtures.asMap(manifest.get("requiredCases"));
    for (String name : IndexFixtures.REQUIRED_CASES) {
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

  @Test
  void changedFixtureHashIsRejected(@TempDir Path tempDir) throws Exception {
    String text = Files.readString(IndexFixtures.root().resolve("index-manifest.json"));
    String databaseHash = IndexFixtures.databaseSha256();
    assertTrue(text.contains(databaseHash));
    Path manifest = tempDir.resolve("index-manifest.json");
    Files.writeString(manifest, text.replace(databaseHash, "0".repeat(64)));
    AssertionError failure =
        assertThrows(
            AssertionError.class,
            () -> IndexFixtures.verifyManifestFile(manifest, IndexFixtures.root()));
    assertTrue(failure.getMessage().contains("hash"), failure.getMessage());
  }

  @Test
  void missingRequiredCaseIsRejected(@TempDir Path tempDir) throws Exception {
    String text = Files.readString(IndexFixtures.root().resolve("index-manifest.json"));
    String withoutCase = text.replaceFirst("\"hashChained\"\\s*:\\s*true\\s*,", "");
    assertNotEquals(text, withoutCase);
    Path manifest = tempDir.resolve("index-manifest.json");
    Files.writeString(manifest, withoutCase);
    AssertionError failure =
        assertThrows(
            AssertionError.class,
            () -> IndexFixtures.verifyManifestFile(manifest, IndexFixtures.root()));
    assertTrue(failure.getMessage().contains("hashChained"), failure.getMessage());
  }

  @Test
  void requiredCaseFlagsHaveConcreteManifestEvidence() {
    Map<String, Object> manifest = IndexFixtures.manifest();
    List<Object> indexes = IndexFixtures.asList(manifest.get("indexes"));
    boolean duplicateKeys = false;
    boolean fixedWidthKey = false;
    boolean dateKey = false;
    boolean stringKey = false;
    boolean minKey = false;
    boolean maxKey = false;
    boolean hashEmpty = false;
    boolean hashSingle = false;
    boolean hashMultiSlot = false;
    boolean hashChained = false;
    boolean artSingleNode = false;
    boolean artMultiNode = false;
    for (Object raw : indexes) {
      Map<String, Object> index = IndexFixtures.asMap(raw);
      String type = String.valueOf(index.get("type"));
      String keyType = String.valueOf(index.get("keyType"));
      fixedWidthKey |= keyType.equals("INT64");
      dateKey |= keyType.equals("DATE");
      stringKey |= keyType.equals("STRING");
      Map<String, Object> facts = IndexFixtures.asMap(index.get("facts"));
      if (type.equals("HASH")) {
        Number validEntries = (Number) facts.get("validEntryCount");
        Number nonEmptySubIndices = (Number) facts.get("nonEmptySubIndices");
        hashEmpty |= validEntries.longValue() == 0;
        hashSingle |= nonEmptySubIndices.longValue() == 1;
        hashMultiSlot |= nonEmptySubIndices.longValue() > 1;
        hashChained |= Boolean.TRUE.equals(facts.get("hasOverflowChain"));
      } else {
        artSingleNode |= Boolean.TRUE.equals(facts.get("singleNode"));
        artMultiNode |= Boolean.TRUE.equals(facts.get("multiNode"));
      }
      for (Object caseRaw : IndexFixtures.asList(index.get("lookupCases"))) {
        Map<String, Object> lookup = IndexFixtures.asMap(caseRaw);
        duplicateKeys |= IndexFixtures.asList(lookup.get("expectedOffsets")).size() > 1;
        Object key = lookup.get("key");
        if (key instanceof Number number) {
          minKey |= number.longValue() == Long.MIN_VALUE;
          maxKey |= number.longValue() == Long.MAX_VALUE;
        }
      }
    }
    assertTrue(duplicateKeys, "duplicateKeys has no lookup with multiple offsets");
    assertTrue(fixedWidthKey, "fixedWidthKey has no INT64 index");
    assertTrue(dateKey, "dateKey has no DATE index");
    assertTrue(stringKey, "stringKey has no STRING index");
    assertTrue(minKey, "minKey has no minimum INT64 lookup");
    assertTrue(maxKey, "maxKey has no maximum INT64 lookup");
    assertTrue(hashEmpty, "hashEmpty has no empty HASH index");
    assertTrue(hashSingle, "hashSingle has no single-sub-index HASH index");
    assertTrue(hashMultiSlot, "hashMultiSlot has no multi-sub-index HASH index");
    assertTrue(hashChained, "hashChained has no overflow chain");
    assertTrue(artSingleNode, "artSingleNode has no single-node ART index");
    assertTrue(artMultiNode, "artMultiNode has no multi-node ART index");
    assertFalse(IndexFixtures.asList(manifest.get("negatives")).isEmpty(), "corruptNegatives");
  }
}
