package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import java.util.List;
import org.junit.jupiter.api.Test;

class IndexCancellationTest {

  @Test
  void interruptedRebuildPublishesNothingAndIsClosedIdempotently() {
    try (MemoryScope scope = MemoryScope.create("index-cancel", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(128L * 1024 * 1024, new MemoryMetrics());
      IndexFixtures.Opened opened =
          IndexFixtures.open("index-db", governor, scope, IndexCapabilities.CLOSED);
      NodeTable person = opened.table("Person");
      Thread.currentThread().interrupt();
      try {
        assertThrows(
            IndexCancellation.IndexCancelledException.class,
            () -> person.storageIndex("personFirstName"));
      } finally {
        Thread.interrupted();
      }
      assertEquals(IndexAccessMode.SCAN, person.indexDescriptor("personFirstName").effectiveMode());
      assertEquals(0, opened.file().outstandingLeases());
      opened.store().close();
      opened.store().close();
      opened.close();
    }
  }

  @Test
  void closedScopeDuringOrderedBuildPublishesNothing() {
    try (MemoryScope scope = MemoryScope.create("index-cancel-sort", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(64L * 1024 * 1024, new MemoryMetrics());
      RebuildMemory memory = new RebuildMemory(governor);
      RebuiltOrderedIndex.Builder builder =
          RebuiltOrderedIndex.builder(
              new IndexInfo("ordered", "ART", 0, List.of(0), List.of(2), false, true),
              IndexKeyType.INT64,
              8,
              scope,
              new IndexMetrics(),
              memory);
      DataChunkState state = DataChunkState.create(1, governor, scope);
      try (ValueVector key =
          ValueVector.allocate(VectorLayout.fixedWidth(8, false), 1, state, governor, scope)) {
        key.setLong(0, 7);
        key.setBaseAndCount(0, 1);
        for (int row = 0; row < 8; row++) {
          builder.add(key, 0, row);
        }
      }
      state.close();
      scope.close();
      assertThrows(IndexCancellation.IndexCancelledException.class, builder::build);
      builder.close();
      assertEquals(0, governor.outstandingBytes());
    }
  }

  @Test
  void interruptedHashRehashPublishesNothing() {
    MemoryGovernor governor = new MemoryGovernor(64L * 1024 * 1024, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("index-cancel-rehash", ScopeRole.QUERY)) {
      RebuildMemory memory = new RebuildMemory(governor);
      RebuiltHashIndex.Builder builder =
          RebuiltHashIndex.builder(
              new IndexInfo("_PK", "HASH", 0, List.of(0), List.of(2), true, true),
              IndexKeyType.INT64,
              12,
              scope,
              new IndexMetrics(),
              memory);
      DataChunkState state = DataChunkState.create(1, governor, scope);
      try (ValueVector key =
          ValueVector.allocate(VectorLayout.fixedWidth(8, false), 1, state, governor, scope)) {
        key.setBaseAndCount(0, 1);
        for (int row = 0; row < 11; row++) {
          key.setLong(0, row + 1);
          builder.add(key, 0, row);
        }
        Thread.currentThread().interrupt();
        try {
          assertThrows(
              IndexCancellation.IndexCancelledException.class, () -> builder.add(key, 0, 11));
        } finally {
          Thread.interrupted();
        }
      }
      state.close();
      builder.close();
    }
    assertEquals(0, governor.outstandingBytes());
  }

  @Test
  void scopeClosureRejectsNewLoads() {
    try (MemoryScope scope = MemoryScope.create("index-close", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(128L * 1024 * 1024, new MemoryMetrics());
      IndexFixtures.Opened opened =
          IndexFixtures.open("index-db", governor, scope, IndexCapabilities.OPEN);
      NodeTable person = opened.table("Person");
      scope.close();
      assertThrows(FormatException.class, () -> person.storageIndex("_PK"));
      assertEquals(0, opened.file().outstandingLeases());
      opened.store().close();
      opened.store().close();
      opened.close();
    }
  }

  @Test
  void pageFailureLeavesNoLease() {
    try (MemoryScope scope = MemoryScope.create("index-page-failure", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(128L * 1024 * 1024, new MemoryMetrics());
      IndexFixtures.Opened opened =
          IndexFixtures.open("index-db", governor, scope, IndexCapabilities.OPEN);
      NodeTable person = opened.table("Person");
      opened.file().close();
      assertThrows(FormatException.class, () -> person.storageIndex("_PK"));
      assertEquals(0, opened.file().outstandingLeases());
      opened.store().close();
      opened.close();
    }
  }

  @Test
  void scopeClosureDuringRebuiltRangeIsDiagnosed() {
    try (MemoryScope scope = MemoryScope.create("index-cancel-range", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(128L * 1024 * 1024, new MemoryMetrics());
      IndexFixtures.Opened opened =
          IndexFixtures.open("index-db", governor, scope, IndexCapabilities.CLOSED);
      NodeTable person = opened.table("Person");
      StorageIndex index = person.storageIndex("personFirstName");
      long[] out = new long[512];
      assertThrows(
          IndexCancellation.IndexCancelledException.class,
          () ->
              index.scanRange(
                  null,
                  -1,
                  true,
                  null,
                  -1,
                  true,
                  out,
                  out.length,
                  offset -> {
                    scope.close();
                    return true;
                  }));
      assertEquals(0, opened.file().outstandingLeases());
      opened.store().close();
      opened.close();
    }
  }

  @Test
  void closedStoreRejectsFurtherLoads() {
    try (MemoryScope scope = MemoryScope.create("index-closed", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(128L * 1024 * 1024, new MemoryMetrics());
      IndexFixtures.Opened opened =
          IndexFixtures.open("index-db", governor, scope, IndexCapabilities.OPEN);
      NodeTable person = opened.table("Person");
      StorageIndex held = person.storageIndex("_PK");
      opened.store().close();
      assertTrue(opened.store().isClosed());
      try (io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector key =
          io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector.allocate(
              io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout.fixedWidth(8, false),
              1,
              io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState.create(
                  1, governor, scope),
              governor,
              scope)) {
        key.setLong(0, 1);
        assertThrows(
            FormatException.class,
            () -> held.lookupAll(key, 0, new long[1], 1, StorageIndex.Visibility.all()));
        assertThrows(FormatException.class, () -> person.lookupPrimaryKey(key, 0));
        assertThrows(
            FormatException.class, () -> person.lookupSecondary("_PK", key, 0, new long[1], 1));
      }
      assertEquals(null, person.storageIndex("_PK"));
      opened.file().close();
    }
  }
}
