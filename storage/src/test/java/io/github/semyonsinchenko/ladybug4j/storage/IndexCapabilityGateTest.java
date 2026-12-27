package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexAccessMode;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexDescriptor;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexStorageInfo;
import java.util.Map;
import org.junit.jupiter.api.Test;

class IndexCapabilityGateTest {

  @Test
  void shippedGatesFollowTheCompleteFixtureMatrix() {
    Map<String, Object> manifest = IndexFixtures.manifest();
    Map<String, Object> required = IndexFixtures.asMap(manifest.get("requiredCases"));
    for (String name :
        new String[] {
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
          "corruptNegatives"
        }) {
      assertEquals(Boolean.TRUE, required.get(name), name);
    }
    assertTrue(IndexCapabilities.NATIVE_HASH);
    assertTrue(IndexCapabilities.NATIVE_ART);
    assertTrue(IndexCapabilities.defaults().nativeHash());
    assertTrue(IndexCapabilities.defaults().nativeArt());
  }

  @Test
  void closedGatesNeverReadNativeIndexPages() {
    try (MemoryScope scope = MemoryScope.create("index-closed-gate", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(512L * 1024 * 1024, new MemoryMetrics());
      try (IndexFixtures.Opened opened =
          IndexFixtures.open("index-db", governor, scope, IndexCapabilities.CLOSED)) {
        NodeTable person = opened.table("Person");
        IndexDescriptor hash = person.indexDescriptor("_PK");
        IndexDescriptor art = person.indexDescriptor("personFirstName");
        assertEquals(IndexAccessMode.REBUILT, hash.plannedMode());
        assertEquals(IndexAccessMode.REBUILT, art.plannedMode());
        assertFalse(hash.storageInfo() instanceof IndexStorageInfo.Opaque);

        StorageIndex hashIndex = person.storageIndex("_PK");
        StorageIndex artIndex = person.storageIndex("personFirstName");
        assertEquals(IndexAccessMode.REBUILT, hashIndex.metrics().mode());
        assertEquals(IndexAccessMode.REBUILT, artIndex.metrics().mode());
        assertEquals(0, hashIndex.metrics().pagesRead());
        assertEquals(0, artIndex.metrics().pagesRead());
        assertEquals(IndexAccessMode.REBUILT, person.indexDescriptor("_PK").effectiveMode());
        assertEquals(
            IndexAccessMode.REBUILT, person.indexDescriptor("personFirstName").effectiveMode());
      }
    }
  }

  @Test
  void openGatesSelectNativeLoaders() {
    try (MemoryScope scope = MemoryScope.create("index-open-gate", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(512L * 1024 * 1024, new MemoryMetrics());
      try (IndexFixtures.Opened opened =
          IndexFixtures.open("index-db", governor, scope, IndexCapabilities.OPEN)) {
        NodeTable person = opened.table("Person");
        assertEquals(IndexAccessMode.NATIVE, person.indexDescriptor("_PK").plannedMode());
        assertEquals(
            IndexAccessMode.NATIVE, person.indexDescriptor("personFirstName").plannedMode());
        assertTrue(person.storageIndex("_PK").metrics().pagesRead() > 0);
        assertTrue(person.storageIndex("personFirstName").metrics().pagesRead() > 0);
      }
    }
  }
}
