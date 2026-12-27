package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryLimitExceededException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexAccessMode;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexDescriptor;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexInfo;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexMetrics;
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
        IndexMetrics.Snapshot load = index.metrics();
        assertTrue(load.pagesRead() > 0);
        assertEquals(IndexAccessMode.NATIVE, load.mode());
        try (ValueVector key = longVector(governor, scope, 42);
            IndexReadContext context = opened.store().newReadContext(governor)) {
          long[] out = new long[2];
          index.lookupAll(key, 0, out, out.length, StorageIndex.Visibility.all(), context);
          IndexMetrics.Snapshot first = context.metrics().snapshot();
          context.metrics().reset();
          index.lookupAll(key, 0, out, out.length, StorageIndex.Visibility.all(), context);
          IndexMetrics.Snapshot second = context.metrics().snapshot();
          assertEquals(first, second);
          assertTrue(first.slotsProbed() > 0);
          assertEquals(1, first.entriesReturned());
          assertEquals(load, index.metrics(), "reads never write the slot metrics");

          context.metrics().reset();
          assertEquals(-1, index.lookupPrimary(key, 0, offset -> offset != 41, context));
          assertEquals(1, context.metrics().snapshot().entriesHidden());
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
        IndexMetrics.Snapshot snapshot = index.metrics();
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
        assertEquals(TestPageCaches.CACHE_LEASES, opened.file().outstandingLeases());
      }
      assertEquals(0, governor.outstandingBytes());
    }
  }

  @Test
  void deniedScanChunkFallsBackToScanInsteadOfFailingTheSlot() {
    try (MemoryScope scope = MemoryScope.create("index-denied-chunk", ScopeRole.QUERY)) {
      // Enough for the builder's initial arrays, not for the 2048-row scan chunk.
      MemoryGovernor governor = new MemoryGovernor(8 * 1024, new MemoryMetrics());
      try (IndexFixtures.Opened opened =
          IndexFixtures.open("index-db", governor, scope, IndexCapabilities.CLOSED)) {
        NodeTable person = opened.table("Person");
        assertEquals(null, person.storageIndex("personBirthday"));
        IndexDescriptor descriptor = person.indexDescriptor("personBirthday");
        assertEquals(IndexAccessMode.SCAN, descriptor.effectiveMode());
        assertTrue(
            descriptor.accessPath().reason().contains("rebuild scan"),
            descriptor.accessPath().reason());
        assertEquals(null, person.storageIndex("personBirthday"), "SCAN stays disclosed");
      }
      assertEquals(0, governor.outstandingBytes());
    }
  }

  @Test
  void rebuildEstimateBoundsThePeakGovernedBytes() {
    int rows = 100_000;
    for (String type : new String[] {"HASH", "ART"}) {
      MemoryMetrics memoryMetrics = new MemoryMetrics();
      MemoryGovernor governor = new MemoryGovernor(1L << 30, memoryMetrics);
      try (MemoryScope scope = MemoryScope.create("index-estimate-" + type, ScopeRole.QUERY);
          ValueVector key =
              longVector(new MemoryGovernor(1 << 20, new MemoryMetrics()), scope, 0)) {
        IndexInfo info =
            new IndexInfo(
                "estimate",
                type,
                0,
                java.util.List.of(0),
                java.util.List.of(2),
                type.equals("HASH"),
                true);
        RebuildMemory memory = new RebuildMemory(governor, "test");
        OwnedIndex built;
        if (type.equals("HASH")) {
          RebuiltHashIndex.Builder builder =
              RebuiltHashIndex.builder(
                  info, IndexKeyEncoding.INT64, rows, scope, new IndexMetrics(), memory);
          for (int row = 0; row < rows; row++) {
            key.setLong(0, row * 7919L);
            builder.add(key, 0, row);
          }
          built = builder.build();
        } else {
          RebuiltOrderedIndex.Builder builder =
              RebuiltOrderedIndex.builder(
                  info, IndexKeyEncoding.INT64, rows, scope, new IndexMetrics(), memory);
          for (int row = 0; row < rows; row++) {
            key.setLong(0, row * 7919L);
            builder.add(key, 0, row);
          }
          built = builder.build();
        }
        long estimate = IndexMetadataReader.rebuildEstimate(rows, type, IndexKeyEncoding.INT64);
        long peak = memoryMetrics.highWaterBytes();
        assertTrue(peak <= estimate, type + " peak " + peak + " exceeds estimate " + estimate);
        assertTrue(peak * 3 >= estimate, type + " estimate " + estimate + " is loose: " + peak);
        built.release();
      }
      assertEquals(0, governor.outstandingBytes());
    }
  }

  @Test
  void readContextScratchIsGovernedAndReleased() {
    MemoryGovernor governor = new MemoryGovernor(1L << 20, new MemoryMetrics());
    long before = governor.outstandingBytes();
    IndexReadContext context = new IndexReadContext(governor);
    assertTrue(context.reservedBytes() > NativeFormat.PAGE_SIZE);
    assertEquals(before + context.reservedBytes(), governor.outstandingBytes());
    context.close();
    context.close();
    assertEquals(before, governor.outstandingBytes());
    MemoryGovernor tiny = new MemoryGovernor(1024, new MemoryMetrics());
    assertThrows(MemoryLimitExceededException.class, () -> new IndexReadContext(tiny));
    assertEquals(0, tiny.outstandingBytes());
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
