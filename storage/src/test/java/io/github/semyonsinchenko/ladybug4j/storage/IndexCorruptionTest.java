package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Every derived negative fixture must fail deterministically while F2 gates are open. */
class IndexCorruptionTest {

  @Test
  void everyNegativeFixtureFailsWithTheRecordedTrigger() {
    Map<String, Object> manifest = IndexFixtures.manifest();
    List<Object> negatives = IndexFixtures.asList(manifest.get("negatives"));
    try (MemoryScope scope = MemoryScope.create("index-corruption", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(512L * 1024 * 1024, new MemoryMetrics());
      for (Object raw : negatives) {
        Map<String, Object> negative = IndexFixtures.asMap(raw);
        String name = String.valueOf(negative.get("name"));
        String expected = String.valueOf(negative.get("expectedErrorContains"));
        Map<String, Object> trigger = IndexFixtures.asMap(negative.get("trigger"));
        String op = String.valueOf(trigger.get("op"));
        RuntimeException failure;
        if (op.equals("open")) {
          failure =
              assertThrows(
                  RuntimeException.class, () -> IndexFixtures.openNegative(name, governor, scope));
        } else {
          failure = triggerFailure(name, trigger, governor, scope);
        }
        assertTrue(
            failure.getMessage() != null && failure.getMessage().contains(expected),
            name + ": expected message containing " + expected + ", got " + failure);
      }
    }
  }

  @Test
  void failedNativeLoadNeverContinuesToClaimNative() {
    Map<String, Object> manifest = IndexFixtures.manifest();
    Map<String, Object> negative = null;
    for (Object raw : IndexFixtures.asList(manifest.get("negatives"))) {
      Map<String, Object> candidate = IndexFixtures.asMap(raw);
      if (candidate.get("name").equals("hash-invalid-validity-mask")) {
        negative = candidate;
      }
    }
    assertTrue(negative != null);
    Map<String, Object> trigger = IndexFixtures.asMap(negative.get("trigger"));
    try (MemoryScope scope = MemoryScope.create("index-failed-native", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(128L * 1024 * 1024, new MemoryMetrics());
      try (IndexFixtures.Opened opened =
          IndexFixtures.openNegative("hash-invalid-validity-mask", governor, scope)) {
        NodeTable table = opened.table("Person");
        assertEquals(IndexAccessMode.NATIVE, table.indexDescriptor("_PK").effectiveMode());
        try (ValueVector key = vector(trigger.get("key"), "INT64", governor, scope)) {
          assertThrows(RuntimeException.class, () -> table.lookupPrimaryKey(key, 0));
        }
        IndexDescriptor after = table.indexDescriptor("_PK");
        assertEquals(IndexAccessMode.SCAN, after.effectiveMode());
        assertFalse(after.selectable());
        assertThrows(RuntimeException.class, () -> table.storageIndex("_PK"));
        assertEquals(0, opened.file().outstandingLeases());
      }
    }
  }

  private static RuntimeException triggerFailure(
      String name, Map<String, Object> trigger, MemoryGovernor governor, MemoryScope scope) {
    try (IndexFixtures.Opened opened = IndexFixtures.openNegative(name, governor, scope)) {
      String tableName = String.valueOf(trigger.get("table"));
      String indexName = String.valueOf(trigger.get("index"));
      NodeTable table = opened.table(tableName);
      StorageIndex index = table.storageIndex(indexName);
      if (String.valueOf(trigger.get("op")).equals("lookup")) {
        Object key = trigger.get("key");
        try (ValueVector vector =
            vector(key, String.valueOf(trigger.get("keyType")), governor, scope)) {
          long[] out = new long[8];
          index.lookupAll(vector, 0, out, out.length, StorageIndex.Visibility.all());
        }
      }
      throw new AssertionError(name + " did not fail");
    } catch (RuntimeException expected) {
      assertTrue(openedLeasesClosed(name, governor, scope), name + " leaked a page lease");
      return expected;
    }
  }

  private static boolean openedLeasesClosed(
      String name, MemoryGovernor governor, MemoryScope scope) {
    // The try-with-resources closes the negative database; a fresh open must find no lease.
    try (IndexFixtures.Opened reopened = IndexFixtures.openNegative(name, governor, scope)) {
      return reopened.file().outstandingLeases() == 0;
    } catch (RuntimeException expected) {
      return true;
    }
  }

  private static ValueVector vector(
      Object key, String keyType, MemoryGovernor governor, MemoryScope scope) {
    DataChunkState state = DataChunkState.create(1, governor, scope);
    if ("STRING".equals(keyType)) {
      ValueVector vector =
          ValueVector.allocate(VectorLayout.utf8(false), 1, state, governor, scope);
      vector.appendUtf8(0, String.valueOf(key).getBytes(StandardCharsets.UTF_8));
      vector.setBaseAndCount(0, 1);
      return vector;
    }
    ValueVector vector =
        ValueVector.allocate(VectorLayout.fixedWidth(8, false), 1, state, governor, scope);
    vector.setLong(0, ((Number) key).longValue());
    vector.setBaseAndCount(0, 1);
    return vector;
  }
}
