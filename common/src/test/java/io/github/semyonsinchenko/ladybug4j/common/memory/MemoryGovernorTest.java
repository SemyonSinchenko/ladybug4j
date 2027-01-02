package io.github.semyonsinchenko.ladybug4j.common.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.accounting.MemoryBudgetExceededException;
import java.time.Duration;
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
import java.util.concurrent.atomic.AtomicReference;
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
    try (NativeAllocator allocator = new NativeAllocator()) {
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
    try (NativeAllocator allocator = new NativeAllocator()) {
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
                    // Each owner closes its own arena, a handshake with every JVM thread, which
                    // takes tens of times longer on a loaded host; 1,000 allocations per worker
                    // keep eight workers contending for the limit within the join timeout there.
                    for (int i = 0; i < 1_000; i++) {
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

  private static MemoryManager budget(long bytes, Duration waitTimeout) {
    return new MemoryManager(bytes, Long.MAX_VALUE, waitTimeout);
  }

  private static MemoryGovernor child(MemoryManager manager, String name, long limit, long floor) {
    return MemoryGovernor.child(
        manager, MemoryPool.EXECUTION, name, limit, floor, new MemoryMetrics());
  }

  @Test
  void queryLimitDenialLeavesTheBudgetUnchanged() {
    MemoryManager manager = budget(10_000, Duration.ofSeconds(10));
    MemoryGovernor governor = child(manager, "query 1", 1_000, 0);
    governor.reserve(600);
    MemoryLimitExceededException denied =
        assertThrows(MemoryLimitExceededException.class, () -> governor.reserve(500));
    assertTrue(!(denied instanceof MemoryBudgetExceededException), denied.toString());
    assertEquals(600, manager.totalBytes());
    assertEquals(600, governor.holder().bytes());
    assertEquals(600, governor.outstandingBytes());
  }

  @Test
  @Timeout(30)
  void budgetDenialLeavesTheGovernorUnchanged() {
    MemoryManager manager = budget(1_000, Duration.ofMillis(100));
    MemoryGovernor other = child(manager, "query 1", 10_000, 0);
    MemoryGovernor governor = child(manager, "query 2", 10_000, 0);
    other.reserve(700);
    governor.reserve(200);
    MemoryBudgetExceededException denied =
        assertThrows(MemoryBudgetExceededException.class, () -> governor.reserve(200));
    assertTrue(denied.getMessage().contains("'query 1' EXECUTION 700 bytes"), denied.getMessage());
    assertEquals(200, governor.outstandingBytes());
    assertEquals(200, governor.metrics().reservedBytes());
    assertEquals(200, governor.holder().bytes());
    assertEquals(900, manager.totalBytes());
  }

  @Test
  void resultBytesStayOnTheHolderAfterTheGovernorClosesUntilReleased() {
    try (NativeAllocator allocator = new NativeAllocator()) {
      MemoryManager manager = budget(1L << 30, Duration.ofSeconds(10));
      MemoryGovernor governor = child(manager, "query 7", 1L << 30, 4L << 20);
      assertEquals(4L << 20, manager.totalBytes(), "the floor is reserved at creation");
      MemoryScope result = MemoryScope.create("result", ScopeRole.RESULT);
      MemoryOwner owner =
          MemoryOwner.allocate(allocator, 8L << 20, MemoryPurpose.DATA, governor, result);
      assertEquals(8L << 20, manager.totalBytes(), "the floor was consumed first");
      governor.close();
      assertEquals(8L << 20, governor.holder().bytes(), "result bytes stay on the holder");
      assertEquals(
          List.of(new MemoryStatus.HolderStatus("query 7", MemoryPool.EXECUTION, 8L << 20)),
          manager.status().holders());
      owner.close();
      result.close();
      assertEquals(0, governor.holder().bytes());
      assertEquals(0, manager.totalBytes());
      assertEquals(List.of(), manager.status().holders());
    }
  }

  @Test
  @Timeout(30)
  void startedQueryKeepsItsFloorWhileAnotherHolderFillsTheBudget() {
    MemoryManager manager = budget(10_000, Duration.ofMillis(100));
    MemoryGovernor first = child(manager, "query 1", 10_000, 2_000);
    MemoryGovernor second = child(manager, "query 2", 10_000, 0);
    second.reserve(8_000);
    assertEquals(10_000, manager.totalBytes());
    long start = System.nanoTime();
    first.reserve(1_500);
    first.reserve(500);
    assertTrue(System.nanoTime() - start < TimeUnit.MILLISECONDS.toNanos(50), "no wait");
    assertThrows(MemoryBudgetExceededException.class, () -> first.reserve(1));
    // Releases refill the floor before returning bytes to the budget.
    first.abandonReservation(2_000);
    assertEquals(10_000, manager.totalBytes());
    first.reserve(2_000);
    first.abandonReservation(2_000);
    first.close();
    assertEquals(8_000, manager.totalBytes(), "close returns the unused floor");
    second.abandonReservation(8_000);
    assertEquals(0, manager.totalBytes());
  }

  @Test
  @Timeout(30)
  void floorAdmissionWaitsAndSucceedsAfterARelease() throws Exception {
    MemoryManager manager = budget(10_000, Duration.ofSeconds(10));
    MemoryGovernor other = child(manager, "query 1", 10_000, 0);
    other.reserve(9_000);
    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      Future<MemoryGovernor> admission =
          executor.submit(() -> child(manager, "query 2", 10_000, 4_000));
      Thread.sleep(100);
      assertTrue(!admission.isDone(), "admission waits for its floor");
      other.abandonReservation(5_000);
      MemoryGovernor admitted = admission.get(5, TimeUnit.SECONDS);
      assertEquals(4_000, admitted.holder().bytes());
      admitted.close();
      assertEquals(4_000, manager.totalBytes());
    } finally {
      executor.shutdownNow();
      assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
    }
  }

  @Test
  @Timeout(30)
  void floorAdmissionTimesOutWithNothingReserved() {
    MemoryManager manager = budget(10_000, Duration.ofMillis(100));
    MemoryGovernor other = child(manager, "query 1", 10_000, 0);
    other.reserve(9_000);
    MemoryBudgetExceededException denied =
        assertThrows(
            MemoryBudgetExceededException.class, () -> child(manager, "query 2", 10_000, 4_000));
    assertEquals(MemoryPool.EXECUTION, denied.pool());
    assertEquals(9_000, manager.totalBytes());
    assertEquals(
        List.of(new MemoryStatus.HolderStatus("query 1", MemoryPool.EXECUTION, 9_000)),
        manager.status().holders());
  }

  @Test
  @Timeout(30)
  void aWaitingReservationTakesFloorBytesASiblingWorkerReleases() throws Exception {
    MemoryManager manager = budget(10_000, Duration.ofSeconds(10));
    MemoryGovernor query = child(manager, "query 1", 10_000, 2_000);
    MemoryGovernor other = child(manager, "query 2", 10_000, 0);
    other.reserve(8_000);
    query.reserve(1_500);
    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      // Takes the last 500 floor bytes and waits for 500 more, which the full budget cannot give.
      Future<?> waiting = executor.submit(() -> query.reserve(1_000));
      Thread.sleep(100);
      assertTrue(!waiting.isDone(), "the reservation waits");
      // A sibling worker of the same query releases into the floor, not into the budget.
      query.abandonReservation(1_500);
      assertEquals(10_000, manager.totalBytes());
      waiting.get(5, TimeUnit.SECONDS);
      assertEquals(1_000, query.outstandingBytes());
      assertEquals(10_000, manager.totalBytes(), "the floor covered it; the budget never grew");
    } finally {
      executor.shutdownNow();
      assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
    }
    query.abandonReservation(1_000);
    query.close();
    assertEquals(8_000, manager.totalBytes(), "close returns the whole floor");
    other.abandonReservation(8_000);
    assertEquals(0, manager.totalBytes());
  }

  @Test
  @Timeout(30)
  void aWaitingReservationThatTheFloorCoversOnlyPartlyGivesTheFloorBackOnDenial() throws Exception {
    MemoryManager manager = budget(10_000, Duration.ofSeconds(1));
    MemoryGovernor query = child(manager, "query 1", 10_000, 2_000);
    MemoryGovernor other = child(manager, "query 2", 10_000, 0);
    other.reserve(8_000);
    query.reserve(1_500);
    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      // Takes the last 500 floor bytes and waits for 1_000 more; the release below refills only
      // 800 of them, so the wait times out.
      Future<?> waiting = executor.submit(() -> query.reserve(1_500));
      Thread.sleep(100);
      query.abandonReservation(800);
      java.util.concurrent.ExecutionException failure =
          assertThrows(
              java.util.concurrent.ExecutionException.class,
              () -> waiting.get(10, TimeUnit.SECONDS));
      assertTrue(failure.getCause() instanceof MemoryBudgetExceededException, failure.toString());
    } finally {
      executor.shutdownNow();
      assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
    }
    assertEquals(700, query.outstandingBytes(), "the denied reservation left nothing behind");
    assertEquals(10_000, manager.totalBytes());
    long start = System.nanoTime();
    query.reserve(1_300);
    assertTrue(
        System.nanoTime() - start < TimeUnit.MILLISECONDS.toNanos(50),
        "every floor byte the wait took came back");
    query.abandonReservation(2_000);
    query.close();
    other.abandonReservation(8_000);
    assertEquals(0, manager.totalBytes());
  }

  @Test
  @Timeout(30)
  void creditRefillDeniedByTheBudgetWaitsForTheExactRequest() throws Exception {
    MemoryManager manager = budget(64L << 20, Duration.ofSeconds(10));
    MemoryGovernor other = child(manager, "query 1", 1L << 30, 0);
    MemoryGovernor governor = child(manager, "query 2", 1L << 30, 0);
    other.reserve((64L << 20) - 512);
    MemoryScope worker = MemoryScope.create("worker", ScopeRole.WORKER);
    WorkerMemoryCredit credit = worker.createWorkerCredit(governor);
    credit.reserve(256);
    assertEquals(256, governor.outstandingBytes(), "the refill took the exact request");
    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      AtomicReference<Throwable> failure = new AtomicReference<>();
      Future<?> waiting =
          executor.submit(
              () -> {
                try {
                  credit.reserve(4096);
                } catch (Throwable denied) {
                  failure.set(denied);
                }
              });
      Thread.sleep(100);
      assertTrue(!waiting.isDone(), "the exact request waits for the budget");
      other.abandonReservation(1L << 20);
      waiting.get(5, TimeUnit.SECONDS);
      assertEquals(null, failure.get());
      assertEquals(256 + 4096, governor.outstandingBytes());
    } finally {
      executor.shutdownNow();
      assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
    }
    governor.abandonReservation(256 + 4096);
    worker.close();
    assertEquals(0, governor.holder().bytes());
  }

  @Test
  void twoQueriesCreditCountsInTheirGovernorsAndExecutionAndReturnsOnClose() {
    MemoryManager manager = budget(1L << 30, Duration.ofSeconds(10));
    MemoryGovernor first = child(manager, "query 1", 64L << 20, 0);
    MemoryGovernor second = child(manager, "query 2", 64L << 20, 0);
    MemoryScope firstWorker = MemoryScope.create("first", ScopeRole.WORKER);
    MemoryScope secondWorker = MemoryScope.create("second", ScopeRole.WORKER);
    WorkerMemoryCredit a = firstWorker.createWorkerCredit(first);
    WorkerMemoryCredit b = secondWorker.createWorkerCredit(second);
    a.reserve(10);
    b.reserve(10);
    first.abandonReservation(10);
    second.abandonReservation(10);
    long chunk = 1L << 20;
    assertEquals(chunk - 10, first.metrics().creditBytes());
    assertEquals(chunk - 10, first.outstandingBytes());
    assertEquals(chunk - 10, second.outstandingBytes());
    assertEquals(
        2 * (chunk - 10), manager.status().pool(MemoryPool.EXECUTION).currentBytes(), "credit");
    firstWorker.close();
    secondWorker.close();
    assertEquals(0, first.outstandingBytes());
    assertEquals(0, second.outstandingBytes());
    assertEquals(0, manager.status().pool(MemoryPool.EXECUTION).currentBytes());
  }

  @Test
  @Timeout(30)
  void cancelWaitsEndsAGovernorWaitWithACancellation() throws Exception {
    MemoryManager manager = budget(1_000, Duration.ofSeconds(10));
    MemoryGovernor other = child(manager, "query 1", 10_000, 0);
    MemoryGovernor governor = child(manager, "query 2", 10_000, 0);
    other.reserve(1_000);
    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      Future<?> waiting = executor.submit(() -> governor.reserve(10));
      Thread.sleep(100);
      governor.cancelWaits();
      java.util.concurrent.ExecutionException failure =
          assertThrows(
              java.util.concurrent.ExecutionException.class,
              () -> waiting.get(5, TimeUnit.SECONDS));
      assertTrue(
          failure.getCause() instanceof java.util.concurrent.CancellationException,
          String.valueOf(failure.getCause()));
      assertEquals(0, governor.outstandingBytes());
      assertEquals(1_000, manager.totalBytes());
    } finally {
      executor.shutdownNow();
      assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
    }
  }
}
