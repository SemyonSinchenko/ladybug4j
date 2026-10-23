package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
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
