package io.github.semyonsinchenko.ladybug4j.common.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.accounting.MemoryBudgetExceededException;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryPoolMXBean;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** The database budget: pools, admission, eviction, bounded waits, status, and close. */
class MemoryManagerTest {

  private static final long MIB = 1L << 20;
  private static final Duration LONG_WAIT = Duration.ofSeconds(10);

  private static MemoryManager manager(long budget, Duration waitTimeout) {
    return new MemoryManager(budget, Long.MAX_VALUE, waitTimeout);
  }

  @Test
  void poolSharesComeFromTheLimitsPercentages() {
    MemoryManager manager = manager(1000 * MIB, LONG_WAIT);
    assertEquals(400 * MIB, manager.shareBytes(MemoryPool.PAGE_CACHE));
    assertEquals(400 * MIB, manager.shareBytes(MemoryPool.EXECUTION));
    assertEquals(100 * MIB, manager.shareBytes(MemoryPool.CLIENT_RESULTS));
    assertEquals(100 * MIB, manager.shareBytes(MemoryPool.DERIVED));
    MemoryStatus status = manager.status();
    assertEquals(1000 * MIB, status.budgetBytes());
    assertEquals(1000 * MIB, status.queryLimitBytes());
    assertEquals(MemoryPool.PAGE_CACHE, status.pools().getFirst().pool());
    assertEquals(4, status.pools().size());
    assertEquals(
        Long.MAX_VALUE / 100 * 40 + Long.MAX_VALUE % 100 * 40 / 100,
        manager(Long.MAX_VALUE, LONG_WAIT).shareBytes(MemoryPool.EXECUTION),
        "the share of the largest budget does not overflow");
  }

  @Test
  void invalidBudgetsAndTimeoutsAreRejected() {
    assertThrows(IllegalArgumentException.class, () -> manager(0, LONG_WAIT));
    assertThrows(IllegalArgumentException.class, () -> manager(-1, LONG_WAIT));
    assertThrows(IllegalArgumentException.class, () -> manager(1, Duration.ZERO));
    assertThrows(IllegalArgumentException.class, () -> new MemoryManager(1, -1, LONG_WAIT));
    assertEquals(256 * MIB, new MemoryManager(256 * MIB, 4L << 30, LONG_WAIT).queryLimitBytes());
  }

  @Test
  void poolsAccountCurrentAndHighWaterSeparately() {
    MemoryManager manager = manager(1000, LONG_WAIT);
    MemoryManager.Holder execution = manager.createHolder("query 1", MemoryPool.EXECUTION);
    MemoryManager.Holder derived = manager.createHolder("database derived", MemoryPool.DERIVED);
    manager.reserve(execution, 300);
    manager.reserve(derived, 80);
    manager.release(execution, 200);
    manager.reserve(execution, 50);
    manager.release(derived, 30);
    MemoryStatus status = manager.status();
    assertEquals(150, status.pool(MemoryPool.EXECUTION).currentBytes());
    assertEquals(300, status.pool(MemoryPool.EXECUTION).highWaterBytes());
    assertEquals(50, status.pool(MemoryPool.DERIVED).currentBytes());
    assertEquals(80, status.pool(MemoryPool.DERIVED).highWaterBytes());
    assertEquals(0, status.pool(MemoryPool.PAGE_CACHE).highWaterBytes());
    assertEquals(200, manager.totalBytes());
    assertEquals(manager.totalBytes(), status.totalBytes());
    assertEquals(150, execution.bytes());
  }

  @Test
  void evictablePoolIsDeniedAtItsShareWhileTheBudgetIsFree() {
    MemoryManager manager = manager(1000, LONG_WAIT);
    MemoryManager.Holder derived = manager.createHolder("database derived", MemoryPool.DERIVED);
    MemoryManager.Holder execution = manager.createHolder("query 1", MemoryPool.EXECUTION);
    manager.reserve(execution, 100);
    manager.reserve(derived, 100);
    long start = System.nanoTime();
    MemoryBudgetExceededException denied =
        assertThrows(MemoryBudgetExceededException.class, () -> manager.reserve(derived, 1));
    assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(1), "evictable never waits");
    assertEquals(MemoryPool.DERIVED, denied.pool());
    assertFalse(manager.tryReserve(derived, 1));
    MemoryStatus status = manager.status();
    assertEquals(100, status.pool(MemoryPool.DERIVED).currentBytes());
    assertEquals(100, status.pool(MemoryPool.EXECUTION).currentBytes());
    assertEquals(1, status.pool(MemoryPool.DERIVED).denialCount());
    assertEquals(0, status.pool(MemoryPool.DERIVED).waitCount());
  }

  @Test
  void pageCacheDenialLeavesTheOtherPoolsUnchanged() {
    MemoryManager manager = manager(1000, LONG_WAIT);
    MemoryManager.Holder execution = manager.createHolder("query 1", MemoryPool.EXECUTION);
    MemoryManager.Holder results = manager.createHolder("result", MemoryPool.CLIENT_RESULTS);
    MemoryManager.Holder cache = manager.createHolder("page cache", MemoryPool.PAGE_CACHE);
    manager.reserve(execution, 800);
    manager.reserve(results, 150);
    assertThrows(MemoryBudgetExceededException.class, () -> manager.reserve(cache, 100));
    assertEquals(800, execution.bytes());
    assertEquals(150, results.bytes());
    assertEquals(0, cache.bytes());
    assertEquals(950, manager.totalBytes());
  }

  @Test
  void executionGrowsPastItsShareUpToTheBudget() {
    MemoryManager manager = manager(1000, LONG_WAIT);
    MemoryManager.Holder execution = manager.createHolder("query 1", MemoryPool.EXECUTION);
    long start = System.nanoTime();
    manager.reserve(execution, 900);
    assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(1));
    assertEquals(900, manager.status().pool(MemoryPool.EXECUTION).currentBytes());
    assertEquals(0, manager.status().pool(MemoryPool.EXECUTION).waitCount());
  }

  @Test
  @Timeout(60)
  void concurrentReservationsNeverExceedTheBudget() throws Exception {
    long budget = 10_000;
    MemoryManager manager = manager(budget, Duration.ofMillis(50));
    ExecutorService executor = Executors.newFixedThreadPool(9);
    try {
      CountDownLatch start = new CountDownLatch(1);
      AtomicBoolean done = new AtomicBoolean();
      AtomicInteger violations = new AtomicInteger();
      List<Future<?>> workers = new ArrayList<>();
      MemoryPool[] pools = MemoryPool.values();
      for (int w = 0; w < 8; w++) {
        MemoryManager.Holder holder = manager.createHolder("worker " + w, pools[w % pools.length]);
        workers.add(
            executor.submit(
                () -> {
                  start.await();
                  for (int i = 0; i < 20_000; i++) {
                    if (manager.tryReserve(holder, 64 + (i % 7) * 64)) {
                      manager.release(holder, 64 + (i % 7) * 64);
                    }
                  }
                  return null;
                }));
      }
      Future<?> sampler =
          executor.submit(
              () -> {
                start.await();
                while (!done.get() && !Thread.currentThread().isInterrupted()) {
                  if (manager.totalBytes() > budget) {
                    violations.incrementAndGet();
                  }
                  if (manager.status().pool(MemoryPool.DERIVED).currentBytes()
                      > manager.shareBytes(MemoryPool.DERIVED)) {
                    violations.incrementAndGet();
                  }
                }
                return null;
              });
      start.countDown();
      try {
        for (Future<?> worker : workers) {
          worker.get(50, TimeUnit.SECONDS);
        }
      } finally {
        done.set(true);
      }
      sampler.get(10, TimeUnit.SECONDS);
      assertEquals(0, violations.get());
      assertEquals(0, manager.totalBytes());
      for (MemoryStatus.PoolStatus pool : manager.status().pools()) {
        assertEquals(0, pool.currentBytes(), pool.pool().name());
      }
    } finally {
      executor.shutdownNow();
      assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
    }
  }

  /** A test consumer of an evictable pool with pinned and unpinned bytes. */
  private static final class TestEvictor implements MemoryEvictor {
    private final MemoryManager manager;
    private final MemoryManager.Holder holder;
    private final List<String> calls;
    private long unpinned;

    TestEvictor(MemoryManager manager, MemoryPool pool, List<String> calls) {
      this.manager = manager;
      this.holder = manager.createHolder("evictor " + pool, pool);
      this.calls = calls;
    }

    void fill(long pinned, long unpinnedBytes) {
      manager.reserve(holder, pinned + unpinnedBytes);
      unpinned += unpinnedBytes;
    }

    @Override
    public synchronized long evict(MemoryPool pool, long bytes) {
      calls.add(pool + ":" + bytes);
      long released = Math.min(bytes, unpinned);
      unpinned -= released;
      manager.release(holder, released);
      return released;
    }
  }

  @Test
  void executionEvictsTheShortfallFromThePageCacheFirst() {
    MemoryManager manager = manager(1000, LONG_WAIT);
    List<String> calls = new ArrayList<>();
    TestEvictor cache = new TestEvictor(manager, MemoryPool.PAGE_CACHE, calls);
    TestEvictor derived = new TestEvictor(manager, MemoryPool.DERIVED, calls);
    manager.registerEvictor(MemoryPool.PAGE_CACHE, cache);
    manager.registerEvictor(MemoryPool.DERIVED, derived);
    cache.fill(100, 300);
    derived.fill(0, 100);
    MemoryManager.Holder query = manager.createHolder("query 1", MemoryPool.EXECUTION);
    manager.reserve(query, 400);
    // 900 held, 100 free: a 250 request is 150 short; the cache releases it alone.
    manager.reserve(query, 250);
    assertEquals(List.of("PAGE_CACHE:150"), calls);
    MemoryStatus status = manager.status();
    assertEquals(1, status.pool(MemoryPool.PAGE_CACHE).evictionCount());
    assertEquals(150, status.pool(MemoryPool.PAGE_CACHE).evictedBytes());
    assertEquals(0, status.pool(MemoryPool.DERIVED).evictionCount());
    assertEquals(0, status.pool(MemoryPool.EXECUTION).waitCount());
    // 150 unpinned cache bytes left: a 200 request is 200 short, cache first then derived.
    calls.clear();
    manager.reserve(query, 200);
    assertEquals(List.of("PAGE_CACHE:200", "DERIVED:50"), calls);
    status = manager.status();
    assertEquals(2, status.pool(MemoryPool.PAGE_CACHE).evictionCount());
    assertEquals(300, status.pool(MemoryPool.PAGE_CACHE).evictedBytes());
    assertEquals(1, status.pool(MemoryPool.DERIVED).evictionCount());
    assertEquals(50, status.pool(MemoryPool.DERIVED).evictedBytes());
    assertEquals(1000, manager.totalBytes());
  }

  @Test
  @Timeout(30)
  void pinnedBytesSurviveEvictionAndTheReservationWaits() {
    MemoryManager manager = manager(1000, Duration.ofMillis(200));
    List<String> calls = new ArrayList<>();
    TestEvictor cache = new TestEvictor(manager, MemoryPool.PAGE_CACHE, calls);
    manager.registerEvictor(MemoryPool.PAGE_CACHE, cache);
    cache.fill(400, 0);
    MemoryManager.Holder query = manager.createHolder("query 1", MemoryPool.EXECUTION);
    manager.reserve(query, 600);
    assertThrows(MemoryBudgetExceededException.class, () -> manager.reserve(query, 100));
    assertFalse(calls.isEmpty(), "the evictor was asked");
    assertEquals(400, manager.status().pool(MemoryPool.PAGE_CACHE).currentBytes());
    assertEquals(0, manager.status().pool(MemoryPool.PAGE_CACHE).evictionCount());
    assertEquals(1, manager.status().pool(MemoryPool.EXECUTION).waitCount());
  }

  @Test
  @Timeout(30)
  void waitingReservationSucceedsAfterAReleaseFromAnotherThread() throws Exception {
    MemoryManager manager = manager(1000, LONG_WAIT);
    MemoryManager.Holder first = manager.createHolder("query 1", MemoryPool.EXECUTION);
    MemoryManager.Holder second = manager.createHolder("query 2", MemoryPool.EXECUTION);
    manager.reserve(first, 900);
    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      Future<?> waiter = executor.submit(() -> manager.reserve(second, 500));
      Thread.sleep(100);
      assertFalse(waiter.isDone(), "the reservation waits");
      // Release from this thread while the other waits: no lock, no waiting for the waiter.
      long releaseStart = System.nanoTime();
      manager.release(first, 600);
      assertTrue(System.nanoTime() - releaseStart < TimeUnit.MILLISECONDS.toNanos(50));
      waiter.get(5, TimeUnit.SECONDS);
      assertEquals(500, second.bytes());
      MemoryStatus.PoolStatus execution = manager.status().pool(MemoryPool.EXECUTION);
      assertEquals(1, execution.waitCount());
      assertTrue(execution.waitNanos() > 0);
      assertEquals(0, execution.denialCount());
    } finally {
      executor.shutdownNow();
      assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
    }
  }

  @Test
  @Timeout(30)
  void waitTimesOutOnItsClockAndLeavesTheTotalUnchanged() throws Exception {
    // The timeout is far beyond the test's own bound: only the injected clock can end the wait.
    Duration timeout = Duration.ofHours(1);
    AtomicLong clock = new AtomicLong();
    MemoryManager manager = new MemoryManager(1000, Long.MAX_VALUE, timeout, clock::get);
    MemoryManager.Holder other = manager.createHolder("query 1", MemoryPool.EXECUTION);
    MemoryManager.Holder derived = manager.createHolder("database derived", MemoryPool.DERIVED);
    MemoryManager.Holder query = manager.createHolder("query 2", MemoryPool.EXECUTION);
    manager.reserve(other, 850);
    manager.reserve(derived, 100);
    ExecutorService executor = Executors.newSingleThreadExecutor();
    MemoryBudgetExceededException denied;
    try {
      Future<?> waiter = executor.submit(() -> manager.reserve(query, 200));
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (manager.status().pool(MemoryPool.EXECUTION).waitCount() == 0) {
        assertTrue(System.nanoTime() < deadline, "the reservation never started waiting");
        Thread.sleep(1);
      }
      assertFalse(waiter.isDone(), "the clock has not reached the timeout");
      clock.addAndGet(timeout.toNanos() + 1);
      ExecutionException failure =
          assertThrows(ExecutionException.class, () -> waiter.get(10, TimeUnit.SECONDS));
      denied = assertInstanceOf(MemoryBudgetExceededException.class, failure.getCause());
    } finally {
      executor.shutdownNow();
      assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
    }
    assertEquals(950, manager.totalBytes());
    assertEquals(0, query.bytes());
    String message = denied.getMessage();
    assertEquals(MemoryPool.EXECUTION, denied.pool());
    assertEquals(200, denied.requestedBytes());
    assertTrue(message.contains("pool EXECUTION"), message);
    assertTrue(message.contains("requested 200 bytes"), message);
    assertTrue(message.contains("budget 1000"), message);
    assertTrue(message.contains("free 50"), message);
    assertTrue(message.matches("(?s).*waited \\d+ ms.*"), message);
    assertTrue(message.contains("'query 1' EXECUTION 850 bytes"), message);
    assertTrue(message.contains("'database derived' DERIVED 100 bytes"), message);
    MemoryStatus.PoolStatus execution = manager.status().pool(MemoryPool.EXECUTION);
    assertEquals(1, execution.denialCount());
    assertEquals(1, execution.waitCount());
    assertTrue(denied instanceof MemoryLimitExceededException);
  }

  @Test
  @Timeout(30)
  void cancelledWaitEndsWithinOnePollInterval() throws Exception {
    MemoryManager manager = manager(1000, LONG_WAIT);
    MemoryManager.Holder other = manager.createHolder("query 1", MemoryPool.EXECUTION);
    MemoryManager.Holder query = manager.createHolder("query 2", MemoryPool.EXECUTION);
    manager.reserve(other, 1000);
    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      AtomicLong endedAt = new AtomicLong();
      Future<Throwable> waiter =
          executor.submit(
              () -> {
                try {
                  manager.reserve(query, 10);
                  return null;
                } catch (RuntimeException failure) {
                  endedAt.set(System.nanoTime());
                  return failure;
                }
              });
      Thread.sleep(100);
      long cancelledAt = System.nanoTime();
      query.cancelWaits();
      Throwable failure = waiter.get(5, TimeUnit.SECONDS);
      assertTrue(failure instanceof CancellationException, String.valueOf(failure));
      // One poll interval plus scheduling slack.
      assertTrue(endedAt.get() - cancelledAt < TimeUnit.MILLISECONDS.toNanos(500));
      assertEquals(1000, manager.totalBytes());
      assertEquals(0, query.bytes());
    } finally {
      executor.shutdownNow();
      assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
    }
  }

  @Test
  @Timeout(60)
  void statusSnapshotsDuringConcurrentReservations() throws Exception {
    MemoryManager manager = manager(1 << 20, LONG_WAIT);
    ExecutorService executor = Executors.newFixedThreadPool(4);
    try {
      CountDownLatch start = new CountDownLatch(1);
      List<Future<?>> workers = new ArrayList<>();
      for (int w = 0; w < 4; w++) {
        MemoryManager.Holder holder = manager.createHolder("query " + w, MemoryPool.EXECUTION);
        workers.add(
            executor.submit(
                () -> {
                  start.await();
                  for (int i = 0; i < 20_000; i++) {
                    manager.reserve(holder, 128);
                    manager.release(holder, 128);
                  }
                  return null;
                }));
      }
      start.countDown();
      int snapshots = 0;
      while (!allDone(workers)) {
        MemoryStatus status = manager.status();
        assertTrue(status.pool(MemoryPool.EXECUTION).currentBytes() <= 4 * 128);
        assertTrue(status.pool(MemoryPool.EXECUTION).highWaterBytes() <= 4 * 128);
        assertEquals(4, status.holders().size());
        snapshots++;
      }
      for (Future<?> worker : workers) {
        worker.get(50, TimeUnit.SECONDS);
      }
      assertTrue(snapshots > 0);
      assertEquals(0, manager.status().pool(MemoryPool.EXECUTION).currentBytes());
    } finally {
      executor.shutdownNow();
      assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
    }
  }

  private static boolean allDone(List<Future<?>> futures) {
    for (Future<?> future : futures) {
      if (!future.isDone()) {
        return false;
      }
    }
    return true;
  }

  @Test
  void closeReportsHoldersRejectsReservationsAndAcceptsLateReleases() {
    MemoryManager manager = manager(1000, LONG_WAIT);
    MemoryManager.Holder clean = manager.createHolder("query 1", MemoryPool.EXECUTION);
    MemoryManager.Holder leaked = manager.createHolder("query 2", MemoryPool.EXECUTION);
    manager.reserve(clean, 100);
    manager.release(clean, 100);
    clean.close();
    manager.reserve(leaked, 300);
    leaked.close();
    assertEquals(List.of("query 2"), holderNames(manager.status()));
    List<MemoryStatus.HolderStatus> leaks = manager.close();
    assertEquals(
        List.of(new MemoryStatus.HolderStatus("query 2", MemoryPool.EXECUTION, 300)), leaks);
    assertTrue(manager.isClosed());
    assertThrows(IllegalStateException.class, () -> manager.reserve(leaked, 1));
    assertThrows(IllegalStateException.class, () -> manager.tryReserve(leaked, 1));
    assertThrows(
        IllegalStateException.class, () -> manager.createHolder("late", MemoryPool.EXECUTION));
    manager.release(leaked, 300);
    assertEquals(0, leaked.bytes());
    assertEquals(0, manager.totalBytes());
    assertEquals(List.of(), manager.close());
    assertEquals(List.of(), holderNames(manager.status()));
  }

  @Test
  void holdersFromAnotherBudgetAreRejected() {
    MemoryManager first = manager(1000, LONG_WAIT);
    MemoryManager second = manager(1000, LONG_WAIT);
    MemoryManager.Holder holder = first.createHolder("query 1", MemoryPool.EXECUTION);
    assertThrows(IllegalArgumentException.class, () -> second.reserve(holder, 1));
    assertThrows(IllegalArgumentException.class, () -> second.release(holder, 1));
    assertThrows(
        IllegalArgumentException.class,
        () -> first.registerEvictor(MemoryPool.EXECUTION, (pool, bytes) -> 0));
  }

  @Test
  void moveToPoolKeepsTheTotalAndMovesTheBytesBetweenPools() {
    MemoryManager manager = manager(1000, LONG_WAIT);
    MemoryManager.Holder query = manager.createHolder("query 7", MemoryPool.EXECUTION);
    MemoryManager.Holder other = manager.createHolder("query 8", MemoryPool.EXECUTION);
    manager.reserve(other, 100);
    manager.reserve(query, 300);
    query.close();
    MemoryStatus before = manager.status();
    long start = System.nanoTime();
    manager.moveToPool(query, MemoryPool.CLIENT_RESULTS, "result 7");
    assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(1), "the move never waits");
    MemoryStatus after = manager.status();
    assertEquals(before.totalBytes(), after.totalBytes());
    assertEquals(400, manager.totalBytes());
    assertEquals(100, after.pool(MemoryPool.EXECUTION).currentBytes());
    assertEquals(400, after.pool(MemoryPool.EXECUTION).highWaterBytes());
    assertEquals(300, after.pool(MemoryPool.CLIENT_RESULTS).currentBytes());
    assertEquals(300, after.pool(MemoryPool.CLIENT_RESULTS).highWaterBytes());
    for (MemoryStatus.PoolStatus pool : after.pools()) {
      MemoryStatus.PoolStatus previous = before.pool(pool.pool());
      assertEquals(previous.waitCount(), pool.waitCount(), pool.pool().name());
      assertEquals(previous.denialCount(), pool.denialCount(), pool.pool().name());
      assertEquals(previous.evictionCount(), pool.evictionCount(), pool.pool().name());
    }
    assertEquals("result 7", query.name());
    assertEquals(MemoryPool.CLIENT_RESULTS, query.pool());
    assertTrue(
        after
            .holders()
            .contains(new MemoryStatus.HolderStatus("result 7", MemoryPool.CLIENT_RESULTS, 300)));
    assertFalse(holderNames(after).contains("query 7"));

    manager.release(query, 120);
    assertEquals(180, manager.status().pool(MemoryPool.CLIENT_RESULTS).currentBytes());
    assertEquals(100, manager.status().pool(MemoryPool.EXECUTION).currentBytes());
    assertEquals(280, manager.totalBytes());
  }

  @Test
  void moveToPoolRejectsOpenHoldersEvictableTargetsAndOtherSources() {
    MemoryManager manager = manager(1000, LONG_WAIT);
    MemoryManager.Holder open = manager.createHolder("query 1", MemoryPool.EXECUTION);
    manager.reserve(open, 10);
    assertThrows(
        IllegalArgumentException.class,
        () -> manager.moveToPool(open, MemoryPool.CLIENT_RESULTS, "result 1"));
    open.close();
    for (MemoryPool target :
        List.of(MemoryPool.PAGE_CACHE, MemoryPool.DERIVED, MemoryPool.EXECUTION)) {
      assertThrows(
          IllegalArgumentException.class,
          () -> manager.moveToPool(open, target, "result 1"),
          target.name());
    }
    MemoryManager.Holder derived = manager.createHolder("rebuilt indexes", MemoryPool.DERIVED);
    derived.close();
    assertThrows(
        IllegalArgumentException.class,
        () -> manager.moveToPool(derived, MemoryPool.CLIENT_RESULTS, "result 2"));
    MemoryManager otherBudget = manager(1000, LONG_WAIT);
    assertThrows(
        IllegalArgumentException.class,
        () -> otherBudget.moveToPool(open, MemoryPool.CLIENT_RESULTS, "result 1"));
    assertEquals(10, manager.status().pool(MemoryPool.EXECUTION).currentBytes());
    assertEquals(0, manager.status().pool(MemoryPool.CLIENT_RESULTS).currentBytes());
    assertEquals("query 1", open.name());
  }

  @Test
  void movedEmptyHolderStaysListedUntilItCloses() {
    MemoryManager manager = manager(1000, LONG_WAIT);
    MemoryManager.Holder query = manager.createHolder("query 3", MemoryPool.EXECUTION);
    query.close();
    manager.moveToPool(query, MemoryPool.CLIENT_RESULTS, "result 3");
    // Creating another holder prunes finished holders; the reopened result is not finished.
    manager.createHolder("query 4", MemoryPool.EXECUTION).close();
    assertTrue(
        manager
            .status()
            .holders()
            .contains(new MemoryStatus.HolderStatus("result 3", MemoryPool.CLIENT_RESULTS, 0)));
    query.close();
    manager.createHolder("query 5", MemoryPool.EXECUTION).close();
    assertFalse(holderNames(manager.status()).contains("result 3"));
  }

  @Test
  void aLiveExportIsNotALeakAndItsLateReleaseReturnsTheBytes() {
    MemoryManager manager = manager(1000, LONG_WAIT);
    MemoryManager.Holder unmarked = manager.createHolder("result 1", MemoryPool.CLIENT_RESULTS);
    MemoryManager.Holder exported = manager.createHolder("result 2", MemoryPool.CLIENT_RESULTS);
    MemoryManager.Holder export = manager.createHolder("export 2", MemoryPool.CLIENT_RESULTS);
    manager.reserve(unmarked, 100);
    manager.reserve(exported, 200);
    manager.reserve(export, 8);
    exported.markLiveExport();
    export.markLiveExport();
    exported.markLiveExport();
    unmarked.close();
    exported.close();
    export.close();
    assertEquals(
        List.of(new MemoryStatus.HolderStatus("result 1", MemoryPool.CLIENT_RESULTS, 100)),
        manager.close());
    assertEquals(
        List.of("export 2", "result 1", "result 2"),
        holderNames(manager.status()).stream().sorted().toList());
    manager.release(exported, 200);
    manager.release(export, 8);
    assertEquals(0, exported.bytes());
    assertEquals(List.of("result 1"), holderNames(manager.status()));
    assertThrows(IllegalStateException.class, () -> manager.reserve(exported, 1));
    manager.release(unmarked, 100);
    assertEquals(0, manager.totalBytes());
    assertEquals(0, manager.status().pool(MemoryPool.CLIENT_RESULTS).currentBytes());
  }

  @Test
  void releaseFailuresAreCountedAlsoAfterClose() {
    MemoryManager manager = manager(1000, LONG_WAIT);
    assertEquals(0, manager.releaseFailures());
    manager.recordReleaseFailure();
    manager.close();
    manager.recordReleaseFailure();
    assertEquals(2, manager.releaseFailures());
  }

  @Test
  void movedResultLeakNamesTheResultHolderAndAcceptsALateRelease() {
    MemoryManager manager = manager(1000, LONG_WAIT);
    MemoryManager.Holder query = manager.createHolder("query 9", MemoryPool.EXECUTION);
    manager.reserve(query, 64);
    query.close();
    manager.moveToPool(query, MemoryPool.CLIENT_RESULTS, "result 9");
    assertEquals(
        List.of(new MemoryStatus.HolderStatus("result 9", MemoryPool.CLIENT_RESULTS, 64)),
        manager.close());
    manager.release(query, 64);
    query.close();
    assertEquals(0, manager.status().pool(MemoryPool.CLIENT_RESULTS).currentBytes());
    assertEquals(0, manager.totalBytes());
    assertEquals(List.of(), manager.close());
  }

  @Test
  void statusReportsJvmMemoryOutsideTheBudget() {
    MemoryManager manager = manager(1000, LONG_WAIT);
    MemoryManager.Holder query = manager.createHolder("query 1", MemoryPool.EXECUTION);
    manager.reserve(query, 250);
    MemoryStatus status = manager.status();
    MemoryStatus.JvmMemory jvm = status.jvm();
    assertTrue(jvm.heapUsed() > 0, jvm.toString());
    assertTrue(jvm.heapCommitted() >= jvm.heapUsed(), jvm.toString());
    assertTrue(jvm.metaspaceUsed() > 0, jvm.toString());
    assertTrue(jvm.metaspaceCommitted() >= jvm.metaspaceUsed(), jvm.toString());
    assertTrue(jvm.codeCacheUsed() > 0, jvm.toString());
    assertTrue(jvm.codeCacheCommitted() >= jvm.codeCacheUsed(), jvm.toString());
    assertEquals(250, status.totalBytes());
    assertEquals(250, manager.totalBytes());
    assertEquals(250, status.pool(MemoryPool.EXECUTION).currentBytes());
    for (MemoryStatus.PoolStatus pool : status.pools()) {
      if (pool.pool() != MemoryPool.EXECUTION) {
        assertEquals(0, pool.currentBytes(), pool.pool().name());
      }
    }
  }

  @Test
  void missingCodeCachePoolIsReportedAsUnknown() {
    MemoryMXBean memory = ManagementFactory.getMemoryMXBean();
    List<MemoryPoolMXBean> withoutCodeCache = new ArrayList<>();
    for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
      if (!pool.getName().equals("Code Cache") && !pool.getName().startsWith("CodeHeap")) {
        withoutCodeCache.add(pool);
      }
    }
    MemoryStatus.JvmMemory jvm = MemoryStatus.JvmMemory.read(memory, withoutCodeCache);
    assertEquals(-1, jvm.codeCacheUsed());
    assertEquals(-1, jvm.codeCacheCommitted());
    assertTrue(jvm.heapUsed() > 0, jvm.toString());
    assertTrue(jvm.metaspaceUsed() > 0, jvm.toString());
    MemoryStatus.JvmMemory none = MemoryStatus.JvmMemory.read(memory, List.of());
    assertEquals(-1, none.metaspaceUsed());
    assertEquals(-1, none.codeCacheCommitted());
  }

  private static List<String> holderNames(MemoryStatus status) {
    List<String> names = new ArrayList<>();
    for (MemoryStatus.HolderStatus holder : status.holders()) {
      names.add(holder.name());
    }
    return names;
  }
}
