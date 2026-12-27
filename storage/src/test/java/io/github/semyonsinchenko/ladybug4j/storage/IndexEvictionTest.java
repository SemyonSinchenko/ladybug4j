package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexAccessMode;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexDescriptor;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexMetrics;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** The index store as the {@code DERIVED} evictor: pin safety, slot reset, rebuild, and close. */
class IndexEvictionTest {

  private static final Duration WAIT = Duration.ofSeconds(10);

  /** A store over the index fixture with native gates closed, under a {@code DERIVED} holder. */
  private record Derived(
      MemoryManager manager,
      MemoryGovernor governor,
      MemoryGovernor keys,
      MemoryScope scope,
      IndexFixtures.Opened opened)
      implements AutoCloseable {

    static Derived open(long budget, IndexCapabilities capabilities) {
      return open(budget, capabilities, WAIT);
    }

    static Derived open(long budget, IndexCapabilities capabilities, Duration memoryWait) {
      return open(
          budget,
          capabilities,
          memoryWait,
          IndexStore.DEFAULT_REBUILD_RETRY_BACKOFF,
          System::nanoTime);
    }

    static Derived open(
        long budget,
        IndexCapabilities capabilities,
        Duration memoryWait,
        Duration retryBackoff,
        LongSupplier clock) {
      MemoryManager manager = new MemoryManager(budget, budget, memoryWait);
      MemoryGovernor governor =
          MemoryGovernor.child(
              manager, MemoryPool.DERIVED, "rebuilt indexes", budget, 0, new MemoryMetrics());
      MemoryScope scope = MemoryScope.create("index-eviction", ScopeRole.QUERY);
      IndexFixtures.Opened opened =
          IndexFixtures.open("index-db", governor, scope, capabilities, retryBackoff, clock);
      MemoryGovernor keys = new MemoryGovernor(64L << 20, new MemoryMetrics());
      return new Derived(manager, governor, keys, scope, opened);
    }

    IndexStore store() {
      return opened.store();
    }

    NodeTable person() {
      return opened.table("Person");
    }

    IndexSlot slot(String name) {
      return store().slot(person().tableId(), name);
    }

    long derivedBytes() {
      return manager.status().pool(MemoryPool.DERIVED).currentBytes();
    }

    ValueVector longKey(long value) {
      return IndexStoreSmokeTest.longVector(keys, scope, value);
    }

    ValueVector stringKey(String value) {
      return IndexStoreSmokeTest.stringVector(keys, scope, value);
    }

    @Override
    public void close() {
      opened.close();
      scope.close();
      governor.close();
    }
  }

  @Test
  void evictionReportsExactlyTheReleasedBytesAndResetsTheSlot() {
    String hashBefore = IndexFixtures.sha256(IndexFixtures.database());
    try (Derived db = Derived.open(64L << 20, IndexCapabilities.CLOSED);
        ValueVector key = db.longKey(42);
        IndexReadContext context = db.store().newReadContext(db.keys())) {
      NodeTable person = db.person();
      assertEquals(41, person.lookupPrimaryKey(key, 0, context));
      context.endWindow();
      IndexSlot slot = db.slot("_PK");
      long indexBytes = slot.published().residency().bytes();
      long derivedBefore = db.derivedBytes();
      assertEquals(indexBytes, derivedBefore);

      long released = db.store().evict(MemoryPool.DERIVED, 1);
      assertEquals(indexBytes, released);
      assertEquals(derivedBefore - released, db.derivedBytes());
      assertEquals(0, db.governor().holder().bytes());
      assertNull(slot.published());

      IndexDescriptor evicted = person.indexDescriptor("_PK");
      assertEquals(IndexAccessMode.REBUILT, evicted.plannedMode());
      assertEquals(IndexAccessMode.SCAN, evicted.effectiveMode());
      assertTrue(evicted.selectable());
      assertEquals(IndexDescriptor.EVICTED_REASON, evicted.accessPath().reason());
      assertEquals(1, slot.metrics().evictions());
      assertEquals(0, slot.metrics().rebuildBytes());

      assertEquals(41, person.lookupPrimaryKey(key, 0, context));
      IndexDescriptor rebuilt = person.indexDescriptor("_PK");
      assertEquals(IndexAccessMode.REBUILT, rebuilt.effectiveMode());
      assertEquals("rebuilt after eviction", rebuilt.accessPath().reason());
      assertEquals(1, slot.metrics().evictions());
      assertEquals(2, slot.metrics().rebuilds());
      assertEquals(indexBytes, slot.metrics().rebuildBytes());
      assertEquals(indexBytes, db.derivedBytes());
    }
    assertEquals(hashBefore, IndexFixtures.sha256(IndexFixtures.database()));
    assertEquals(IndexFixtures.databaseSha256(), hashBefore);
  }

  @Test
  void aPinnedIndexIsNeverReleased() {
    try (Derived db = Derived.open(64L << 20, IndexCapabilities.CLOSED);
        ValueVector key = db.longKey(42);
        IndexReadContext context = db.store().newReadContext(db.keys())) {
      NodeTable person = db.person();
      assertEquals(41, person.lookupPrimaryKey(key, 0, context));
      OwnedIndex pinned = db.slot("_PK").published();
      long derived = db.derivedBytes();
      assertEquals(0, db.store().evict(MemoryPool.DERIVED, Long.MAX_VALUE));
      assertSame(pinned, db.slot("_PK").published());
      assertEquals(derived, db.derivedBytes());
      assertEquals(41, person.lookupPrimaryKey(key, 0, context));
      assertEquals(IndexAccessMode.REBUILT, person.indexDescriptor("_PK").effectiveMode());
      context.endWindow();
      assertEquals(derived, db.store().evict(MemoryPool.DERIVED, Long.MAX_VALUE));
    }
  }

  @Test
  @Timeout(30)
  void aBusyLoadLockMakesEvictionReturnZeroWithoutWaiting() throws Exception {
    try (Derived db = Derived.open(64L << 20, IndexCapabilities.CLOSED);
        ValueVector key = db.longKey(42);
        IndexReadContext context = db.store().newReadContext(db.keys())) {
      assertEquals(41, db.person().lookupPrimaryKey(key, 0, context));
      context.endWindow();
      CountDownLatch locked = new CountDownLatch(1);
      CountDownLatch release = new CountDownLatch(1);
      Thread holder =
          new Thread(
              () -> {
                db.slot("_PK").loadLock().lock();
                try {
                  locked.countDown();
                  release.await(20, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                  Thread.currentThread().interrupt();
                } finally {
                  db.slot("_PK").loadLock().unlock();
                }
              });
      holder.start();
      try {
        assertTrue(locked.await(10, TimeUnit.SECONDS));
        long start = System.nanoTime();
        assertEquals(0, db.store().evict(MemoryPool.DERIVED, Long.MAX_VALUE));
        assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(1), "never waits");
      } finally {
        release.countDown();
        holder.join(TimeUnit.SECONDS.toMillis(10));
      }
      assertFalse(holder.isAlive());
      assertTrue(db.store().evict(MemoryPool.DERIVED, Long.MAX_VALUE) > 0);
    }
  }

  @Test
  void nativeSlotsAreNeverEvicted() {
    try (Derived db = Derived.open(64L << 20, IndexCapabilities.OPEN);
        ValueVector key = db.longKey(42);
        IndexReadContext context = db.store().newReadContext(db.keys())) {
      assertEquals(41, db.person().lookupPrimaryKey(key, 0, context));
      context.endWindow();
      OwnedIndex loaded = db.slot("_PK").published();
      assertEquals(IndexAccessMode.NATIVE, db.person().indexDescriptor("_PK").effectiveMode());
      assertEquals(0, db.store().evict(MemoryPool.DERIVED, Long.MAX_VALUE));
      assertSame(loaded, db.slot("_PK").published());
      assertEquals(IndexAccessMode.NATIVE, db.person().indexDescriptor("_PK").effectiveMode());
      assertEquals(0, db.slot("_PK").metrics().evictions());
    }
  }

  @Test
  void otherPoolsAndAClosedStoreEvictNothing() {
    Derived db = Derived.open(64L << 20, IndexCapabilities.CLOSED);
    try (ValueVector key = db.longKey(42);
        IndexReadContext context = db.store().newReadContext(db.keys())) {
      assertEquals(41, db.person().lookupPrimaryKey(key, 0, context));
      context.endWindow();
      assertEquals(0, db.store().evict(MemoryPool.PAGE_CACHE, Long.MAX_VALUE));
    } finally {
      db.close();
    }
    assertEquals(0, db.store().evict(MemoryPool.DERIVED, Long.MAX_VALUE));
  }

  @Test
  void leastRecentlyPinnedIndexIsEvictedFirst() throws Exception {
    try (Derived db = Derived.open(64L << 20, IndexCapabilities.CLOSED);
        ValueVector id = db.longKey(42);
        ValueVector name = db.stringKey("Alice");
        IndexReadContext context = db.store().newReadContext(db.keys())) {
      NodeTable person = db.person();
      long[] out = new long[64];
      assertEquals(41, person.lookupPrimaryKey(id, 0, context));
      context.endWindow();
      Thread.sleep(2);
      assertEquals(
          49, person.lookupSecondary("personFirstName", name, 0, out, out.length, context));
      context.endWindow();
      long primaryBytes = db.slot("_PK").published().residency().bytes();
      assertEquals(primaryBytes, db.store().evict(MemoryPool.DERIVED, 1));
      assertNull(db.slot("_PK").published());
      assertTrue(db.slot("personFirstName").published() != null);
    }
  }

  @Test
  void selfEvictionReplacesAnIdleIndexWithinTheShare() {
    long[] sizes = standaloneRebuildPeaks();
    long firstBytes = sizes[0];
    long secondPeak = sizes[1];
    // The DERIVED share fits either rebuild alone, but not the first index beside the second.
    long share = Math.max(sizes[2], secondPeak) + 1024;
    assertTrue(firstBytes + secondPeak > share, "fixture precondition");
    long budget = share * 10;
    try (Derived db = Derived.open(budget, IndexCapabilities.CLOSED);
        ValueVector first = db.stringKey("Alice");
        ValueVector second = db.stringKey("Smith");
        IndexReadContext context = db.store().newReadContext(db.keys())) {
      assertEquals(share, db.manager().shareBytes(MemoryPool.DERIVED));
      NodeTable person = db.person();
      long[] out = new long[128];
      assertEquals(
          49, person.lookupSecondary("personFirstName", first, 0, out, out.length, context));
      context.endWindow();
      int found = person.lookupSecondary("personLastName", second, 0, out, out.length, context);
      assertTrue(found > 0);
      context.endWindow();
      assertEquals(
          IndexAccessMode.REBUILT, person.indexDescriptor("personLastName").effectiveMode());
      assertEquals(
          IndexDescriptor.EVICTED_REASON,
          person.indexDescriptor("personFirstName").accessPath().reason());
      assertTrue(db.manager().status().pool(MemoryPool.DERIVED).highWaterBytes() <= share);
      assertEquals(db.slot("personLastName").published().residency().bytes(), db.derivedBytes());
    }
  }

  @Test
  void pinnedIndexesForceTheScanFallback() {
    long[] sizes = standaloneRebuildPeaks();
    long share = Math.max(sizes[2], sizes[1]) + 1024;
    try (Derived db = Derived.open(share * 10, IndexCapabilities.CLOSED);
        ValueVector first = db.stringKey("Alice");
        ValueVector second = db.stringKey("Smith");
        IndexReadContext context = db.store().newReadContext(db.keys())) {
      NodeTable person = db.person();
      long[] out = new long[128];
      assertEquals(
          49, person.lookupSecondary("personFirstName", first, 0, out, out.length, context));
      long pinnedBytes = db.derivedBytes();
      assertTrue(
          person.storageIndex("personLastName") == null, "the rebuild beside a pin is denied");
      IndexDescriptor fallback = person.indexDescriptor("personLastName");
      assertEquals(IndexAccessMode.SCAN, fallback.effectiveMode());
      assertTrue(fallback.accessPath().reason().contains("rebuild denied"), fallback.toString());
      assertEquals(pinnedBytes, db.derivedBytes(), "nothing of the denied rebuild stays reserved");
      assertEquals(
          IndexAccessMode.REBUILT, person.indexDescriptor("personFirstName").effectiveMode());
      assertEquals(
          49, person.lookupSecondary("personFirstName", first, 0, out, out.length, context));
    }
  }

  /**
   * A budget-denied rebuild is retried by the planner's access-path read only after its back-off
   * and once its pool has the denied bytes free; the reason states the remaining back-off, and the
   * slot counts denials and retries.
   */
  @Test
  void aDeniedRebuildIsRetriedAfterItsBackOffOnceTheBytesAreFree() {
    long[] sizes = standaloneRebuildPeaks();
    long share = Math.max(sizes[2], sizes[1]) + 1024;
    AtomicLong clock = new AtomicLong();
    Duration backoff = Duration.ofMillis(1000);
    try (Derived db =
            Derived.open(share * 10, IndexCapabilities.CLOSED, WAIT, backoff, clock::get);
        ValueVector first = db.stringKey("Alice");
        ValueVector second = db.stringKey("Smith");
        IndexReadContext context = db.store().newReadContext(db.keys())) {
      NodeTable person = db.person();
      long[] out = new long[128];
      assertEquals(
          49, person.lookupSecondary("personFirstName", first, 0, out, out.length, context));
      // Denied beside the pinned index: the lookup degrades to a scan of the key column.
      int expected = person.lookupSecondary("personLastName", second, 0, out, out.length, context);
      assertTrue(expected > 0);
      long[] scanned = java.util.Arrays.copyOf(out, expected);
      IndexMetrics.Snapshot read = context.metrics().snapshot();
      assertEquals(1, read.rebuildDenials());
      assertEquals(1, read.scanLookups());
      assertEquals(IndexAccessMode.SCAN, read.mode());
      context.endWindow();
      IndexSlot slot = db.slot("personLastName");
      assertEquals(1, slot.metrics().rebuildDenials());
      assertTrue(
          person
              .indexDescriptor("personLastName")
              .accessPath()
              .reason()
              .startsWith("rebuild denied; retry after 1000 ms"),
          person.indexDescriptor("personLastName").accessPath().reason());

      clock.addAndGet(Duration.ofMillis(400).toNanos());
      assertEquals(0, person.retryDeniedIndexRebuilds(), "the back-off has not passed");
      assertTrue(
          person
              .indexDescriptor("personLastName")
              .accessPath()
              .reason()
              .startsWith("rebuild denied; retry after 600 ms"));

      clock.addAndGet(Duration.ofMillis(600).toNanos());
      MemoryManager.Holder hog = fillBudget(db.manager());
      assertEquals(0, person.retryDeniedIndexRebuilds(), "the pool lacks the denied bytes");
      assertEquals(0, slot.metrics().rebuildRetries());
      assertTrue(
          person
              .indexDescriptor("personLastName")
              .accessPath()
              .reason()
              .startsWith("rebuild denied; retry after 0 ms"));
      db.manager().release(hog, hog.bytes());
      hog.close();
      db.store().evict(MemoryPool.DERIVED, Long.MAX_VALUE);

      assertEquals(1, person.retryDeniedIndexRebuilds());
      IndexDescriptor retried = person.indexDescriptor("personLastName");
      assertEquals(IndexAccessMode.REBUILT, retried.effectiveMode());
      assertTrue(retried.selectable());
      assertFalse(retried.scanLookups());
      assertEquals("rebuilt on retry after a denied rebuild", retried.accessPath().reason());
      assertEquals(1, slot.metrics().rebuildRetries());
      assertEquals(1, slot.metrics().rebuildDenials());
      assertEquals(0, person.retryDeniedIndexRebuilds(), "nothing left to retry");
      try (IndexReadContext after = db.store().newReadContext(db.keys())) {
        assertEquals(
            expected,
            person.lookupSecondary("personLastName", second, 0, out, out.length, after),
            "the rebuilt index returns the offsets the scan returned");
        assertEquals(0, after.metrics().snapshot().scanLookups());
        assertArrayEquals(scanned, java.util.Arrays.copyOf(out, expected));
      }
    }
  }

  @Test
  void aRetryDeniedAgainStartsANewBackOff() {
    long[] sizes = standaloneRebuildPeaks();
    long share = Math.max(sizes[2], sizes[1]) + 1024;
    AtomicLong clock = new AtomicLong();
    try (Derived db =
            Derived.open(
                share * 10, IndexCapabilities.CLOSED, WAIT, Duration.ofSeconds(1), clock::get);
        ValueVector first = db.stringKey("Alice");
        IndexReadContext context = db.store().newReadContext(db.keys())) {
      NodeTable person = db.person();
      long[] out = new long[128];
      assertEquals(
          49, person.lookupSecondary("personFirstName", first, 0, out, out.length, context));
      assertNull(person.storageIndex("personLastName"));
      IndexSlot slot = db.slot("personLastName");
      assertEquals(1, slot.metrics().rebuildDenials());
      clock.addAndGet(Duration.ofSeconds(1).toNanos());
      // The first index stays pinned: the denied reservation's bytes are free once the partial
      // rebuild released its own, so the retry runs, and the whole rebuild is denied again.
      assertEquals(1, person.retryDeniedIndexRebuilds());
      assertEquals(1, slot.metrics().rebuildRetries());
      assertEquals(2, slot.metrics().rebuildDenials());
      assertTrue(
          person
              .indexDescriptor("personLastName")
              .accessPath()
              .reason()
              .startsWith("rebuild denied; retry after 1000 ms"));
      assertTrue(person.indexDescriptor("personLastName").scanLookups());
      assertEquals(0, person.retryDeniedIndexRebuilds(), "a new back-off runs");
      assertEquals(
          IndexAccessMode.REBUILT, person.indexDescriptor("personFirstName").effectiveMode());
    }
  }

  @Test
  void cleanCloseReleasesEveryRebuiltByte() {
    Derived db = Derived.open(64L << 20, IndexCapabilities.CLOSED);
    try (ValueVector key = db.longKey(42);
        IndexReadContext context = db.store().newReadContext(db.keys())) {
      assertEquals(41, db.person().lookupPrimaryKey(key, 0, context));
    }
    assertTrue(db.governor().holder().bytes() > 0);
    db.close();
    assertEquals(0, db.governor().holder().bytes());
    assertEquals(0, db.derivedBytes());
  }

  @Test
  void anIndexPinnedAtCloseIsReleasedByItsLastUnpin() {
    Derived db = Derived.open(64L << 20, IndexCapabilities.CLOSED);
    ValueVector key = db.longKey(42);
    IndexReadContext context = db.store().newReadContext(db.keys());
    assertEquals(41, db.person().lookupPrimaryKey(key, 0, context));
    RebuiltIndexResidency residency = db.slot("_PK").published().residency();
    long held = residency.bytes();
    key.close();
    db.close();
    assertEquals(held, db.governor().holder().bytes(), "a pinned index keeps its bytes");
    assertFalse(residency.released());
    assertFalse(residency.tryPin(), "no new pin after close");
    context.endWindow();
    assertTrue(residency.released());
    assertEquals(0, db.governor().holder().bytes());
    assertEquals(0, db.derivedBytes());
    context.close();
  }

  @Test
  @Timeout(60)
  void anExecutionReservationWaitsWhileTheOnlyRebuiltIndexIsPinned() throws Exception {
    try (Derived db = Derived.open(64L << 20, IndexCapabilities.CLOSED, Duration.ofSeconds(20));
        ValueVector key = db.longKey(42);
        IndexReadContext context = db.store().newReadContext(db.keys())) {
      db.manager().registerEvictor(MemoryPool.DERIVED, db.store());
      assertEquals(41, db.person().lookupPrimaryKey(key, 0, context));
      OwnedIndex pinned = db.slot("_PK").published();
      long rebuilt = pinned.residency().bytes();
      MemoryManager.Holder hog = fillBudget(db.manager());
      MemoryManager.Holder request = db.manager().createHolder("request", MemoryPool.EXECUTION);
      CompletableFuture<Void> reservation =
          CompletableFuture.runAsync(() -> db.manager().reserve(request, rebuilt));
      awaitExecutionWait(db.manager());
      assertFalse(reservation.isDone(), "the reservation waits instead of releasing a pin");
      assertSame(pinned, db.slot("_PK").published());
      assertEquals(rebuilt, db.derivedBytes());
      assertEquals(41, db.person().lookupPrimaryKey(key, 0, context), "the reader stays correct");
      // Ending the window lets the waiting reservation's next poll evict the index.
      context.endWindow();
      reservation.get(10, TimeUnit.SECONDS);
      assertNull(db.slot("_PK").published());
      assertEquals(0, db.derivedBytes());
      assertEquals(1, db.manager().status().pool(MemoryPool.DERIVED).evictionCount());
      db.manager().release(request, request.bytes());
      request.close();
      db.manager().release(hog, hog.bytes());
      hog.close();
    }
  }

  @Test
  @Timeout(60)
  void aBusyLoadLockSendsTheReservationToItsRetryAndBoundedWait() throws Exception {
    try (Derived db = Derived.open(64L << 20, IndexCapabilities.CLOSED, Duration.ofSeconds(20));
        ValueVector key = db.longKey(42);
        IndexReadContext context = db.store().newReadContext(db.keys())) {
      db.manager().registerEvictor(MemoryPool.DERIVED, db.store());
      assertEquals(41, db.person().lookupPrimaryKey(key, 0, context));
      context.endWindow();
      long rebuilt = db.slot("_PK").published().residency().bytes();
      MemoryManager.Holder hog = fillBudget(db.manager());
      MemoryManager.Holder request = db.manager().createHolder("request", MemoryPool.EXECUTION);
      CountDownLatch locked = new CountDownLatch(1);
      CountDownLatch release = new CountDownLatch(1);
      Thread loader =
          new Thread(
              () -> {
                db.slot("_PK").loadLock().lock();
                try {
                  locked.countDown();
                  release.await(20, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                  Thread.currentThread().interrupt();
                } finally {
                  db.slot("_PK").loadLock().unlock();
                }
              });
      loader.start();
      CompletableFuture<Void> reservation;
      try {
        assertTrue(locked.await(10, TimeUnit.SECONDS));
        reservation = CompletableFuture.runAsync(() -> db.manager().reserve(request, rebuilt));
        awaitExecutionWait(db.manager());
        assertFalse(reservation.isDone(), "a busy slot sends the reservation to its wait");
        assertEquals(rebuilt, db.derivedBytes());
        assertEquals(0, db.manager().status().pool(MemoryPool.DERIVED).evictionCount());
      } finally {
        release.countDown();
        loader.join(TimeUnit.SECONDS.toMillis(10));
      }
      assertFalse(loader.isAlive());
      // Once the lock is free, a later poll of the wait evicts the index and admits.
      reservation.get(10, TimeUnit.SECONDS);
      assertEquals(0, db.derivedBytes());
      assertEquals(1, db.manager().status().pool(MemoryPool.DERIVED).evictionCount());
      db.manager().release(request, request.bytes());
      request.close();
      db.manager().release(hog, hog.bytes());
      hog.close();
    }
  }

  /** Fills the free budget with an {@code EXECUTION} holder. */
  private static MemoryManager.Holder fillBudget(MemoryManager manager) {
    MemoryManager.Holder hog = manager.createHolder("hog", MemoryPool.EXECUTION);
    manager.reserve(hog, manager.budgetBytes() - manager.totalBytes());
    return hog;
  }

  /** Waits until {@code EXECUTION} counted a wait; bounded. */
  private static void awaitExecutionWait(MemoryManager manager) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    while (manager.status().pool(MemoryPool.EXECUTION).waitCount() < 1) {
      assertTrue(System.nanoTime() < deadline, "no reservation started waiting");
      Thread.sleep(5);
    }
  }

  /**
   * Standalone rebuild sizes under an ample budget: the first index's resident bytes, the second
   * index's peak governed bytes, and the first index's peak.
   */
  private static long[] standaloneRebuildPeaks() {
    long[] out = new long[3];
    String[][] cases = {{"personFirstName", "Alice"}, {"personLastName", "Smith"}};
    for (int i = 0; i < cases.length; i++) {
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryGovernor governor = new MemoryGovernor(64L << 20, metrics);
      try (MemoryScope scope = MemoryScope.create("rebuild-peak", ScopeRole.QUERY);
          IndexFixtures.Opened opened =
              IndexFixtures.open("index-db", governor, scope, IndexCapabilities.CLOSED)) {
        NodeTable person = opened.table("Person");
        assertTrue(person.storageIndex(cases[i][0]) != null);
        long peak = metrics.highWaterBytes();
        if (i == 0) {
          out[0] =
              opened.store().slot(person.tableId(), cases[i][0]).published().residency().bytes();
          out[2] = peak;
        } else {
          out[1] = peak;
        }
      }
    }
    return out;
  }
}
