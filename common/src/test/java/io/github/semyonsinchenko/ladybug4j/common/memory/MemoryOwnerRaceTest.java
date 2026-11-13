package io.github.semyonsinchenko.ladybug4j.common.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.testing.ExecutionEnd;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.arrow.memory.RootAllocator;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Race safety of owner close, lease retain, and final release under bounded concurrent stress. */
class MemoryOwnerRaceTest {

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  @Timeout(60)
  void noLeaseIsCreatedAfterClosureWinsAndReleaseHappensExactlyOnce(SegmentLifetimeMode mode)
      throws Exception {
    for (int round = 0; round < 20; round++) {
      RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
      try {
        MemoryScope scope = MemoryScope.create("race-" + round, ScopeRole.WORKER);
        MemoryMetrics metrics = new MemoryMetrics();
        MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics, mode);
        MemoryOwner owner =
            MemoryOwner.allocate(allocator, 256, MemoryPurpose.DATA, governor, scope);
        ExecutorService executor = Executors.newFixedThreadPool(6);
        try {
          CountDownLatch start = new CountDownLatch(1);
          List<BufferLease> created = new CopyOnWriteArrayList<>();
          AtomicBoolean retainAfterClose = new AtomicBoolean(false);
          runLeaseRace(owner, executor, start, created, retainAfterClose);
          assertTrue(owner.isClosed());
          assertFalse(
              retainAfterClose.get(), "a lease was created by a thread that saw an open owner");
          for (BufferLease lease : created) {
            lease.close();
          }
        } finally {
          executor.shutdownNow();
        }
        ExecutionEnd.release(governor);
        MemoryMetrics.Snapshot snapshot = metrics.snapshot();
        assertEquals(1, snapshot.ownersReleased(), "physical release must happen exactly once");
        assertEquals(0, snapshot.ownersOutstanding());
        assertEquals(snapshot.leasesRetained(), snapshot.leasesReleased());
        assertEquals(0, snapshot.leasesOutstanding());
        assertEquals(0, snapshot.arenasOutstanding());
        assertEquals(0, allocator.getAllocatedMemory());
        scope.close();
      } finally {
        allocator.close();
      }
    }
  }

  private static void runLeaseRace(
      MemoryOwner owner,
      ExecutorService executor,
      CountDownLatch start,
      List<BufferLease> created,
      AtomicBoolean retainAfterClose)
      throws InterruptedException {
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
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  @Timeout(60)
  void concurrentFinalReleaseReleasesExactlyOnce(SegmentLifetimeMode mode) throws Exception {
    RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
    try {
      MemoryScope scope = MemoryScope.create("final-release", ScopeRole.WORKER);
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics, mode);
      MemoryOwner owner = MemoryOwner.allocate(allocator, 512, MemoryPurpose.DATA, governor, scope);
      List<BufferLease> leases = new ArrayList<>();
      for (int i = 0; i < 8; i++) {
        leases.add(owner.lease());
      }
      ExecutorService executor = Executors.newFixedThreadPool(9);
      try {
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
      } finally {
        executor.shutdownNow();
      }
      ExecutionEnd.release(governor);
      assertEquals(1, metrics.snapshot().ownersReleased());
      assertEquals(0, metrics.snapshot().arenasOutstanding());
      assertEquals(0, allocator.getAllocatedMemory());
      scope.close();
    } finally {
      allocator.close();
    }
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  @Timeout(60)
  void savedSegmentRacingTheFinalCloseNeverReadsReleasedMemory(SegmentLifetimeMode mode)
      throws Exception {
    for (int round = 0; round < 50; round++) {
      RootAllocator allocator = new RootAllocator(Long.MAX_VALUE);
      try {
        MemoryScope scope = MemoryScope.create("saved-" + round, ScopeRole.WORKER);
        MemoryMetrics metrics = new MemoryMetrics();
        MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics, mode);
        MemoryOwner owner =
            MemoryOwner.allocate(allocator, 4096, MemoryPurpose.DATA, governor, scope);
        BufferLease lease = owner.lease();
        MemorySegment saved = lease.segment();
        saved.fill((byte) 7);
        owner.close();
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
          CountDownLatch start = new CountDownLatch(1);
          AtomicBoolean wrongByte = new AtomicBoolean();
          Future<Integer> reader =
              executor.submit(() -> readUntilScopeCloses(saved, start, wrongByte));
          executor.submit(
              () -> {
                start.await();
                lease.close();
                // In region mode the saved segment fails once the execution ends.
                ExecutionEnd.release(governor);
                return null;
              });
          start.countDown();
          executor.shutdown();
          assertTrue(executor.awaitTermination(30, TimeUnit.SECONDS), "race must not hang");
          assertTrue(
              reader.get(1, TimeUnit.SECONDS) >= 0,
              "the saved segment must fail once the final authority closes");
          assertFalse(wrongByte.get(), "a saved segment observed released or reused memory");
        } finally {
          executor.shutdownNow();
        }
        assertEquals(1, metrics.snapshot().ownersReleased());
        assertEquals(0, metrics.snapshot().arenasOutstanding());
        assertEquals(0, allocator.getAllocatedMemory());
        scope.close();
      } finally {
        allocator.close();
      }
    }
  }

  /**
   * Reads {@code saved} until its scope closes and returns the completed passes, or {@code -1} if
   * the scope is still open at the deadline or the reader is interrupted.
   */
  private static int readUntilScopeCloses(
      MemorySegment saved, CountDownLatch start, AtomicBoolean wrongByte)
      throws InterruptedException {
    if (!start.await(10, TimeUnit.SECONDS)) {
      return -1;
    }
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    int reads = 0;
    try {
      while (System.nanoTime() < deadline && !Thread.currentThread().isInterrupted()) {
        for (long i = 0; i < saved.byteSize(); i += 64) {
          if (saved.get(ValueLayout.JAVA_BYTE, i) != 7) {
            wrongByte.set(true);
          }
        }
        reads++;
      }
    } catch (IllegalStateException closedScope) {
      // The segment scope closed before the bytes were released.
      return reads;
    }
    return -1;
  }
}
