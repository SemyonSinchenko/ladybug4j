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
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexAccessMode;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexInfo;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexMetrics;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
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
      assertEquals(TestPageCaches.CACHE_LEASES, opened.file().outstandingLeases());
      // A cancellation is not corruption: a later caller may retry the rebuild.
      assertTrue(person.storageIndex("personFirstName") instanceof RebuiltOrderedIndex);
      assertEquals(
          IndexAccessMode.REBUILT, person.indexDescriptor("personFirstName").effectiveMode());
      opened.store().close();
      opened.store().close();
      opened.close();
    }
  }

  @Test
  void interruptedNativeLoadIsRetryable() {
    try (MemoryScope scope = MemoryScope.create("index-cancel-native-load", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(128L * 1024 * 1024, new MemoryMetrics());
      try (IndexFixtures.Opened opened =
          IndexFixtures.open("index-db", governor, scope, IndexCapabilities.OPEN)) {
        NodeTable person = opened.table("Person");
        for (String name : List.of("_PK", "personFirstName")) {
          Thread.currentThread().interrupt();
          try {
            assertThrows(
                IndexCancellation.IndexCancelledException.class, () -> person.storageIndex(name));
          } finally {
            Thread.interrupted();
          }
          assertEquals(TestPageCaches.CACHE_LEASES, opened.file().outstandingLeases());
          assertEquals(IndexAccessMode.SCAN, person.indexDescriptor(name).effectiveMode());
          assertTrue(person.storageIndex(name) != null);
          assertEquals(IndexAccessMode.NATIVE, person.indexDescriptor(name).effectiveMode());
        }
      }
    }
  }

  @Test
  void interruptedNativeTraversalsFailWithoutPoisoningTheIndex() {
    try (MemoryScope scope = MemoryScope.create("index-cancel-native-read", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(128L * 1024 * 1024, new MemoryMetrics());
      try (IndexFixtures.Opened opened =
              IndexFixtures.open("index-db", governor, scope, IndexCapabilities.OPEN);
          IndexReadContext context = opened.store().newReadContext(governor)) {
        NodeTable person = opened.table("Person");
        NodeTable chain = opened.table("Chain");
        person.storageIndex("personFirstName");
        chain.storageIndex("_PK");
        long[] out = new long[64];
        try (ValueVector name = IndexStoreSmokeTest.stringVector(governor, scope, "Alice");
            ValueVector chainKey = IndexStoreSmokeTest.longVector(governor, scope, 1)) {
          Thread.currentThread().interrupt();
          try {
            assertThrows(
                IndexCancellation.IndexCancelledException.class,
                () -> person.lookupSecondary("personFirstName", name, 0, out, 64, context));
          } finally {
            Thread.interrupted();
          }
          Thread.currentThread().interrupt();
          try {
            assertThrows(
                IndexCancellation.IndexCancelledException.class,
                () ->
                    person.scanSecondaryRange(
                        "personFirstName", null, -1, true, null, -1, true, out, 64, context));
          } finally {
            Thread.interrupted();
          }
          Thread.currentThread().interrupt();
          try {
            assertThrows(
                IndexCancellation.IndexCancelledException.class,
                () -> chain.lookupPrimaryKey(chainKey, 0, context));
          } finally {
            Thread.interrupted();
          }
          assertEquals(TestPageCaches.CACHE_LEASES, opened.file().outstandingLeases());
          assertEquals(49, person.lookupSecondary("personFirstName", name, 0, out, 64, context));
          assertEquals(
              IndexAccessMode.NATIVE, person.indexDescriptor("personFirstName").effectiveMode());
          assertEquals(IndexAccessMode.NATIVE, chain.indexDescriptor("_PK").effectiveMode());
        }
      }
    }
  }

  @Test
  void waitingForAnotherWorkersLoadTimesOutDeterministically() throws Exception {
    try (MemoryScope scope = MemoryScope.create("index-load-wait", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(128L * 1024 * 1024, new MemoryMetrics());
      try (IndexFixtures.Opened opened =
          IndexFixtures.open(
              "index-db", governor, scope, IndexCapabilities.OPEN, Duration.ofMillis(50))) {
        NodeTable person = opened.table("Person");
        IndexSlot slot = opened.store().slot(person.tableId(), "_PK");
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder =
            new Thread(
                () -> {
                  slot.loadLock().lock();
                  try {
                    held.countDown();
                    release.await(10, TimeUnit.SECONDS);
                  } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                  } finally {
                    slot.loadLock().unlock();
                  }
                });
        holder.start();
        try {
          assertTrue(held.await(10, TimeUnit.SECONDS));
          IllegalStateException timeout =
              assertThrows(IllegalStateException.class, () -> person.storageIndex("_PK"));
          assertTrue(timeout.getMessage().contains("timed out"), timeout.getMessage());
          // Descriptor reads never wait for the load lock.
          assertEquals(IndexAccessMode.SCAN, person.indexDescriptor("_PK").effectiveMode());
        } finally {
          release.countDown();
          holder.join(10_000);
        }
        assertTrue(!holder.isAlive());
        assertTrue(person.storageIndex("_PK") != null);
        assertEquals(IndexAccessMode.NATIVE, person.indexDescriptor("_PK").effectiveMode());
      }
    }
  }

  @Test
  void concurrentReadersWithOwnContextsAgree() throws Exception {
    try (MemoryScope scope = MemoryScope.create("index-concurrent-read", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(256L * 1024 * 1024, new MemoryMetrics());
      for (IndexCapabilities capabilities :
          List.of(IndexCapabilities.OPEN, IndexCapabilities.CLOSED)) {
        try (IndexFixtures.Opened opened =
            IndexFixtures.open("index-db", governor, scope, capabilities)) {
          NodeTable person = opened.table("Person");
          int workers = 4;
          ExecutorService executor = Executors.newFixedThreadPool(workers);
          try {
            List<Future<Integer>> results = new java.util.ArrayList<>();
            for (int worker = 0; worker < workers; worker++) {
              results.add(
                  executor.submit(
                      () -> {
                        int mismatches = 0;
                        try (IndexReadContext context = person.newIndexReadContext(governor);
                            ValueVector name =
                                IndexStoreSmokeTest.stringVector(governor, scope, "Alice");
                            ValueVector pk = IndexStoreSmokeTest.longVector(governor, scope, 42)) {
                          long[] out = new long[64];
                          for (int i = 0; i < 100; i++) {
                            if (person.lookupSecondary("personFirstName", name, 0, out, 64, context)
                                    != 49
                                || out[0] != 7) {
                              mismatches++;
                            }
                            if (person.lookupPrimaryKey(pk, 0, context) != 41) {
                              mismatches++;
                            }
                          }
                        }
                        return mismatches;
                      }));
            }
            for (Future<Integer> result : results) {
              assertEquals(0, result.get(60, TimeUnit.SECONDS));
            }
          } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(30, TimeUnit.SECONDS));
          }
          assertEquals(TestPageCaches.CACHE_LEASES, opened.file().outstandingLeases());
        }
      }
    }
  }

  @Test
  void closedScopeDuringOrderedBuildPublishesNothing() {
    try (MemoryScope scope = MemoryScope.create("index-cancel-sort", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(64L * 1024 * 1024, new MemoryMetrics());
      RebuildMemory memory = new RebuildMemory(governor, "test");
      RebuiltOrderedIndex.Builder builder =
          RebuiltOrderedIndex.builder(
              new IndexInfo("ordered", "ART", 0, List.of(0), List.of(2), false, true),
              IndexKeyEncoding.INT64,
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
      RebuildMemory memory = new RebuildMemory(governor, "test");
      RebuiltHashIndex.Builder builder =
          RebuiltHashIndex.builder(
              new IndexInfo("_PK", "HASH", 0, List.of(0), List.of(2), true, true),
              IndexKeyEncoding.INT64,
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
      assertEquals(TestPageCaches.CACHE_LEASES, opened.file().outstandingLeases());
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
      assertEquals(TestPageCaches.CACHE_LEASES, opened.file().outstandingLeases());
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
      IndexReadContext context = opened.store().newReadContext(governor);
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
                  },
                  context));
      context.close();
      assertEquals(TestPageCaches.CACHE_LEASES, opened.file().outstandingLeases());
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
      IndexReadContext context = opened.store().newReadContext(governor);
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
            IllegalStateException.class,
            () -> held.lookupAll(key, 0, new long[1], 1, StorageIndex.Visibility.all(), context));
        assertThrows(FormatException.class, () -> person.lookupPrimaryKey(key, 0, context));
        assertThrows(
            FormatException.class,
            () -> person.lookupSecondary("_PK", key, 0, new long[1], 1, context));
        assertThrows(FormatException.class, () -> opened.store().newReadContext(governor));
      }
      assertThrows(FormatException.class, () -> person.storageIndex("_PK"));
      context.close();
      opened.file().close();
    }
  }
}
