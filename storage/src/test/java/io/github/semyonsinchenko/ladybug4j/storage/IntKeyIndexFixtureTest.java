package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexAccessMode;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexDescriptor;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Primary keys of {@code index-int-keys-db}. A SERIAL key is physically INT64, so its native hash
 * index is read like an INT64 one; INT16 and UINT32 keys have native hash indexes whose layouts
 * Ladybug4j does not read, so they are reported unavailable before any index page is read.
 */
class IntKeyIndexFixtureTest {

  private static final String DB = "index-int-keys-db";

  @Test
  void serialPrimaryKeyReadsTheNativeInt64HashIndex() {
    try (MemoryScope scope = MemoryScope.create("serial-key", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(256L * 1024 * 1024, new MemoryMetrics());
      try (IndexFixtures.Opened opened =
          IndexFixtures.open(DB, governor, scope, IndexCapabilities.OPEN)) {
        NodeTable table = opened.table("T");
        IndexDescriptor descriptor = table.indexDescriptor("_PK");
        assertEquals(IndexAccessMode.NATIVE, descriptor.plannedMode());
        StorageIndex index = table.storageIndex("_PK");
        for (Map<String, Object> lookup : lookupCases("T")) {
          long key = ((Number) lookup.get("key")).longValue();
          long[] expected =
              IndexFixtures.asList(lookup.get("expectedOffsets")).stream()
                  .mapToLong(value -> ((Number) value).longValue())
                  .toArray();
          assertArrayEquals(expected, lookup(opened, index, governor, scope, key), "key " + key);
        }
        assertEquals(IndexAccessMode.NATIVE, index.metrics().mode());
        assertTrue(index.metrics().pagesRead() > 0);
      }
    }
  }

  @Test
  void narrowIntegerPrimaryKeysAreUnavailableBeforeAnyIndexPageIsRead() {
    try (MemoryScope scope = MemoryScope.create("narrow-key", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(256L * 1024 * 1024, new MemoryMetrics());
      try (IndexFixtures.Opened opened =
          IndexFixtures.open(DB, governor, scope, IndexCapabilities.OPEN)) {
        for (String name : List.of("N16", "U32")) {
          IndexDescriptor descriptor = opened.table(name).indexDescriptor("_PK");
          assertEquals(IndexAccessMode.SCAN, descriptor.plannedMode(), name);
          assertEquals(IndexAccessMode.SCAN, descriptor.effectiveMode(), name);
          assertFalse(descriptor.accessPath().reason().isEmpty(), name);
          // No storage index exists to load, so no index page can be read.
          assertNull(opened.table(name).storageIndex("_PK"), name);
        }
      }
    }
  }

  @SuppressWarnings("unchecked")
  private static List<Map<String, Object>> lookupCases(String table) {
    Map<String, Object> database =
        IndexFixtures.asMap(IndexFixtures.asMap(IndexFixtures.manifest().get("databases")).get(DB));
    for (Object raw : IndexFixtures.asList(database.get("tables"))) {
      Map<String, Object> record = IndexFixtures.asMap(raw);
      if (table.equals(record.get("table"))) {
        return (List<Map<String, Object>>)
            (List<?>) IndexFixtures.asList(record.get("lookupCases"));
      }
    }
    throw new AssertionError("no manifest record for " + table);
  }

  private static long[] lookup(
      IndexFixtures.Opened opened,
      StorageIndex index,
      MemoryGovernor governor,
      MemoryScope scope,
      long key) {
    long[] out = new long[4];
    DataChunkState state = DataChunkState.create(1, governor, scope);
    try (ValueVector vector =
            ValueVector.allocate(VectorLayout.fixedWidth(8, false), 1, state, governor, scope);
        IndexReadContext context = opened.store().newReadContext(governor)) {
      vector.setLong(0, key);
      vector.setBaseAndCount(0, 1);
      int count =
          index.lookupAll(vector, 0, out, out.length, StorageIndex.Visibility.all(), context);
      return Arrays.copyOf(out, count);
    }
  }
}
