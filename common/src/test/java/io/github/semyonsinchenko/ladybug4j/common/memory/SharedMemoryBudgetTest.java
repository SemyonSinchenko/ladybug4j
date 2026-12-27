package io.github.semyonsinchenko.ladybug4j.common.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.accounting.MemoryBudgetExceededException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Several database budgets drawing from one process-level budget. */
class SharedMemoryBudgetTest {

  private static final Duration LONG_WAIT = Duration.ofSeconds(10);
  private static final Duration SHORT_WAIT = Duration.ofMillis(200);

  private static MemoryManager member(SharedMemoryBudget shared, long budget, Duration wait) {
    return new MemoryManager(budget, Long.MAX_VALUE, wait, shared);
  }

  /** An evictor of one pool whose bytes are all unpinned. */
  private static final class UnpinnedEvictor implements MemoryEvictor {
    private final MemoryManager manager;
    private final MemoryManager.Holder holder;

    UnpinnedEvictor(MemoryManager manager, MemoryPool pool, long bytes) {
      this.manager = manager;
      this.holder = manager.createHolder("cache", pool);
      manager.reserve(holder, bytes);
      manager.registerEvictor(pool, this);
    }

    @Override
    public synchronized long evict(MemoryPool pool, long bytes) {
      long released = Math.min(bytes, holder.bytes());
      manager.release(holder, released);
      return released;
    }
  }

  @Test
  void aMemberBudgetIsTheSmallerOfItsOwnAndTheSharedBudget() {
    SharedMemoryBudget shared = new SharedMemoryBudget(1000);
    MemoryManager large = member(shared, 4000, LONG_WAIT);
    MemoryManager small = member(shared, 600, LONG_WAIT);
    assertEquals(1000, large.budgetBytes());
    assertEquals(400, large.shareBytes(MemoryPool.PAGE_CACHE));
    assertEquals(600, small.budgetBytes());
    assertEquals(2, shared.memberCount());
    MemoryStatus.SharedBudgetStatus status = small.status().shared();
    assertEquals(new MemoryStatus.SharedBudgetStatus(1000, 0, 2), status);
    assertEquals(
        MemoryStatus.SharedBudgetStatus.NONE,
        new MemoryManager(1000, Long.MAX_VALUE, LONG_WAIT).status().shared());
    assertThrows(IllegalArgumentException.class, () -> new SharedMemoryBudget(0));
  }

  @Test
  void membersTogetherNeverExceedTheSharedBudget() {
    SharedMemoryBudget shared = new SharedMemoryBudget(1000);
    MemoryManager first = member(shared, 800, SHORT_WAIT);
    MemoryManager second = member(shared, 800, SHORT_WAIT);
    MemoryManager.Holder a = first.createHolder("query 1", MemoryPool.EXECUTION);
    MemoryManager.Holder b = second.createHolder("query 2", MemoryPool.EXECUTION);
    first.reserve(a, 700);
    assertFalse(second.tryReserve(b, 400), "400 fits the second budget but not the shared one");
    assertEquals(0, second.totalBytes(), "a denied reservation leaves no bytes behind");
    MemoryBudgetExceededException denied =
        assertThrows(MemoryBudgetExceededException.class, () -> second.reserve(b, 400));
    assertTrue(denied.getMessage().contains("shared budget 1000, shared free 300"));
    assertEquals(700, shared.totalBytes());
    second.reserve(b, 300);
    assertEquals(1000, shared.totalBytes());
    first.release(a, 700);
    second.release(b, 300);
    assertEquals(0, shared.totalBytes());
  }

  @Test
  void anEvictablePoolIsDeniedByTheSharedBudgetWithoutEvicting() {
    SharedMemoryBudget shared = new SharedMemoryBudget(1000);
    MemoryManager first = member(shared, 1000, LONG_WAIT);
    MemoryManager second = member(shared, 1000, LONG_WAIT);
    UnpinnedEvictor firstCache = new UnpinnedEvictor(first, MemoryPool.PAGE_CACHE, 300);
    MemoryManager.Holder query = first.createHolder("query 1", MemoryPool.EXECUTION);
    first.reserve(query, 600);
    MemoryManager.Holder secondCache = second.createHolder("cache", MemoryPool.PAGE_CACHE);
    assertThrows(MemoryBudgetExceededException.class, () -> second.reserve(secondCache, 200));
    assertEquals(300, firstCache.holder.bytes(), "no other member's cache was evicted");
    assertEquals(1, second.status().pool(MemoryPool.PAGE_CACHE).denialCount());
  }

  @Test
  void executionEvictsAnotherMembersCacheForTheSharedShortfall() {
    SharedMemoryBudget shared = new SharedMemoryBudget(1000);
    MemoryManager first = member(shared, 1000, LONG_WAIT);
    MemoryManager second = member(shared, 1000, LONG_WAIT);
    UnpinnedEvictor firstCache = new UnpinnedEvictor(first, MemoryPool.PAGE_CACHE, 400);
    UnpinnedEvictor secondDerived = new UnpinnedEvictor(second, MemoryPool.DERIVED, 100);
    MemoryManager.Holder query = second.createHolder("query 2", MemoryPool.EXECUTION);
    second.reserve(query, 300);
    // 800 held in all, 200 free: a 450 request lacks 250. The second member's own derived pool
    // releases its 100 first, then the first member's cache the remaining 150.
    second.reserve(query, 450);
    assertEquals(0, secondDerived.holder.bytes());
    assertEquals(250, firstCache.holder.bytes());
    assertEquals(150, first.status().pool(MemoryPool.PAGE_CACHE).evictedBytes());
    assertEquals(1, first.status().pool(MemoryPool.PAGE_CACHE).evictionCount());
    assertEquals(1000, shared.totalBytes());
  }

  @Test
  @Timeout(10)
  void aReleaseInOneMemberEndsAWaitInAnother() throws Exception {
    SharedMemoryBudget shared = new SharedMemoryBudget(1000);
    MemoryManager first = member(shared, 1000, LONG_WAIT);
    MemoryManager second = member(shared, 1000, LONG_WAIT);
    MemoryManager.Holder a = first.createHolder("query 1", MemoryPool.EXECUTION);
    MemoryManager.Holder b = second.createHolder("query 2", MemoryPool.EXECUTION);
    first.reserve(a, 900);
    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      CountDownLatch started = new CountDownLatch(1);
      Future<?> waiting =
          executor.submit(
              () -> {
                started.countDown();
                second.reserve(b, 500);
              });
      assertTrue(started.await(5, TimeUnit.SECONDS));
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      while (second.status().pool(MemoryPool.EXECUTION).waitCount() == 0
          && System.nanoTime() < deadline) {
        Thread.sleep(5);
      }
      assertEquals(1, second.status().pool(MemoryPool.EXECUTION).waitCount());
      first.release(a, 600);
      waiting.get(5, TimeUnit.SECONDS);
      assertEquals(800, shared.totalBytes());
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  void aClosedMemberLeavesAndItsLateReleasesStillReturn() {
    SharedMemoryBudget shared = new SharedMemoryBudget(1000);
    MemoryManager first = member(shared, 1000, LONG_WAIT);
    MemoryManager.Holder export = first.createHolder("result 1", MemoryPool.CLIENT_RESULTS);
    first.reserve(export, 100);
    export.markLiveExport();
    assertEquals(List.of(), first.close());
    assertEquals(0, shared.memberCount());
    assertEquals(100, shared.totalBytes(), "a live export's bytes stay counted");
    first.release(export, 100);
    assertEquals(0, shared.totalBytes());
  }

  @Test
  @Timeout(30)
  void concurrentMembersHoldTheSharedBudgetAtEveryInstant() throws Exception {
    SharedMemoryBudget shared = new SharedMemoryBudget(1 << 20);
    int members = 4;
    ExecutorService executor = Executors.newFixedThreadPool(members + 1);
    AtomicBoolean running = new AtomicBoolean(true);
    AtomicLong highest = new AtomicLong();
    try {
      Future<?> sampler =
          executor.submit(
              () -> {
                while (running.get()) {
                  highest.accumulateAndGet(shared.totalBytes(), Math::max);
                }
              });
      Future<?>[] workers = new Future<?>[members];
      for (int m = 0; m < members; m++) {
        MemoryManager manager = member(shared, 1 << 20, Duration.ofMillis(50));
        workers[m] =
            executor.submit(
                () -> {
                  MemoryManager.Holder holder = manager.createHolder("query", MemoryPool.EXECUTION);
                  for (int i = 0; i < 20_000; i++) {
                    if (manager.tryReserve(holder, 300_000)) {
                      manager.release(holder, 300_000);
                    }
                  }
                });
      }
      for (Future<?> worker : workers) {
        worker.get(20, TimeUnit.SECONDS);
      }
      running.set(false);
      sampler.get(5, TimeUnit.SECONDS);
    } finally {
      executor.shutdownNow();
    }
    assertTrue(highest.get() <= 1 << 20, "sampled " + highest.get());
    assertEquals(0, shared.totalBytes());
  }
}
