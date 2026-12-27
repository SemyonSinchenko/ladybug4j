package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanMetrics;
import io.github.semyonsinchenko.ladybug4j.storage.model.TemporalAdjacencyBounds;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ReadSnapshot;
import io.github.semyonsinchenko.ladybug4j.storage.spi.RelTableSource;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Lifetime of temporal adjacencies: builds over in-memory tables and native CSR fixtures in both
 * directions with deleted edges, validation before publication, cancellation mid-build with no
 * bytes left, eviction under {@code DERIVED} pressure with and without pins and the rebuild after
 * it, two concurrent first users, memory denial, a disabled store, an unsupported property type,
 * and a malformed native adjacency.
 */
class TemporalAdjacencyStoreTest {

  private static final Runnable NO_CANCELLATION = () -> {};

  /** A store over a {@code DERIVED} holder of a managed budget. */
  private record Derived(
      MemoryManager manager,
      MemoryGovernor governor,
      MemoryScope scope,
      TemporalAdjacencyStore store)
      implements AutoCloseable {

    static Derived open(long budget, long derivedLimit) {
      MemoryManager manager = new MemoryManager(budget, budget, Duration.ofSeconds(5));
      MemoryGovernor governor =
          MemoryGovernor.child(
              manager,
              MemoryPool.DERIVED,
              "temporal adjacency",
              derivedLimit,
              0,
              new MemoryMetrics());
      MemoryScope scope = MemoryScope.create("temporal-adjacency-store", ScopeRole.QUERY);
      TemporalAdjacencyStore store = new TemporalAdjacencyStore(governor, scope, true);
      manager.registerEvictor(MemoryPool.DERIVED, store);
      return new Derived(manager, governor, scope, store);
    }

    long derivedBytes() {
      return manager.status().pool(MemoryPool.DERIVED).currentBytes();
    }

    @Override
    public void close() {
      store.close();
      scope.close();
      governor.close();
    }
  }

  private static TemporalAdjacencyKey key(
      RelTableSource source, RelDirection direction, int column) {
    return new TemporalAdjacencyKey(source.relTableId(), direction, column);
  }

  /** Attaches through a fresh window and returns it; the caller closes it. */
  private static TemporalAdjacencyWindow attach(
      TemporalAdjacencyStore store, TemporalAdjacencyKey key, RelTableSource source) {
    TemporalAdjacencyWindow window = new TemporalAdjacencyWindow(TemporalAdjacencyBounds.ALL, 0, 1);
    store.attach(key, source, InMemoryReads.snapshot(), NO_CANCELLATION, window);
    return window;
  }

  /** Every committed edge of the plain extend, per bound node, as its value-sorted positions. */
  private static void assertMatchesPlainExtend(
      TemporalAdjacency adjacency,
      RelTableSource source,
      ReadSnapshot snapshot,
      RelDirection direction,
      int column,
      MemoryGovernor governor,
      MemoryScope scope) {
    long nodes = source.boundRowCount(direction);
    assertEquals(nodes, adjacency.boundNodeCount());
    assertEquals(
        source.count(snapshot, new GovernedMemory(governor, scope), direction, 0, nodes),
        adjacency.entryCount());
    long[] all = new long[nodes == 0 ? 0 : (int) nodes];
    for (int i = 0; i < all.length; i++) {
      all[i] = i;
    }
    List<String> plain =
        TemporalAdjacencyFixtures.extend(
            source,
            snapshot,
            direction,
            List.of(0, column),
            null,
            null,
            all,
            governor,
            scope,
            new ScanMetrics());
    long entry = 0;
    for (long node = 0; node < nodes; node++) {
      assertEquals(entry, adjacency.entryStart(node), "node " + node);
      for (long e = adjacency.entryStart(node) + 1; e < adjacency.entryEnd(node); e++) {
        boolean ordered =
            adjacency.isNull(e)
                ? adjacency.isNull(e - 1) ? adjacency.position(e - 1) < adjacency.position(e) : true
                : !adjacency.isNull(e - 1)
                    && (adjacency.value(e - 1) < adjacency.value(e)
                        || (adjacency.value(e - 1) == adjacency.value(e)
                            && adjacency.position(e - 1) < adjacency.position(e)));
        assertTrue(ordered, "entry " + e + " of node " + node);
      }
      entry = adjacency.entryEnd(node);
    }
    assertEquals(plain.size(), entry);
  }

  @Test
  void buildsOverInMemoryTablesInBothDirectionsWithDeletedEdges() {
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    TemporalAdjacencyStore store;
    try (InMemoryTables tables = TemporalAdjacencyFixtures.tables();
        MemoryScope scope = MemoryScope.create("temporal-in-memory", ScopeRole.QUERY)) {
      store = new TemporalAdjacencyStore(governor, scope, true);
      RelTableSource source = tables.relTable("E");
      for (RelDirection direction : List.of(RelDirection.FWD, RelDirection.BWD)) {
        TemporalAdjacencyKey key = key(source, direction, TemporalAdjacencyFixtures.TS);
        try (TemporalAdjacencyWindow window = attach(store, key, source)) {
          assertEquals(TemporalAdjacencyWindow.REBUILT, window.accessPath());
          assertTrue(window.buildNanos() > 0);
          TemporalAdjacency adjacency = window.adjacency();
          assertSame(direction, adjacency.key().direction());
          assertMatchesPlainExtend(
              adjacency,
              source,
              InMemoryReads.snapshot(),
              direction,
              TemporalAdjacencyFixtures.TS,
              governor,
              scope);
          assertTrue(
              adjacency.bytes()
                  >= 16 * adjacency.entryCount() + 8 * (adjacency.boundNodeCount() + 1),
              "16 bytes per entry and 8 per node, rounded up");
        }
        TemporalAdjacencyStore.SlotStatus status = store.status(key);
        assertEquals("RESIDENT", status.state());
        assertEquals("built on first use", status.reason());
        assertEquals(1, status.builds());
        // A second request finds the structure resident and builds nothing.
        try (TemporalAdjacencyWindow again = attach(store, key, source)) {
          assertEquals(TemporalAdjacencyWindow.REBUILT, again.accessPath());
          assertEquals(0, again.buildNanos());
        }
      }
      // One structure per stored direction: the backward one is built from the backward CSR.
      assertTrue(store.status(key(source, RelDirection.FWD, 2)).bytes() > 0);
      assertTrue(store.status(key(source, RelDirection.BWD, 2)).bytes() > 0);
      store.close();
    }
    assertEquals(0, governor.outstandingBytes());
  }

  @Test
  void buildsOverNativeFixturesInBothDirectionsWithDeletedEdges() {
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    for (String[] fixture :
        new String[][] {
          {"csr-scan-db", "knows", "4"},
          {"csr-scan-db", "knows", "2"},
          {"csr-deletes-db", "dr", "2"},
          {"csr-direction-db", "fwd_only", "2"}
        }) {
      try (CsrFixtures.Opened opened = CsrFixtures.open(fixture[0], fixture[1]);
          MemoryScope scope = MemoryScope.create("temporal-native", ScopeRole.QUERY)) {
        RelTable table = opened.table();
        TemporalAdjacencyStore store = new TemporalAdjacencyStore(governor, scope, true);
        int column = Integer.parseInt(fixture[2]);
        for (RelDirection direction : table.storedDirections()) {
          TemporalAdjacencyWindow window =
              new TemporalAdjacencyWindow(TemporalAdjacencyBounds.ALL, 0, 1);
          store.attach(
              key(table, direction, column),
              table,
              TestReads.snapshot(table),
              NO_CANCELLATION,
              window);
          try (window) {
            assertEquals(TemporalAdjacencyWindow.REBUILT, window.accessPath(), fixture[1]);
            assertMatchesPlainExtend(
                window.adjacency(),
                table,
                TestReads.snapshot(table),
                direction,
                column,
                governor,
                scope);
          }
        }
        store.close();
      }
      assertEquals(0, governor.outstandingBytes(), fixture[1]);
    }
  }

  @Test
  @Timeout(60)
  void aCancelledBuildReleasesEveryByteAndTheNextUseBuildsAgain() {
    try (Derived db = Derived.open(1L << 30, 1L << 30);
        InMemoryTables tables = TemporalAdjacencyFixtures.tables()) {
      RelTableSource source = tables.relTable("E");
      TemporalAdjacencyKey key = key(source, RelDirection.FWD, TemporalAdjacencyFixtures.TS);
      AtomicInteger checks = new AtomicInteger();
      RuntimeException cancelled = new IllegalStateException("query cancelled");
      Runnable cancelSecondCheck =
          () -> {
            if (checks.incrementAndGet() == 2) {
              throw cancelled;
            }
          };
      try (TemporalAdjacencyWindow window =
          new TemporalAdjacencyWindow(TemporalAdjacencyBounds.ALL, 0, 1)) {
        RuntimeException failure =
            assertThrows(
                RuntimeException.class,
                () ->
                    db.store()
                        .attach(key, source, InMemoryReads.snapshot(), cancelSecondCheck, window));
        assertSame(cancelled, failure);
        assertFalse(window.isAttached());
      }
      assertEquals(2, checks.get());
      assertEquals(0, db.governor().outstandingBytes(), "bytes after a cancelled build");
      assertEquals(0, db.derivedBytes());
      assertEquals("UNBUILT", db.store().status(key).state());
      try (TemporalAdjacencyWindow window = attach(db.store(), key, source)) {
        assertEquals(TemporalAdjacencyWindow.REBUILT, window.accessPath());
      }
    }
  }

  @Test
  void anInterruptedBuildIsCancelled() {
    try (Derived db = Derived.open(1L << 30, 1L << 30);
        InMemoryTables tables = TemporalAdjacencyFixtures.tables();
        TemporalAdjacencyWindow window =
            new TemporalAdjacencyWindow(TemporalAdjacencyBounds.ALL, 0, 1)) {
      RelTableSource source = tables.relTable("E");
      TemporalAdjacencyKey key = key(source, RelDirection.FWD, TemporalAdjacencyFixtures.TS);
      Thread.currentThread().interrupt();
      try {
        assertThrows(
            IndexCancellation.IndexCancelledException.class,
            () ->
                db.store().attach(key, source, InMemoryReads.snapshot(), NO_CANCELLATION, window));
      } finally {
        Thread.interrupted();
      }
      assertEquals(0, db.governor().outstandingBytes());
      assertEquals("UNBUILT", db.store().status(key).state());
    }
  }

  @Test
  void anUnpinnedStructureIsEvictedUnderPressureAndRebuiltOnNextUse() {
    try (Derived db = Derived.open(64L << 20, 64L << 20);
        InMemoryTables tables = TemporalAdjacencyFixtures.tables()) {
      RelTableSource source = tables.relTable("E");
      TemporalAdjacencyKey key = key(source, RelDirection.FWD, TemporalAdjacencyFixtures.TS);
      long bytes;
      try (TemporalAdjacencyWindow window = attach(db.store(), key, source)) {
        bytes = window.adjacency().bytes();
        assertEquals(bytes, db.derivedBytes());
        // Pinned: derived pressure releases nothing.
        assertEquals(0, db.store().evict(MemoryPool.DERIVED, Long.MAX_VALUE));
        assertEquals(bytes, db.derivedBytes());
        assertEquals("RESIDENT", db.store().status(key).state());
      }
      assertEquals(0, db.store().evict(MemoryPool.PAGE_CACHE, Long.MAX_VALUE));
      assertEquals(bytes, db.store().evict(MemoryPool.DERIVED, 1));
      assertEquals(0, db.derivedBytes());
      TemporalAdjacencyStore.SlotStatus evicted = db.store().status(key);
      assertEquals("UNBUILT", evicted.state());
      assertEquals("evicted", evicted.reason());
      assertEquals(1, evicted.evictions());
      try (TemporalAdjacencyWindow window = attach(db.store(), key, source)) {
        assertEquals(TemporalAdjacencyWindow.REBUILT, window.accessPath());
        assertTrue(window.buildNanos() > 0);
      }
      TemporalAdjacencyStore.SlotStatus rebuilt = db.store().status(key);
      assertEquals("RESIDENT", rebuilt.state());
      assertEquals("rebuilt after eviction", rebuilt.reason());
      assertEquals(2, rebuilt.builds());
      assertEquals(bytes, db.derivedBytes());
    }
  }

  @Test
  void aPinnedStructureStaysUntilItsPinIsReleased() {
    try (Derived db = Derived.open(64L << 20, 64L << 20);
        InMemoryTables tables = TemporalAdjacencyFixtures.tables()) {
      RelTableSource source = tables.relTable("E");
      TemporalAdjacencyKey fwd = key(source, RelDirection.FWD, TemporalAdjacencyFixtures.TS);
      TemporalAdjacencyKey bwd = key(source, RelDirection.BWD, TemporalAdjacencyFixtures.TS);
      TemporalAdjacencyWindow pinned = attach(db.store(), fwd, source);
      long pinnedBytes = pinned.adjacency().bytes();
      try (TemporalAdjacencyWindow other = attach(db.store(), bwd, source)) {
        assertTrue(other.isAttached());
      }
      // Pressure releases only the unpinned backward structure.
      long released = db.store().evict(MemoryPool.DERIVED, Long.MAX_VALUE);
      assertEquals(db.derivedBytes(), pinnedBytes);
      assertTrue(released > 0);
      assertEquals("RESIDENT", db.store().status(fwd).state());
      assertEquals("UNBUILT", db.store().status(bwd).state());
      // A reader keeps reading the pinned structure.
      assertEquals(TemporalAdjacencyFixtures.NODES, pinned.adjacency().boundNodeCount());
      pinned.release();
      assertEquals(pinnedBytes, db.store().evict(MemoryPool.DERIVED, Long.MAX_VALUE));
      assertEquals(0, db.derivedBytes());
    }
  }

  @Test
  void aStructurePinnedAtCloseIsReleasedByItsLastUnpin() {
    Derived db = Derived.open(64L << 20, 64L << 20);
    try (InMemoryTables tables = TemporalAdjacencyFixtures.tables()) {
      RelTableSource source = tables.relTable("E");
      TemporalAdjacencyKey key = key(source, RelDirection.FWD, TemporalAdjacencyFixtures.TS);
      TemporalAdjacencyWindow window = attach(db.store(), key, source);
      db.store().close();
      assertTrue(db.derivedBytes() > 0);
      assertEquals(TemporalAdjacencyFixtures.NODES, window.adjacency().boundNodeCount());
      window.close();
      assertEquals(0, db.derivedBytes());
      try (TemporalAdjacencyWindow closed = attach(db.store(), key, source)) {
        assertEquals(TemporalAdjacencyStore.SCAN_CLOSED, closed.accessPath());
      }
    } finally {
      db.close();
    }
  }

  @Test
  @Timeout(60)
  void twoConcurrentFirstUsersBuildOnceAndTheOtherReadsEveryEdge() throws Exception {
    try (Derived db = Derived.open(1L << 30, 1L << 30);
        InMemoryTables tables = TemporalAdjacencyFixtures.tables()) {
      RelTableSource source = tables.relTable("E");
      TemporalAdjacencyKey key = key(source, RelDirection.FWD, TemporalAdjacencyFixtures.TS);
      CountDownLatch building = new CountDownLatch(1);
      CountDownLatch otherDone = new CountDownLatch(1);
      AtomicInteger checks = new AtomicInteger();
      // The builder's first cancellation check holds the build until the other request is done.
      Runnable holdFirstCheck =
          () -> {
            if (checks.incrementAndGet() == 1) {
              building.countDown();
              try {
                if (!otherDone.await(30, TimeUnit.SECONDS)) {
                  throw new IllegalStateException("the other request did not finish");
                }
              } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(interrupted);
              }
            }
          };
      ExecutorService pool = Executors.newFixedThreadPool(1);
      try {
        Future<String> first =
            pool.submit(
                () -> {
                  try (TemporalAdjacencyWindow window =
                      new TemporalAdjacencyWindow(TemporalAdjacencyBounds.ALL, 0, 1)) {
                    db.store()
                        .attach(key, source, InMemoryReads.snapshot(), holdFirstCheck, window);
                    return window.accessPath();
                  }
                });
        assertTrue(building.await(30, TimeUnit.SECONDS));
        String second;
        try (TemporalAdjacencyWindow window = attach(db.store(), key, source)) {
          second = window.accessPath();
          assertFalse(window.isAttached());
        } finally {
          otherDone.countDown();
        }
        assertEquals("SCAN(being built)", second);
        assertEquals(TemporalAdjacencyWindow.REBUILT, first.get(30, TimeUnit.SECONDS));
        assertEquals(1, db.store().status(key).builds());
      } finally {
        pool.shutdownNow();
        assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS));
      }
    }
  }

  @Test
  void aDeniedBuildFallsBackToScanWithTheReasonAndLeavesNoBytes() {
    try (Derived db = Derived.open(1L << 30, 4096);
        InMemoryTables tables = TemporalAdjacencyFixtures.tables()) {
      RelTableSource source = tables.relTable("E");
      TemporalAdjacencyKey key = key(source, RelDirection.FWD, TemporalAdjacencyFixtures.TS);
      try (TemporalAdjacencyWindow window = attach(db.store(), key, source)) {
        assertFalse(window.isAttached());
        assertTrue(window.accessPath().startsWith("SCAN(memory denied: "), window.accessPath());
      }
      assertEquals(0, db.governor().outstandingBytes());
      TemporalAdjacencyStore.SlotStatus status = db.store().status(key);
      assertEquals("FAILED", status.state());
      // The denial stays disclosed; later requests read every edge without building.
      try (TemporalAdjacencyWindow window = attach(db.store(), key, source)) {
        assertEquals(status.reason(), window.accessPath());
      }
    }
  }

  @Test
  void aDisabledStoreBuildsNothing() {
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    try (InMemoryTables tables = TemporalAdjacencyFixtures.tables();
        MemoryScope scope = MemoryScope.create("temporal-off", ScopeRole.QUERY);
        TemporalAdjacencyStore store = new TemporalAdjacencyStore(governor, scope, false)) {
      RelTableSource source = tables.relTable("E");
      TemporalAdjacencyKey key = key(source, RelDirection.FWD, TemporalAdjacencyFixtures.TS);
      try (TemporalAdjacencyWindow window = attach(store, key, source)) {
        assertEquals(TemporalAdjacencyStore.SCAN_OFF, window.accessPath());
        assertFalse(window.isAttached());
      }
      assertNull(store.status(key));
      assertEquals(0, governor.outstandingBytes());
    }
  }

  @Test
  void anUnsupportedPropertyTypeIsNeverBuilt() {
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    try (InMemoryTables tables = TemporalAdjacencyFixtures.tables();
        MemoryScope scope = MemoryScope.create("temporal-unsupported", ScopeRole.QUERY);
        TemporalAdjacencyStore store = new TemporalAdjacencyStore(governor, scope, true)) {
      RelTableSource source = tables.relTable("E");
      TemporalAdjacencyKey key = key(source, RelDirection.FWD, TemporalAdjacencyFixtures.NOTE);
      try (TemporalAdjacencyWindow window = attach(store, key, source)) {
        assertTrue(
            window.accessPath().startsWith("SCAN(unsupported property type STRING"),
            window.accessPath());
      }
      assertNull(store.status(key));
      assertFalse(
          TemporalAdjacencyStore.supports(source.columnType(TemporalAdjacencyFixtures.NOTE)));
      assertTrue(TemporalAdjacencyStore.supports(source.columnType(TemporalAdjacencyFixtures.DAY)));
      assertThrows(
          IllegalArgumentException.class,
          () -> attach(store, new TemporalAdjacencyKey(999, RelDirection.FWD, 2), source));
    }
  }

  @Test
  void aMalformedNativeAdjacencyFailsTheBuildAndPublishesNothing(@TempDir Path dir) {
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    long[][] lists = {{1, 2}, {0}, {3, 4, 5}};
    try (SyntheticCsrTable.Built built =
            SyntheticCsrTable.relationship("malformed", 23, 2, 3)
                .direction(RelDirection.FWD, lists)
                .rows(3, 6)
                .property("w", SyntheticScanTable.INT64_TYPE)
                .length(RelDirection.FWD, 0, 10)
                .build(dir);
        MemoryScope scope = MemoryScope.create("temporal-malformed", ScopeRole.QUERY);
        TemporalAdjacencyStore store = new TemporalAdjacencyStore(governor, scope, true)) {
      RelTable table = built.open().tables().get(0);
      TemporalAdjacencyKey key = key(table, RelDirection.FWD, 2);
      try (TemporalAdjacencyWindow window =
          new TemporalAdjacencyWindow(TemporalAdjacencyBounds.ALL, 0, 1)) {
        FormatException failure =
            assertThrows(
                FormatException.class,
                () -> store.attach(key, table, TestReads.snapshot(table), NO_CANCELLATION, window));
        assertTrue(failure.getMessage().contains("corrupt CSR window"), failure.getMessage());
        assertFalse(window.isAttached());
      }
      TemporalAdjacencyStore.SlotStatus status = store.status(key);
      assertEquals("FAILED", status.state());
      assertTrue(status.reason().startsWith("SCAN(failed: "), status.reason());
      assertEquals(0, governor.outstandingBytes());
    }
  }

  @Test
  void anEagerBuildReportsTheAccessPath() {
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    try (InMemoryTables tables = TemporalAdjacencyFixtures.tables();
        MemoryScope scope = MemoryScope.create("temporal-eager", ScopeRole.QUERY);
        TemporalAdjacencyStore store = new TemporalAdjacencyStore(governor, scope, true)) {
      RelTableSource source = tables.relTable("E");
      List<String> paths = new ArrayList<>();
      for (RelDirection direction : source.storedDirections()) {
        TemporalAdjacencyKey key = key(source, direction, TemporalAdjacencyFixtures.DAY);
        paths.add(store.build(key, source, InMemoryReads.snapshot(), NO_CANCELLATION));
        assertNotNull(store.status(key));
        assertEquals("RESIDENT", store.status(key).state());
      }
      assertEquals(List.of("REBUILT", "REBUILT"), paths);
    }
  }

  /**
   * The default per-node rule: a list shorter than {@link
   * TemporalAdjacencyWindow#MIN_NARROWED_LIST} or keeping more than one in {@link
   * TemporalAdjacencyWindow#MAX_KEPT_SHARE_DIVISOR} of its edges reads contiguously; the hub's
   * narrow window goes through the structure.
   */
  @Test
  void theDefaultWindowNarrowsOnlyLongSparseLists() {
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    try (InMemoryTables tables = TemporalAdjacencyFixtures.tables();
        MemoryScope scope = MemoryScope.create("temporal-default-window", ScopeRole.QUERY)) {
      TemporalAdjacencyStore store = new TemporalAdjacencyStore(governor, scope, true);
      RelTableSource source = tables.relTable("E");
      TemporalAdjacencyKey key = key(source, RelDirection.FWD, TemporalAdjacencyFixtures.TS);
      // ts values are 1,000,000 + (seed * 7919) % 1000: ten values keep about 1 % of the hub.
      TemporalAdjacencyBounds narrow =
          TemporalAdjacencyBounds.of(true, 1_000_000L, true, true, 1_000_010L, false);
      TemporalAdjacencyBounds wide =
          TemporalAdjacencyBounds.of(true, 1_000_000L, true, true, 1_000_500L, false);
      ScanMetrics metrics = new ScanMetrics();
      try (TemporalAdjacencyWindow window = new TemporalAdjacencyWindow(narrow)) {
        store.attach(key, source, InMemoryReads.snapshot(), NO_CANCELLATION, window);
        assertEquals(TemporalAdjacencyWindow.REBUILT, window.accessPath());
        int hub = window.beginNode(1, metrics);
        assertTrue(
            hub > 0 && hub * TemporalAdjacencyWindow.MAX_KEPT_SHARE_DIVISOR <= 5_000, "" + hub);
        assertEquals(-1, window.beginNode(2, metrics), "a short list reads contiguously");
      }
      try (TemporalAdjacencyWindow window = new TemporalAdjacencyWindow(wide)) {
        store.attach(key, source, InMemoryReads.snapshot(), NO_CANCELLATION, window);
        assertEquals(-1, window.beginNode(1, metrics), "half the hub reads contiguously");
      }
      store.close();
    }
  }

  /**
   * One bound batch whose nodes each read their own range, one of them empty; every node's rows
   * equal its plain rows filtered by that range, every requested column included, in native order.
   */
  @Test
  void eachBoundNodeReadsItsOwnRange() {
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    try (InMemoryTables tables = TemporalAdjacencyFixtures.tables();
        MemoryScope scope = MemoryScope.create("temporal-node-ranges", ScopeRole.QUERY)) {
      TemporalAdjacencyStore store = new TemporalAdjacencyStore(governor, scope, true);
      RelTableSource source = tables.relTable("E");
      List<Integer> columns =
          List.of(0, TemporalAdjacencyFixtures.WEIGHT, TemporalAdjacencyFixtures.TS);
      long[] nodes = {1, 2, 5, 9};
      long[] lows = {10, 0, 7, 30};
      long[] highs = {12, 49, 6, 30};
      List<String> plain =
          TemporalAdjacencyFixtures.extend(
              source,
              InMemoryReads.snapshot(),
              RelDirection.FWD,
              columns,
              null,
              null,
              nodes,
              governor,
              scope,
              new ScanMetrics());
      List<String> expected = new java.util.ArrayList<>();
      for (String row : plain) {
        long node = Long.parseLong(row.substring(0, row.indexOf('|')));
        String[] values = row.substring(row.indexOf('[') + 1, row.length() - 1).split(", ");
        long weight = Long.parseLong(values[1]);
        int i = java.util.Arrays.binarySearch(nodes, node);
        if (weight >= lows[i] && weight <= highs[i]) {
          expected.add(row);
        }
      }
      ScanMetrics metrics = new ScanMetrics();
      List<String> ranged;
      try (TemporalAdjacencyWindow window =
          new TemporalAdjacencyWindow(TemporalAdjacencyBounds.ALL, 0, 1)) {
        store.attach(
            key(source, RelDirection.FWD, TemporalAdjacencyFixtures.WEIGHT),
            source,
            InMemoryReads.snapshot(),
            NO_CANCELLATION,
            window);
        assertEquals(TemporalAdjacencyWindow.REBUILT, window.accessPath());
        window.setNodeRanges(nodes, lows, highs, nodes.length, nodes.length);
        ranged =
            TemporalAdjacencyFixtures.extend(
                source,
                InMemoryReads.snapshot(),
                RelDirection.FWD,
                columns,
                null,
                window,
                nodes,
                governor,
                scope,
                metrics);
        window.clearNodeRanges();
        assertEquals(
            plain,
            TemporalAdjacencyFixtures.extend(
                source,
                InMemoryReads.snapshot(),
                RelDirection.FWD,
                columns,
                null,
                window,
                nodes,
                governor,
                scope,
                new ScanMetrics()),
            "cleared ranges read the fixed bounds");
      }
      assertEquals(expected, ranged);
      assertTrue(expected.size() > 10, "rows " + expected.size());
      assertTrue(ranged.stream().noneMatch(row -> row.startsWith("5|")), "empty range");
      assertTrue(metrics.adjacencyEdgesSkipped() > 0, "skipped edges");
      store.close();
    }
  }
}
