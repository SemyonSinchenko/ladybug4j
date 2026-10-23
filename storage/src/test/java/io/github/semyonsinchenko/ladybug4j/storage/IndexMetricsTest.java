package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import org.junit.jupiter.api.Test;

class IndexMetricsTest {

  @Test
  void repeatedNativeReadsHaveStableAttributableSnapshots() {
    try (MemoryScope scope = MemoryScope.create("index-metrics-native", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(256L * 1024 * 1024, new MemoryMetrics());
      try (IndexFixtures.Opened opened =
          IndexFixtures.open("index-db", governor, scope, IndexCapabilities.OPEN)) {
        NodeTable person = opened.table("Person");
        StorageIndex index = person.storageIndex("_PK");
        assertTrue(index.metrics().snapshot().pagesRead() > 0);
        try (ValueVector key = longVector(governor, scope, 42)) {
          long[] out = new long[2];
          index.metrics().reset();
          index.lookupAll(key, 0, out, out.length, StorageIndex.Visibility.all());
          IndexMetrics.Snapshot first = index.metrics().snapshot();
          index.metrics().reset();
          index.lookupAll(key, 0, out, out.length, StorageIndex.Visibility.all());
          IndexMetrics.Snapshot second = index.metrics().snapshot();
          assertEquals(first, second);
          assertEquals(IndexAccessMode.NATIVE, first.mode());
          assertTrue(first.slotsProbed() > 0);
          assertEquals(1, first.entriesReturned());
        }
      }
    }
  }

  @Test
  void rebuildReportsEntriesBytesAndMode() {
    try (MemoryScope scope = MemoryScope.create("index-metrics-rebuild", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(256L * 1024 * 1024, new MemoryMetrics());
      try (IndexFixtures.Opened opened =
          IndexFixtures.open("index-db", governor, scope, IndexCapabilities.CLOSED)) {
        NodeTable person = opened.table("Person");
        StorageIndex index = person.storageIndex("personFirstName");
        IndexMetrics.Snapshot snapshot = index.metrics().snapshot();
        assertEquals(IndexAccessMode.REBUILT, snapshot.mode());
        assertEquals(390, snapshot.rebuildEntries());
        assertTrue(snapshot.rebuildBytes() > 0);
        assertTrue(snapshot.rebuildNanos() >= 0);
        assertEquals(0, snapshot.pagesRead());
      }
    }
  }

  @Test
  void deniedRebuildPublishesNothingAndDisclosesScan() {
    try (MemoryScope scope = MemoryScope.create("index-denied", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(1, new MemoryMetrics());
      try (IndexFixtures.Opened opened =
          IndexFixtures.open("index-db", governor, scope, IndexCapabilities.CLOSED)) {
        NodeTable person = opened.table("Person");
        assertEquals(null, person.storageIndex("personFirstName"));
        IndexDescriptor descriptor = person.indexDescriptor("personFirstName");
        assertEquals(IndexAccessMode.SCAN, descriptor.effectiveMode());
        assertFalse(descriptor.selectable());
        assertTrue(descriptor.accessPath().reason().contains("rebuild denied"));
        assertEquals(0, opened.file().outstandingLeases());
      }
    }
  }

  private static ValueVector longVector(MemoryGovernor governor, MemoryScope scope, long value) {
    DataChunkState state = DataChunkState.create(1, governor, scope);
    ValueVector vector =
        ValueVector.allocate(VectorLayout.fixedWidth(8, false), 1, state, governor, scope);
    vector.setLong(0, value);
    vector.setBaseAndCount(0, 1);
    return vector;
  }
}
