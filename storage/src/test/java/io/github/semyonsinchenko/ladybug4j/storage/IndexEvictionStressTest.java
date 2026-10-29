package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Readers with per-batch windows race a thread that evicts in a loop. */
class IndexEvictionStressTest {

  private static final int READERS = 4;
  private static final int BATCHES = 300;
  private static final int LOOKUPS_PER_BATCH = 16;
  private static final int PERSON_ROWS = 400;

  @Test
  @Timeout(120)
  void lookupsStayCorrectWhileAnotherThreadEvicts() throws Exception {
    MemoryManager manager = new MemoryManager(256L << 20, 256L << 20, Duration.ofSeconds(10));
    MemoryGovernor governor =
        MemoryGovernor.child(
            manager, MemoryPool.DERIVED, "rebuilt indexes", 256L << 20, 0, new MemoryMetrics());
    MemoryScope scope = MemoryScope.create("index-eviction-stress", ScopeRole.QUERY);
    ExecutorService executor = Executors.newFixedThreadPool(READERS + 1);
    AtomicLong wrongOffsets = new AtomicLong();
    AtomicLong evictedBytes = new AtomicLong();
    AtomicBoolean done = new AtomicBoolean();
    try (IndexFixtures.Opened opened =
        IndexFixtures.open("index-db", governor, scope, IndexCapabilities.CLOSED)) {
      NodeTable person = opened.table("Person");
      CountDownLatch start = new CountDownLatch(1);
      List<Future<?>> readers = new ArrayList<>();
      for (int r = 0; r < READERS; r++) {
        int seed = r;
        readers.add(
            executor.submit(
                () -> {
                  MemoryGovernor keys = new MemoryGovernor(16L << 20, new MemoryMetrics());
                  try (MemoryScope readerScope =
                          MemoryScope.create("reader " + seed, ScopeRole.WORKER);
                      ValueVector key = IndexStoreSmokeTest.longVector(keys, readerScope, 1);
                      IndexReadContext context = opened.store().newReadContext(keys)) {
                    start.await();
                    for (int batch = 0; batch < BATCHES; batch++) {
                      try {
                        for (int i = 0; i < LOOKUPS_PER_BATCH; i++) {
                          long id = 1 + (seed * 7919L + batch * 31L + i) % PERSON_ROWS;
                          key.setLong(0, id);
                          if (person.lookupPrimaryKey(key, 0, context) != id - 1) {
                            wrongOffsets.incrementAndGet();
                          }
                        }
                      } finally {
                        context.endWindow();
                      }
                      // Leave gaps in which no window pins the index, so eviction can win.
                      LockSupport.parkNanos(TimeUnit.MICROSECONDS.toNanos(100 + seed * 37));
                    }
                  }
                  return null;
                }));
      }
      Future<?> evictor =
          executor.submit(
              () -> {
                start.await();
                while (!done.get()) {
                  evictedBytes.addAndGet(opened.store().evict(MemoryPool.DERIVED, Long.MAX_VALUE));
                  LockSupport.parkNanos(TimeUnit.MICROSECONDS.toNanos(200));
                }
                return null;
              });
      start.countDown();
      try {
        for (Future<?> reader : readers) {
          reader.get(100, TimeUnit.SECONDS);
        }
      } finally {
        done.set(true);
        evictor.get(10, TimeUnit.SECONDS);
      }
      assertEquals(0, wrongOffsets.get(), "every lookup returns the reference offset");
      assertTrue(evictedBytes.get() > 0, "the evictor released indexes during the run");
      IndexSlot slot = opened.store().slot(person.tableId(), "_PK");
      assertTrue(slot.metrics().evictions() > 0);
      OwnedIndex resident = slot.published();
      long residentBytes = 0;
      if (resident != null) {
        assertEquals(0, resident.residency().pins());
        residentBytes = resident.residency().bytes();
      }
      assertEquals(residentBytes, manager.status().pool(MemoryPool.DERIVED).currentBytes());
    } finally {
      executor.shutdownNow();
      assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
      scope.close();
      governor.close();
    }
    assertEquals(0, manager.totalBytes());
  }
}
