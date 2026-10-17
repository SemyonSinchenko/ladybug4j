package io.github.semyonsinchenko.ladybug4j.common.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
}
