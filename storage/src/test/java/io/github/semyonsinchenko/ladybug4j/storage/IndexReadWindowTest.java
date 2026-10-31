package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import org.junit.jupiter.api.Test;

/** Read windows pin rebuilt indexes; stale references fail; context scratch is the caller's. */
class IndexReadWindowTest {

  @Test
  void oneWindowPinsAnIndexOnceAcrossLookups() {
    try (MemoryScope scope = MemoryScope.create("window-pins", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(256L << 20, new MemoryMetrics());
      try (IndexFixtures.Opened opened =
              IndexFixtures.open("index-db", governor, scope, IndexCapabilities.CLOSED);
          IndexReadContext context = opened.store().newReadContext(governor);
          ValueVector key = IndexStoreSmokeTest.longVector(governor, scope, 42)) {
        NodeTable person = opened.table("Person");
        assertEquals(41, person.lookupPrimaryKey(key, 0, context));
        RebuiltIndexResidency residency = residency(opened, person, "_PK");
        for (int i = 0; i < 5; i++) {
          assertEquals(41, person.lookupPrimaryKey(key, 0, context));
          assertEquals(1, residency.pins(), "a re-pin takes no atomic step");
        }
        assertEquals(1, context.pinnedIndexes());
        context.endWindow();
        assertEquals(0, residency.pins());
        assertEquals(0, context.pinnedIndexes());
        assertEquals(41, person.lookupPrimaryKey(key, 0, context));
        assertEquals(1, residency.pins(), "the next lookup starts a new window");
      }
    }
  }

  @Test
  void closeUnpinsEveryIndexEvenAfterAFailedLookup() {
    try (MemoryScope scope = MemoryScope.create("window-close", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(256L << 20, new MemoryMetrics());
      try (IndexFixtures.Opened opened =
              IndexFixtures.open("index-db", governor, scope, IndexCapabilities.CLOSED);
          ValueVector id = IndexStoreSmokeTest.longVector(governor, scope, 42);
          ValueVector name = IndexStoreSmokeTest.stringVector(governor, scope, "Alice")) {
        NodeTable person = opened.table("Person");
        IndexReadContext context = opened.store().newReadContext(governor);
        assertEquals(41, person.lookupPrimaryKey(id, 0, context));
        StorageIndex firstName = person.storageIndex("personFirstName");
        RuntimeException visibilityFailure = new IllegalStateException("visibility failed");
        assertThrows(
            IllegalStateException.class,
            () ->
                firstName.lookupAll(
                    name,
                    0,
                    new long[4],
                    4,
                    offset -> {
                      throw visibilityFailure;
                    },
                    context));
        RebuiltIndexResidency primary = residency(opened, person, "_PK");
        RebuiltIndexResidency secondary = residency(opened, person, "personFirstName");
        assertEquals(1, primary.pins());
        assertEquals(1, secondary.pins(), "the failed lookup pinned before it failed");
        context.close();
        assertEquals(0, primary.pins());
        assertEquals(0, secondary.pins());
        assertThrows(IllegalStateException.class, () -> person.lookupPrimaryKey(id, 0, context));
        assertEquals(0, primary.pins());
      }
    }
  }

  @Test
  void aStaleReferenceToAnEvictedIndexFailsWithoutReading() {
    try (MemoryScope scope = MemoryScope.create("window-stale", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(256L << 20, new MemoryMetrics());
      try (IndexFixtures.Opened opened =
              IndexFixtures.open("index-db", governor, scope, IndexCapabilities.CLOSED);
          IndexReadContext context = opened.store().newReadContext(governor);
          ValueVector key = IndexStoreSmokeTest.longVector(governor, scope, 42)) {
        NodeTable person = opened.table("Person");
        StorageIndex stale = person.storageIndex("_PK");
        IndexSlot slot = opened.store().slot(person.tableId(), "_PK");
        assertTrue(slot.tryEvict() > 0);
        long[] out = {-7};
        IllegalStateException failure =
            assertThrows(
                IllegalStateException.class,
                () -> out[0] = stale.lookupPrimary(key, 0, StorageIndex.Visibility.all(), context));
        assertTrue(failure.getMessage().contains("released"), failure.getMessage());
        assertEquals(-7, out[0], "no offset is published");
        assertEquals(0, context.pinnedIndexes());
        assertEquals(41, person.lookupPrimaryKey(key, 0, context), "the store rebuilds it");
      }
    }
  }

  @Test
  void aLookupThatRebuildsAnIndexHoldsItsPinBeforeAnyEvictionCanRun() {
    try (MemoryScope scope = MemoryScope.create("window-rebuild-pin", ScopeRole.QUERY)) {
      MemoryGovernor governor = new MemoryGovernor(256L << 20, new MemoryMetrics());
      try (IndexFixtures.Opened opened =
              IndexFixtures.open("index-db", governor, scope, IndexCapabilities.CLOSED);
          IndexReadContext context = opened.store().newReadContext(governor);
          ValueVector key = IndexStoreSmokeTest.longVector(governor, scope, 42)) {
        NodeTable person = opened.table("Person");
        IndexSlot slot = opened.store().slot(person.tableId(), "_PK");
        for (int round = 0; round < 3; round++) {
          // The first round builds the index, the others rebuild it after an eviction; either
          // way the lookup returns it already pinned, so an eviction attempted before the read
          // releases nothing.
          OwnedIndex index = slot.lookupIndex(context);
          assertEquals(1, index.residency().pins(), "round " + round);
          assertEquals(0, slot.tryEvict(), "round " + round);
          assertEquals(
              41,
              index.lookupPrimary(key, 0, StorageIndex.Visibility.all(), context),
              "round " + round);
          context.endWindow();
          assertTrue(slot.tryEvict() > 0, "round " + round);
        }
        assertEquals(3, slot.metrics().evictions());
      }
    }
  }

  @Test
  void contextScratchIsChargedToTheCallersGovernor() {
    try (MemoryScope scope = MemoryScope.create("window-governor", ScopeRole.QUERY)) {
      MemoryGovernor storeGovernor = new MemoryGovernor(256L << 20, new MemoryMetrics());
      MemoryGovernor queryGovernor = new MemoryGovernor(256L << 20, new MemoryMetrics());
      try (IndexFixtures.Opened opened =
              IndexFixtures.open("index-db", storeGovernor, scope, IndexCapabilities.CLOSED);
          ValueVector key = IndexStoreSmokeTest.longVector(queryGovernor, scope, 42)) {
        NodeTable person = opened.table("Person");
        long queryBefore = queryGovernor.outstandingBytes();
        long storeBefore = storeGovernor.outstandingBytes();
        IndexReadContext context = person.newIndexReadContext(queryGovernor);
        assertTrue(context.reservedBytes() > 0);
        assertEquals(queryBefore + context.reservedBytes(), queryGovernor.outstandingBytes());
        assertEquals(storeBefore, storeGovernor.outstandingBytes());
        assertEquals(41, person.lookupPrimaryKey(key, 0, context));
        long rebuilt = residency(opened, person, "_PK").bytes();
        assertTrue(storeGovernor.outstandingBytes() >= storeBefore + rebuilt);
        assertEquals(queryBefore + context.reservedBytes(), queryGovernor.outstandingBytes());
        context.close();
        assertEquals(queryBefore, queryGovernor.outstandingBytes());
      }
    }
  }

  static RebuiltIndexResidency residency(
      IndexFixtures.Opened opened, NodeTable table, String name) {
    return opened.store().slot(table.tableId(), name).published().residency();
  }
}
