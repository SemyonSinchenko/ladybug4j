package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class IndexRebuildTest {

  @Test
  void rebuildStoresGrowGeometrically() {
    MemoryGovernor governor = new MemoryGovernor(64L * 1024 * 1024, new MemoryMetrics());
    RebuildMemory memory = new RebuildMemory(governor);
    try (RebuildMemory.IntStore store = new RebuildMemory.IntStore(memory, "growth", 4)) {
      for (int i = 0; i < 9; i++) {
        store.add(i);
      }
      assertEquals(16, store.data().length);
    }
    memory.close();
    assertEquals(0, governor.outstandingBytes());
  }

  @Test
  void duplicateVisiblePrimaryKeysAreRejectedWithoutPublication(@TempDir Path tempDir) {
    SyntheticScanTable table = SyntheticScanTable.named("duplicate-pk");
    SyntheticScanTable.Opened opened =
        table
            .column(
                "id",
                SyntheticScanTable.INT64_TYPE,
                new long[] {1, 1},
                null,
                SyntheticScanTable.SegmentCodec.UNCOMPRESSED)
            .build(tempDir);
    try (MemoryScope scope = MemoryScope.create("index-rebuild-dup", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(64L * 1024 * 1024, new MemoryMetrics());
      IndexInfo info = new IndexInfo("_PK", "HASH", 0, List.of(0), List.of(2), true, true);
      assertThrows(
          FormatException.class,
          () ->
              IndexRebuilder.rebuild(
                  TestReads.snapshot(opened.table()),
                  info,
                  opened.table(),
                  governor,
                  scope,
                  new IndexMetrics()));
      scope.close();
    } finally {
      opened.file().close();
    }
  }

  @Test
  void rebuildRejectsAKeyTypeThatDisagreesWithTheColumn(@TempDir Path tempDir) {
    SyntheticScanTable table = SyntheticScanTable.named("wrong-key-type");
    SyntheticScanTable.Opened opened =
        table
            .column(
                "id",
                SyntheticScanTable.INT64_TYPE,
                new long[] {1},
                null,
                SyntheticScanTable.SegmentCodec.UNCOMPRESSED)
            .build(tempDir);
    try (MemoryScope scope = MemoryScope.create("index-rebuild-type", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(64L * 1024 * 1024, new MemoryMetrics());
      IndexInfo info = new IndexInfo("_PK", "HASH", 0, List.of(0), List.of(3), true, true);
      FormatException failure =
          assertThrows(
              FormatException.class,
              () ->
                  IndexRebuilder.rebuild(
                      TestReads.snapshot(opened.table()),
                      info,
                      opened.table(),
                      governor,
                      scope,
                      new IndexMetrics()));
      assertTrue(failure.getMessage().contains("physical type"), failure.getMessage());
      scope.close();
    } finally {
      opened.file().close();
    }
  }

  @Test
  void deniedRebuildDuringBuilderConstructionReleasesPartialReservations() {
    try (MemoryScope scope = MemoryScope.create("index-rebuild-denied", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(1000, new MemoryMetrics());
      try (IndexFixtures.Opened opened =
          IndexFixtures.open("index-db", governor, scope, IndexCapabilities.CLOSED)) {
        NodeTable person = opened.table("Person");
        assertNull(person.storageIndex("personFirstName"));
        IndexDescriptor descriptor = person.indexDescriptor("personFirstName");
        assertEquals(IndexAccessMode.REBUILT, descriptor.plannedMode());
        assertEquals(IndexAccessMode.SCAN, descriptor.effectiveMode());
        assertFalse(descriptor.selectable());
        assertFalse(descriptor.placeholder());
        assertEquals(0, governor.outstandingBytes());
      }
    }
  }
}
