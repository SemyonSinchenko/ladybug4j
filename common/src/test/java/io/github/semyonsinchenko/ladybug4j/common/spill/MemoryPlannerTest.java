package io.github.semyonsinchenko.ladybug4j.common.spill;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryLimitExceededException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.RegionFallback;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.memory.SegmentLifetimeMode;
import io.github.semyonsinchenko.ladybug4j.common.vector.ScratchBuffers;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Memory-manager "Memory classes", "Fair grants from measured bytes", "A consumer at its grant
 * spills itself", "Denied reservations free spillable memory themselves" and "Pipeline start
 * reserves each consumer's minimum", and common/spill "Spilled runs return their memory", with test
 * consumers of the sealed-run shape. Every concurrent scenario runs under a hard timeout: a hang
 * fails the test.
 */
@Timeout(300)
class MemoryPlannerTest {

  private static final long MIB = 1L << 20;
  private static final long CHUNK = 256L << 10;

  @TempDir Path temp;

  private SpillManager spill;
  private final List<AutoCloseable> toClose = new ArrayList<>();

  @BeforeEach
  void open() {
    spill = SpillManager.open(new SpillOptions(temp, 0));
  }

  @AfterEach
  void close() throws Exception {
    for (int i = toClose.size() - 1; i >= 0; i--) {
      toClose.get(i).close();
    }
    spill.close();
    assertEquals(0, spill.usedBytes());
  }

  private MemoryManager manager(long budget, Duration wait) {
    return new MemoryManager(budget, budget, wait);
  }

  private MemoryPlanner planner(MemoryManager manager, long minRun) {
    return new MemoryPlanner(manager, spill, new MemoryPlanner.Settings(minRun));
  }

  /** A query: its governor under {@code manager}, its plan and scope, closed after the test. */
  private record Query(MemoryGovernor governor, QueryMemoryPlan plan, MemoryScope scope) {}

  private Query query(MemoryManager manager, MemoryPlanner planner, long limit, long id) {
    MemoryGovernor governor =
        MemoryGovernor.child(
            manager,
            MemoryPool.EXECUTION,
            "query " + id,
            limit,
            0,
            new MemoryMetrics(),
            SegmentLifetimeMode.OWNER,
            null);
    QueryMemoryPlan plan = planner.openQuery(governor, id);
    MemoryScope scope = MemoryScope.create("query " + id, ScopeRole.QUERY);
    Query query = new Query(governor, plan, scope);
    toClose.add(
        () -> {
          plan.close();
          scope.close();
          assertEquals(0, governor.outstandingBytes(), "query " + id + " released everything");
          governor.close();
        });
    return query;
  }

  private static TestConsumer consumer(Query query, String name) {
    TestConsumer consumer = new TestConsumer(name, query.plan(), query.scope(), CHUNK);
    query.plan().register(consumer);
    return consumer;
  }

  private static long expectedSum(int chunks) {
    return (long) chunks * (chunks + 1) / 2;
  }

  @Test
  void waterFillIsMaxMinFair() {
    assertArrayEquals(new long[] {50, 50}, MemoryPlanner.waterFill(100, new long[] {100, 100}));
    assertArrayEquals(new long[] {10, 90}, MemoryPlanner.waterFill(100, new long[] {10, 100}));
    assertArrayEquals(
        new long[] {20, 40, 40}, MemoryPlanner.waterFill(100, new long[] {20, 1000, 1000}));
    assertArrayEquals(new long[] {5, 7}, MemoryPlanner.waterFill(100, new long[] {5, 7}));
    assertArrayEquals(new long[] {}, MemoryPlanner.waterFill(100, new long[] {}));
  }

  @Test
  void classesAddUpAndSpillingReturnsBytesAtOnce() {
    MemoryManager manager = manager(256 * MIB, Duration.ofSeconds(5));
    MemoryPlanner planner = planner(manager, 0);
    Query query = query(manager, planner, 256 * MIB, 1);
    TestConsumer consumer = consumer(query, "c");
    for (int i = 0; i < 32; i++) {
      consumer.append(CHUNK);
    }
    ScratchBuffers.Allocation working =
        ScratchBuffers.allocate(MIB, query.governor(), query.scope());
    ScratchBuffers.Allocation pinned =
        ScratchBuffers.allocate(2 * MIB, query.governor(), query.scope());
    query.plan().pinned(2 * MIB);
    QueryMemoryPlan.Classes classes = query.plan().classes();
    assertEquals(8 * MIB, classes.spillable());
    assertEquals(2 * MIB, classes.pinned());
    assertEquals(
        query.governor().outstandingBytes(),
        classes.spillable() + classes.pinned() + classes.working());
    consumer.seal();
    long before = query.governor().outstandingBytes();
    assertEquals(8 * MIB, consumer.spillDownTo(0));
    assertEquals(before - 8 * MIB, query.governor().outstandingBytes());
    assertEquals(1, consumer.spilledRuns());
    assertTrue(spill.usedBytes() >= 8 * MIB);
    assertEquals(expectedSum(32), consumer.checksum(query.governor()));
    query.plan().pinned(-2 * MIB);
    pinned.lease().close();
    pinned.owner().close();
    working.lease().close();
    working.owner().close();
    consumer.dropAll();
  }

  @Test
  void spillableStateStaysOutsideTheExecutionRegion() {
    MemoryManager manager = manager(256 * MIB, Duration.ofSeconds(5));
    MemoryPlanner planner = planner(manager, 0);
    MemoryMetrics metrics = new MemoryMetrics();
    MemoryGovernor governor =
        MemoryGovernor.child(
            manager,
            MemoryPool.EXECUTION,
            "region query",
            256 * MIB,
            0,
            metrics,
            SegmentLifetimeMode.EXECUTION_REGION,
            null);
    QueryMemoryPlan plan = planner.openQuery(governor, 9);
    MemoryScope scope = MemoryScope.create("region query", ScopeRole.QUERY);
    TestConsumer consumer = new TestConsumer("c", plan, scope, CHUNK);
    plan.register(consumer);
    for (int i = 0; i < 8; i++) {
      consumer.append(CHUNK);
    }
    assertEquals(8, metrics.regionSnapshot().fallbacks(RegionFallback.SPILLABLE));
    consumer.seal();
    long before = manager.currentBytes(MemoryPool.EXECUTION);
    consumer.spillDownTo(0);
    assertEquals(before - 8 * CHUNK, manager.currentBytes(MemoryPool.EXECUTION));
    consumer.dropAll();
    plan.close();
    scope.close();
    governor.close();
  }

  @Test
  void claimsRacePinsAndEveryRunIsSpilledAtMostOnce() throws Exception {
    MemoryManager manager = manager(1024 * MIB, Duration.ofSeconds(5));
    MemoryPlanner planner = planner(manager, 0);
    Query query = query(manager, planner, 1024 * MIB, 1);
    TestConsumer consumer = consumer(query, "c");
    int runs = 64;
    for (int r = 0; r < runs; r++) {
      consumer.append(CHUNK);
      consumer.seal();
    }
    ExecutorService threads = Executors.newFixedThreadPool(8);
    try {
      List<Future<?>> futures = new ArrayList<>();
      AtomicInteger spilled = new AtomicInteger();
      for (int t = 0; t < 8; t++) {
        int seed = t;
        futures.add(
            threads.submit(
                () -> {
                  Random random = new Random(seed);
                  List<SpillableRun> all = consumer.runs();
                  for (int i = 0; i < 2000; i++) {
                    TestConsumer.Run run = (TestConsumer.Run) all.get(random.nextInt(all.size()));
                    if (random.nextBoolean()) {
                      if (consumer.spill(run) > 0) {
                        spilled.incrementAndGet();
                      }
                    } else if (run.pin() == SpillableRun.Pin.IN_MEMORY) {
                      try {
                        long value =
                            run.chunks
                                .get(0)
                                .segment()
                                .get(java.lang.foreign.ValueLayout.JAVA_LONG_UNALIGNED, 0);
                        assertTrue(value >= 1 && value <= runs);
                      } finally {
                        run.unpin();
                      }
                    } else {
                      assertTrue(run.isSpilled());
                    }
                  }
                  return null;
                }));
      }
      for (Future<?> future : futures) {
        future.get(120, TimeUnit.SECONDS);
      }
      assertEquals(spilled.get(), consumer.spilledRuns());
      assertTrue(spilled.get() <= runs);
      assertEquals(expectedSum(runs), consumer.checksum(query.governor()));
    } finally {
      threads.shutdownNow();
    }
    consumer.dropAll();
  }

  @Test
  void twoQueriesShareTheRoomAndBothCompleteBySpilling() throws Exception {
    long budget = 64 * MIB;
    MemoryManager manager = manager(budget, Duration.ofSeconds(10));
    MemoryPlanner planner = planner(manager, 0);
    Query a = query(manager, planner, budget, 1);
    Query b = query(manager, planner, budget, 2);
    TestConsumer ca = consumer(a, "a");
    TestConsumer cb = consumer(b, "b");
    assertEquals((budget - 2 * CHUNK) / 2, ca.grant());
    assertEquals((budget - 2 * CHUNK) / 2, cb.grant());
    int chunks = (int) (budget * 3 / 4 / CHUNK);
    ExecutorService threads = Executors.newFixedThreadPool(2);
    try {
      CyclicBarrier start = new CyclicBarrier(2);
      Future<?> fa = threads.submit(() -> run(ca, start, chunks));
      Future<?> fb = threads.submit(() -> run(cb, start, chunks));
      fa.get(120, TimeUnit.SECONDS);
      fb.get(120, TimeUnit.SECONDS);
    } finally {
      threads.shutdownNow();
    }
    assertTrue(ca.spilledRuns() > 0 && cb.spilledRuns() > 0);
    assertEquals(expectedSum(chunks), ca.checksum(a.governor()));
    assertEquals(expectedSum(chunks), cb.checksum(b.governor()));
    ca.dropAll();
    cb.dropAll();
  }

  private static Void run(TestConsumer consumer, CyclicBarrier start, int chunks) throws Exception {
    consumer.ownedBy(Thread.currentThread());
    start.await(30, TimeUnit.SECONDS);
    for (int i = 0; i < chunks; i++) {
      consumer.batch(CHUNK);
    }
    return null;
  }

  @Test
  void aSmallConsumerLeavesItsShareToOthers() {
    long budget = 64 * MIB;
    MemoryManager manager = manager(budget, Duration.ofSeconds(5));
    MemoryPlanner planner = planner(manager, 0);
    Query a = query(manager, planner, budget, 1);
    Query b = query(manager, planner, budget, 2);
    TestConsumer small = consumer(a, "small");
    TestConsumer big = consumer(b, "big");
    for (int i = 0; i < 4; i++) {
      small.batch(CHUNK);
    }
    int chunks = (int) ((budget - 4 * MIB) / CHUNK);
    for (int i = 0; i < chunks; i++) {
      big.batch(CHUNK);
    }
    assertEquals(0, big.spilledRuns(), "free room is borrowed, not spilled");
    assertTrue(big.bytes() > budget / 2 + 16 * MIB, "big holds " + big.bytes());
    small.dropAll();
    big.dropAll();
  }

  @Test
  void firstComeDoesNotTakeEverything() {
    long budget = 64 * MIB;
    MemoryManager manager = manager(budget, Duration.ofSeconds(5));
    MemoryPlanner planner = planner(manager, 0);
    Query first = query(manager, planner, budget, 1);
    TestConsumer early = consumer(first, "early");
    int most = (int) (budget * 7 / 8 / CHUNK);
    for (int i = 0; i < most; i++) {
      early.batch(CHUNK);
    }
    assertEquals(0, early.spilledRuns());
    early.seal();
    // The early worker's task has ended; its published runs belong to no running thread.
    early.ownedBy(null);
    Query second = query(manager, planner, budget, 2);
    TestConsumer late = consumer(second, "late");
    assertTrue(Math.abs(late.grant() - budget / 2) <= MIB, "late grant " + late.grant());
    int share = (int) (budget * 7 / 16 / CHUNK);
    for (int i = 0; i < share; i++) {
      late.batch(CHUNK);
    }
    assertTrue(early.spilledRuns() > 0, "the borrower's runs were spilled");
    assertTrue(early.stolenRuns() > 0, "by the late query's thread");
    assertEquals(0, late.spilledRuns(), "the late query keeps its fair share");
    assertEquals(expectedSum(most), early.checksum(first.governor()));
    early.dropAll();
    late.dropAll();
  }

  @Test
  void aConsumerStaysWithinItsGrantAndNeverWaits() {
    long budget = 64 * MIB;
    MemoryManager manager = manager(budget, Duration.ofSeconds(5));
    MemoryPlanner planner = planner(manager, 0);
    Query other = query(manager, planner, budget, 1);
    TestConsumer occupant = consumer(other, "occupant");
    for (int i = 0; i < 8; i++) {
      occupant.batch(CHUNK);
    }
    Query query = query(manager, planner, budget, 2);
    TestConsumer consumer = consumer(query, "c");
    long grant = consumer.grant();
    long waits = executionWaits(manager);
    int chunks = (int) (10 * grant / CHUNK);
    for (int i = 0; i < chunks; i++) {
      consumer.batch(CHUNK);
      assertTrue(consumer.bytes() <= consumer.grant() + CHUNK);
    }
    assertEquals(waits, executionWaits(manager), "no memory wait");
    assertEquals(expectedSum(chunks), consumer.checksum(query.governor()));
    occupant.dropAll();
    consumer.dropAll();
  }

  /**
   * A growth bound fixed above half the fair share would seal at every batch, each run a few rows;
   * the seal waits until the open run holds a quarter of the bound (below the minimum run size).
   */
  @Test
  void aFixedGrowthBoundNearHalfTheShareSealsRunsWorthAReset() {
    long budget = 4 * MIB;
    long minRun = MIB;
    MemoryManager manager = manager(budget, Duration.ofSeconds(5));
    MemoryPlanner planner = planner(manager, minRun);
    Query query = query(manager, planner, budget, 1);
    TestConsumer consumer = new TestConsumer("c", query.plan(), query.scope(), 3 * MIB);
    query.plan().register(consumer);
    assertTrue(consumer.entitlement() / 2 < consumer.batchGrowthBytes(), "the bound passes half");
    long waits = executionWaits(manager);
    long chunk = 8L << 10;
    int chunks = (int) (6 * MIB / chunk);
    for (int i = 0; i < chunks; i++) {
      consumer.batch(chunk);
    }
    List<SpillableRun> sealed = consumer.runs();
    assertTrue(!sealed.isEmpty(), "the consumer sealed");
    long floor = Math.min(Math.min(minRun, consumer.grant()), consumer.batchGrowthBytes() / 4);
    assertEquals(3 * MIB / 4, floor, "a quarter of the fixed bound, below the minimum run size");
    for (SpillableRun run : sealed) {
      assertTrue(run.bytes() >= floor, "run of " + run.bytes());
    }
    assertTrue(sealed.size() <= 8, sealed.size() + " runs");
    assertEquals(waits, executionWaits(manager), "no memory wait");
    assertEquals(expectedSum(chunks), consumer.checksum(query.governor()));
    consumer.dropAll();
  }

  private static long executionWaits(MemoryManager manager) {
    return manager.status().pool(MemoryPool.EXECUTION).waitCount();
  }

  @Test
  void everyWorkerDeniedAtOnceCompletesBySpilling() throws Exception {
    long limit = 32 * MIB;
    MemoryManager manager = manager(256 * MIB, Duration.ofSeconds(10));
    MemoryPlanner planner = planner(manager, 0);
    Query query = query(manager, planner, limit, 1);
    int workers = 4;
    List<TestConsumer> consumers = new ArrayList<>();
    for (int w = 0; w < workers; w++) {
      consumers.add(new TestConsumer("w" + w, query.plan(), query.scope(), 2 * CHUNK));
    }
    // Fill the limit with sealed runs first, then deny every worker in the same instant.
    for (TestConsumer consumer : consumers) {
      query.plan().register(consumer);
      for (int i = 0; i < (int) (limit / workers / CHUNK) - 1; i++) {
        consumer.append(CHUNK);
      }
      consumer.seal();
    }
    ExecutorService threads = Executors.newFixedThreadPool(workers);
    try {
      CyclicBarrier together = new CyclicBarrier(workers);
      List<Future<?>> futures = new ArrayList<>();
      for (TestConsumer consumer : consumers) {
        futures.add(
            threads.submit(
                () -> {
                  consumer.ownedBy(Thread.currentThread());
                  together.await(30, TimeUnit.SECONDS);
                  for (int i = 0; i < 12; i++) {
                    consumer.append(2 * CHUNK);
                  }
                  return null;
                }));
      }
      for (Future<?> future : futures) {
        future.get(60, TimeUnit.SECONDS);
      }
    } finally {
      threads.shutdownNow();
    }
    long spilled = 0;
    for (TestConsumer consumer : consumers) {
      spilled += consumer.spilledRuns();
      consumer.dropAll();
    }
    assertTrue(spilled > 0);
  }

  @Test
  void waitingThreadsSpillRunsOfEndedWorkersThemselves() throws Exception {
    long budget = 48 * MIB;
    MemoryManager manager = manager(budget, Duration.ofSeconds(10));
    MemoryPlanner planner = planner(manager, 0);
    Query query = query(manager, planner, budget, 1);
    // Runs of workers whose tasks have ended: published, owned by no running thread.
    TestConsumer published = consumer(query, "published");
    for (int i = 0; i < (int) (budget / CHUNK) - 8; i++) {
      published.append(CHUNK);
      if (i % 16 == 15) {
        published.seal();
      }
    }
    published.seal();
    published.ownedBy(null);
    // Two scheduler threads, both needing more than the free budget.
    ExecutorService scheduler = Executors.newFixedThreadPool(2);
    try {
      List<Future<?>> futures = new ArrayList<>();
      for (int t = 0; t < 2; t++) {
        futures.add(
            scheduler.submit(
                () -> {
                  List<ScratchBuffers.Allocation> working = new ArrayList<>();
                  for (int i = 0; i < 32; i++) {
                    working.add(ScratchBuffers.allocate(CHUNK, query.governor(), query.scope()));
                  }
                  for (ScratchBuffers.Allocation allocation : working) {
                    allocation.lease().close();
                    allocation.owner().close();
                  }
                  return null;
                }));
      }
      for (Future<?> future : futures) {
        future.get(60, TimeUnit.SECONDS);
      }
    } finally {
      scheduler.shutdownNow();
    }
    assertTrue(published.stolenRuns() > 0);
    published.dropAll();
  }

  @Test
  void aQueryLimitDenialSpillsInsteadOfFailing() {
    long limit = 16 * MIB;
    MemoryManager manager = manager(256 * MIB, Duration.ofSeconds(5));
    MemoryPlanner planner = planner(manager, 0);
    Query query = query(manager, planner, limit, 1);
    TestConsumer consumer = consumer(query, "c");
    for (int i = 0; i < (int) (limit / CHUNK); i++) {
      consumer.append(CHUNK);
    }
    consumer.seal();
    ScratchBuffers.Allocation working =
        ScratchBuffers.allocate(4 * MIB, query.governor(), query.scope());
    assertTrue(consumer.spilledRuns() > 0);
    working.lease().close();
    working.owner().close();
    consumer.dropAll();
  }

  @Test
  void withNothingSpillableQueriesFailWithinTheirWaitAndNoneHangs() throws Exception {
    long budget = 32 * MIB;
    MemoryManager manager = manager(budget, Duration.ofMillis(300));
    MemoryPlanner planner = planner(manager, 0);
    List<Query> queries = new ArrayList<>();
    for (int q = 0; q < 4; q++) {
      queries.add(query(manager, planner, budget, q));
    }
    ExecutorService threads = Executors.newFixedThreadPool(4);
    AtomicInteger failed = new AtomicInteger();
    // A query that got its memory holds it until every query has succeeded or failed.
    java.util.concurrent.CountDownLatch settled = new java.util.concurrent.CountDownLatch(4);
    try {
      List<Future<?>> futures = new ArrayList<>();
      for (Query query : queries) {
        futures.add(
            threads.submit(
                () -> {
                  List<ScratchBuffers.Allocation> working = new ArrayList<>();
                  try {
                    for (int i = 0; i < 48; i++) {
                      working.add(ScratchBuffers.allocate(CHUNK, query.governor(), query.scope()));
                    }
                    settled.countDown();
                    assertTrue(settled.await(30, TimeUnit.SECONDS));
                  } catch (MemoryLimitExceededException expected) {
                    failed.incrementAndGet();
                    settled.countDown();
                  } finally {
                    for (ScratchBuffers.Allocation allocation : working) {
                      allocation.lease().close();
                      allocation.owner().close();
                    }
                  }
                  return null;
                }));
      }
      for (Future<?> future : futures) {
        future.get(60, TimeUnit.SECONDS);
      }
    } finally {
      threads.shutdownNow();
    }
    assertTrue(failed.get() >= 1);
  }

  @Test
  void aPipelineStartFailsWhenTheRoomCannotGiveTheMinimum() {
    long budget = 64 * MIB;
    MemoryManager manager = manager(budget, Duration.ofMillis(300));
    MemoryPlanner planner = planner(manager, 8 * MIB);
    Query query = query(manager, planner, budget, 1);
    query.plan().pipelineStarting(4);
    MemoryLimitExceededException failure =
        assertThrows(MemoryLimitExceededException.class, () -> query.plan().pipelineStarting(16));
    assertTrue(
        failure.getMessage().contains("minimum run size of " + 8 * MIB), failure.getMessage());
    assertTrue(query.plan().pipelineStartWaitNanos() >= TimeUnit.MILLISECONDS.toNanos(300));
  }

  /**
   * The query's consumers that still append keep their share at a pipeline start; finished ones,
   * which hold only sealed runs that the new consumers could spill, do not dilute the minimum.
   */
  @Test
  void finishedConsumersDoNotDiluteAPipelineStart() {
    long budget = 64 * MIB;
    MemoryManager manager = manager(budget, Duration.ofMillis(300));
    MemoryPlanner planner = planner(manager, 8 * MIB);
    Query query = query(manager, planner, budget, 1);
    List<TestConsumer> earlier = new ArrayList<>();
    for (int c = 0; c < 4; c++) {
      earlier.add(consumer(query, "earlier " + c));
    }
    assertThrows(MemoryLimitExceededException.class, () -> query.plan().pipelineStarting(4));
    for (TestConsumer consumer : earlier) {
      consumer.ownedBy(null);
    }
    query.plan().pipelineStarting(4);
  }
}
