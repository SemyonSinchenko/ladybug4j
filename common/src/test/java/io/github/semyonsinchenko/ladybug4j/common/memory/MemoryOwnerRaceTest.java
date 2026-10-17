package io.github.semyonsinchenko.ladybug4j.common.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.arrow.memory.RootAllocator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Race safety of owner close, lease retain, and final release under bounded concurrent stress. */
class MemoryOwnerRaceTest {

  @Test
  @Timeout(60)
  void noLeaseIsCreatedAfterClosureWinsAndReleaseHappensExactlyOnce() throws Exception {
    for (int round = 0; round < 20; round++) {
      RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
      try {
        MemoryScope scope = MemoryScope.create("race-" + round, ScopeRole.WORKER);
        MemoryMetrics metrics = new MemoryMetrics();
        MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics);
        MemoryOwner owner =
            MemoryOwner.allocate(allocator, 256, MemoryPurpose.DATA, governor, scope);
        ExecutorService executor = Executors.newFixedThreadPool(6);
        CountDownLatch start = new CountDownLatch(1);
        List<BufferLease> created = new CopyOnWriteArrayList<>();
        AtomicBoolean retainAfterClose = new AtomicBoolean(false);
        for (int worker = 0; worker < 5; worker++) {
          executor.submit(
              () -> {
                start.await();
                for (int attempt = 0; attempt < 200; attempt++) {
                  try {
                    BufferLease lease = owner.lease();
                    created.add(lease);
                  } catch (IllegalStateException closed) {
                    if (owner.isClosed()) {
                      // Expected once closure won.
                    } else {
                      retainAfterClose.set(true);
                    }
                  }
                }
                return null;
              });
        }
        executor.submit(
            () -> {
              start.await();
              owner.close();
              return null;
            });
        start.countDown();
        executor.shutdown();
        assertTrue(executor.awaitTermination(30, TimeUnit.SECONDS), "stress round must not hang");

        assertTrue(owner.isClosed());
        assertFalse(
            retainAfterClose.get(), "a lease was created by a thread that saw an open owner");
        for (BufferLease lease : created) {
          lease.close();
        }
        MemoryMetrics.Snapshot snapshot = metrics.snapshot();
        assertEquals(1, snapshot.ownersReleased(), "physical release must happen exactly once");
        assertEquals(0, snapshot.ownersOutstanding());
        assertEquals(snapshot.leasesRetained(), snapshot.leasesReleased());
        assertEquals(0, snapshot.leasesOutstanding());
        assertEquals(0, allocator.getAllocatedMemory());
        scope.close();
      } finally {
        allocator.close();
      }
    }
  }

  @Test
  @Timeout(60)
  void concurrentFinalReleaseReleasesExactlyOnce() throws Exception {
    RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
    try {
      MemoryScope scope = MemoryScope.create("final-release", ScopeRole.WORKER);
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics);
      MemoryOwner owner = MemoryOwner.allocate(allocator, 512, MemoryPurpose.DATA, governor, scope);
      List<BufferLease> leases = new ArrayList<>();
      for (int i = 0; i < 8; i++) {
        leases.add(owner.lease());
      }
      ExecutorService executor = Executors.newFixedThreadPool(9);
      CountDownLatch start = new CountDownLatch(1);
      List<Runnable> closes = new ArrayList<>();
      closes.add(owner::close);
      for (BufferLease lease : leases) {
        closes.add(lease::close);
      }
      for (Runnable close : closes) {
        executor.submit(
            () -> {
              start.await();
              close.run();
              return null;
            });
      }
      start.countDown();
      executor.shutdown();
      assertTrue(executor.awaitTermination(30, TimeUnit.SECONDS), "closes must not hang");
      assertEquals(1, metrics.snapshot().ownersReleased());
      assertEquals(0, allocator.getAllocatedMemory());
      scope.close();
    } finally {
      allocator.close();
    }
  }
}
