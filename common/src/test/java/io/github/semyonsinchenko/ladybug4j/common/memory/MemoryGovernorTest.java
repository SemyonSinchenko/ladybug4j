package io.github.semyonsinchenko.ladybug4j.common.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.arrow.memory.RootAllocator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Checked reserve/release/high-water accounting with a hard byte limit. */
class MemoryGovernorTest {

  @Test
  @Timeout(10)
  void zeroLimitAdmitsNoPositiveReservation() {
    MemoryGovernor governor = new MemoryGovernor(0, new MemoryMetrics());
    assertThrows(IllegalStateException.class, () -> governor.reserve(1));
    governor.reserve(0);
    assertEquals(0, governor.metrics().reservedBytes());
  }

  @Test
  @Timeout(10)
  void positiveLimitsReserveCommitAbandonAndRelease() {
    MemoryGovernor governor = new MemoryGovernor(1000, new MemoryMetrics());
    governor.reserve(400);
    assertEquals(400, governor.metrics().reservedBytes());
    governor.commitReservation(400);
    assertEquals(400, governor.metrics().currentBytes());
    assertEquals(0, governor.metrics().reservedBytes());
    governor.reserve(100);
    governor.abandonReservation(100);
    assertEquals(400, governor.metrics().currentBytes());
    assertEquals(0, governor.metrics().reservedBytes());
    governor.releaseAllocation(400);
    assertEquals(0, governor.metrics().currentBytes());
  }

  @Test
  void negativeLimitsAndRequestsAreRejected() {
    assertThrows(IllegalArgumentException.class, () -> new MemoryGovernor(-1, new MemoryMetrics()));
    MemoryGovernor governor = new MemoryGovernor(100, new MemoryMetrics());
    assertThrows(IllegalArgumentException.class, () -> governor.reserve(-1));
    assertThrows(IllegalArgumentException.class, () -> governor.commitReservation(-1));
    assertThrows(IllegalArgumentException.class, () -> governor.abandonReservation(-1));
    assertThrows(IllegalArgumentException.class, () -> governor.releaseAllocation(-1));
  }

  @Test
  @Timeout(10)
  void deniedReservationsChangeNoState() {
    MemoryGovernor governor = new MemoryGovernor(100, new MemoryMetrics());
    governor.reserve(60);
    IllegalStateException denied =
        assertThrows(IllegalStateException.class, () -> governor.reserve(41));
    assertTrue(denied.getMessage().contains("memory limit denied"));
    assertEquals(60, governor.metrics().reservedBytes());
    IllegalStateException alsoDenied =
        assertThrows(IllegalStateException.class, () -> governor.reserve(41));
    assertTrue(alsoDenied.getMessage().contains("100"));
  }

  @Test
  @Timeout(10)
  void concurrentReservationsNeverExceedTheLimit() throws Exception {
    MemoryGovernor governor = new MemoryGovernor(10_000, new MemoryMetrics());
    ExecutorService executor = Executors.newFixedThreadPool(8);
    try {
      CountDownLatch start = new CountDownLatch(1);
      AtomicInteger grantedBytes = new AtomicInteger();
      AtomicInteger grantedRequests = new AtomicInteger();
      AtomicInteger deniedRequests = new AtomicInteger();
      for (int i = 0; i < 8; i++) {
        executor.submit(
            () -> {
              start.await();
              for (int request = 0; request < 500; request++) {
                try {
                  governor.reserve(30);
                  grantedBytes.addAndGet(30);
                  grantedRequests.incrementAndGet();
                } catch (IllegalStateException deniedReservation) {
                  deniedRequests.incrementAndGet();
                }
              }
              return null;
            });
      }
      start.countDown();
      executor.shutdown();
      // Bounded wait for all workers to finish their finite request loops.
      assertTrue(executor.awaitTermination(30, TimeUnit.SECONDS), "workers must not hang");
      assertEquals(
          8 * 500, grantedRequests.get() + deniedRequests.get(), "all workers must finish");
      assertTrue(grantedBytes.get() <= 10_000, "reserved bytes must stay within the limit");
      assertEquals(
          grantedBytes.get(),
          governor.metrics().reservedBytes() + governor.metrics().currentBytes());
    } finally {
      executor.shutdownNow();
      assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
    }
  }

  @Test
  @Timeout(60)
  void commitsRacingReservesNeverOverAdmitPastTheLimit() throws Exception {
    MemoryGovernor governor = new MemoryGovernor(2_048, new MemoryMetrics());
    MemoryMetrics metrics = governor.metrics();
    ExecutorService executor = Executors.newFixedThreadPool(6);
    try {
      CountDownLatch start = new CountDownLatch(1);
      AtomicInteger limitViolations = new AtomicInteger();
      List<Future<?>> workers = new ArrayList<>();
      // Four committers: the reserve -> commit -> release cycle whose two-step meter update
      // would transiently under-count the live total for a concurrent admission decision.
      for (int worker = 0; worker < 4; worker++) {
        workers.add(
            executor.submit(
                () -> {
                  start.await();
                  for (int i = 0; i < 50_000; i++) {
                    governor.reserve(64);
                    governor.commitReservation(64);
                    governor.releaseAllocation(64);
                  }
                  return null;
                }));
      }
      // One denier: reserve -> abandon cycles that contend for the same tight limit.
      workers.add(
          executor.submit(
              () -> {
                start.await();
                for (int i = 0; i < 50_000; i++) {
                  try {
                    governor.reserve(64);
                    governor.abandonReservation(64);
                  } catch (IllegalStateException denied) {
                    // The committers may hold the whole limit; a denial changes no state.
                  }
                }
                return null;
              }));
      // One sampler: the atomically observed live total must never exceed the hard limit.
      workers.add(
          executor.submit(
              () -> {
                start.await();
                for (int i = 0; i < 200_000; i++) {
                  if (governor.outstandingBytes() > 2_048) {
                    limitViolations.incrementAndGet();
                  }
                }
                return null;
              }));
      start.countDown();
      for (Future<?> worker : workers) {
        worker.get(50, TimeUnit.SECONDS);
      }
      assertEquals(
          0, limitViolations.get(), "the live byte total must never exceed the hard limit");
      assertEquals(0, metrics.reservedBytes());
      assertEquals(0, metrics.currentBytes());
    } finally {
      executor.shutdownNow();
      assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
    }
  }

  @Test
  void workerCreditIsReusedWithoutTouchingTheSharedTotal() {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryGovernor governor = new MemoryGovernor(64L << 20, new MemoryMetrics());
      MemoryScope worker = MemoryScope.create("worker", ScopeRole.WORKER);
      WorkerMemoryCredit credit = worker.createWorkerCredit(governor);
      credit.reserve(100);
      long chunk = governor.outstandingBytes();
      assertEquals(1L << 20, chunk, "one credit chunk was drawn");
      assertEquals(chunk - 100, credit.availableBytes());
      credit.reserve(200);
      assertEquals(chunk, governor.outstandingBytes(), "local credit admits without the total");
      assertEquals(300, governor.metrics().reservedBytes());
      assertEquals(chunk - 300, governor.metrics().creditBytes());
      governor.abandonReservation(300);
      MemoryOwner owner =
          MemoryOwner.allocate(allocator, 4096, MemoryPurpose.DATA, governor, credit, worker);
      assertEquals(chunk - 300 - 4096, credit.availableBytes());
      assertEquals(4096, governor.metrics().currentBytes());
      owner.close();
      worker.close();
      assertEquals(0, governor.metrics().creditBytes());
      assertEquals(0, governor.outstandingBytes());
      assertThrows(IllegalStateException.class, () -> credit.reserve(1));
    }
  }

  @Test
  void deniedWorkerReturnsItsCreditRetriesOnceAndNamesOtherWorkersCredit() {
    MemoryGovernor governor = new MemoryGovernor(65_536, new MemoryMetrics());
    MemoryScope first = MemoryScope.create("first", ScopeRole.WORKER);
    MemoryScope second = MemoryScope.create("second", ScopeRole.WORKER);
    WorkerMemoryCredit a = first.createWorkerCredit(governor);
    WorkerMemoryCredit b = second.createWorkerCredit(governor);
    a.reserve(10);
    b.reserve(10);
    assertEquals(4096 * 2, governor.outstandingBytes(), "a chunk is a sixteenth of the limit");
    MemoryLimitExceededException denied =
        assertThrows(MemoryLimitExceededException.class, () -> a.reserve(61_500));
    assertTrue(denied.getMessage().contains("held by other workers: 4086"), denied.getMessage());
    assertTrue(denied.getMessage().contains("returning 4086"), denied.getMessage());
    assertEquals(0, a.availableBytes(), "the denied worker returned its credit");
    assertEquals(20, governor.metrics().reservedBytes(), "a denial reserves nothing");
    second.close();
    a.reserve(61_500);
    assertEquals(20 + 61_500, governor.outstandingBytes());
    governor.abandonReservation(61_510);
    governor.abandonReservation(10);
    first.close();
    assertEquals(0, governor.outstandingBytes());
    assertEquals(0, governor.metrics().creditBytes());
  }

  @Test
  @Timeout(60)
  void workersWithCreditNeverExceedTheHardLimit() throws Exception {
    long limit = 64 * 1024;
    MemoryGovernor governor = new MemoryGovernor(limit, new MemoryMetrics());
    ExecutorService executor = Executors.newFixedThreadPool(9);
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      CountDownLatch start = new CountDownLatch(1);
      AtomicBoolean done = new AtomicBoolean();
      AtomicInteger violations = new AtomicInteger();
      AtomicInteger denials = new AtomicInteger();
      List<Future<?>> workers = new ArrayList<>();
      for (int w = 0; w < 8; w++) {
        int seed = w;
        workers.add(
            executor.submit(
                () -> {
                  start.await();
                  Random random = new Random(seed);
                  try (MemoryScope scope = MemoryScope.create("worker-" + seed, ScopeRole.WORKER)) {
                    WorkerMemoryCredit credit = scope.createWorkerCredit(governor);
                    List<MemoryOwner> held = new ArrayList<>();
                    for (int i = 0; i < 5_000; i++) {
                      try {
                        held.add(
                            MemoryOwner.allocate(
                                allocator,
                                256L << random.nextInt(5),
                                MemoryPurpose.DATA,
                                governor,
                                credit,
                                scope));
                      } catch (MemoryLimitExceededException denied) {
                        denials.incrementAndGet();
                      }
                      if (held.size() > 3 || (!held.isEmpty() && random.nextBoolean())) {
                        held.remove(0).close();
                      }
                    }
                  }
                  return null;
                }));
      }
      Future<?> sampler =
          executor.submit(
              () -> {
                start.await();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(55);
                while (!done.get()
                    && System.nanoTime() < deadline
                    && !Thread.currentThread().isInterrupted()) {
                  if (governor.outstandingBytes() > limit) {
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
      assertEquals(0, violations.get(), "outstanding bytes including credit exceeded the limit");
      assertTrue(denials.get() > 0, "the workload must press against the limit");
      assertEquals(0, governor.outstandingBytes());
      assertEquals(0, governor.metrics().creditBytes());
      assertEquals(0, governor.metrics().currentBytes());
      assertEquals(0, governor.metrics().reservedBytes());
    } finally {
      executor.shutdownNow();
      assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
    }
  }
}
