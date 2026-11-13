package io.github.semyonsinchenko.ladybug4j.common.vector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.memory.BufferLease;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryOwner;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.memory.SegmentLifetimeMode;
import io.github.semyonsinchenko.ladybug4j.common.testing.ExecutionEnd;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.arrow.memory.RootAllocator;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Multi-worker races over the bounded chunk-slot pool: publication, retain, batch return,
 * slot-owner close, and slot reacquisition collide under busy race barriers, and the metrics
 * reconcile exactly once every worker has joined.
 *
 * <p>Shaping follows the pool protocol: {@code markPublished()} and {@code close()} stay
 * program-ordered on the borrower thread of its worker-local batch; every other boundary (queue
 * handoff, competing acquire, racing reacquire, retain against the discard) collides without a
 * happens-before edge. The barrier is a busy latch, so colliding operations start together without
 * sleep-based timing, and every race participant carries a finite deadline that fails the test
 * deterministically instead of hanging. Every executor join, future wait, and latch wait is bounded
 * and asserted.
 */
class PoolConcurrencyRaceTest {

  private static final int CAPACITY = 16;
  private static final int JOIN_TIMEOUT_SECONDS = 30;

  private static final VectorLayout NUMBERS = VectorLayout.fixedWidth(8, true);

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  @Timeout(120)
  void publishedSlotDiscardsRacingCompetingAcquireAndTheConsumerLeaseStaysReadable(
      SegmentLifetimeMode mode) throws Exception {
    int rounds = 10;
    for (int round = 0; round < rounds; round++) {
      try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
        long baseline = allocator.getAllocatedMemory();
        MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), mode);
        try (MemoryScope scope = MemoryScope.create("race-a-" + round, ScopeRole.WORKER)) {
          DataChunkPool pool = DataChunkPool.create("chunks", 1, CAPACITY, governor, scope);
          pool.defineShape(List.of(NUMBERS));
          MemoryScope consumerScope = scope.createChild("consumer", ScopeRole.WORKER);
          RaceBarrier barrier = new RaceBarrier(3);
          SynchronousQueue<BufferLease> publication = new SynchronousQueue<>();
          AtomicReference<PooledBatch> producerBatch = new AtomicReference<>();
          AtomicReference<PooledBatch> competitorBatch = new AtomicReference<>();
          AtomicReference<DataChunk> publishedShell = new AtomicReference<>();
          AtomicReference<BufferLease> consumerLease = new AtomicReference<>();

          ExecutorService executor = Executors.newFixedThreadPool(3);
          try {
            Future<?> producer =
                executor.submit(
                    () -> {
                      PooledBatch batch = pool.acquire();
                      producerBatch.set(batch);
                      DataChunk chunk = batch.chunk();
                      publishedShell.set(chunk);
                      for (int i = 0; i < CAPACITY; i++) {
                        chunk.vector(0).setLong(i, 1000L + i);
                      }
                      // Publication: retain into the consumer scope, then hand the lease over the
                      // queue; the handoff is the happens-before edge for the consumer's reads.
                      MemoryOwner valueOwner = chunk.vector(0).valueBufferForPublication().owner();
                      BufferLease lease = valueOwner.lease(consumerScope);
                      consumerLease.set(lease);
                      batch.markPublished();
                      assertTrue(
                          publication.offer(lease, JOIN_TIMEOUT_SECONDS, TimeUnit.SECONDS),
                          "publication handoff must be received");
                      barrier.arriveAndAwaitRelease();
                      // The return of a published batch discards the slot and closes its owners
                      // while the consumer read and the competing acquire are in flight.
                      batch.close();
                      return null;
                    });
            Future<?> consumer =
                executor.submit(
                    () -> {
                      BufferLease lease = publication.poll(JOIN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                      assertNotNull(lease, "consumer must receive the published lease");
                      barrier.arriveAndAwaitRelease();
                      assertAllValuesReadable(lease, 1000L);
                      return null;
                    });
            Future<?> competitor =
                executor.submit(
                    () -> {
                      barrier.arriveAndAwaitRelease();
                      // While the published batch is live, the only slot cannot be handed out;
                      // once its discard won, a fresh slot is built. The published slot itself
                      // must never come back.
                      PooledBatch won = null;
                      long deadline = deadlineNanos();
                      while (won == null && System.nanoTime() < deadline) {
                        try {
                          won = pool.acquire();
                        } catch (IllegalStateException expectedWhileBatchIsLive) {
                          Thread.onSpinWait();
                        }
                      }
                      assertTrue(won != null, "competitor must win the rebuilt slot in time");
                      competitorBatch.set(won);
                      assertNotSame(
                          publishedShell.get(),
                          won.chunk(),
                          "the published slot must never be handed out again");
                      won.close();
                      return null;
                    });

            assertTrue(barrier.awaitArrivals(), "round " + round + " racers must arrive");
            barrier.release();
            producer.get(JOIN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            consumer.get(JOIN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            competitor.get(JOIN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
          } finally {
            executor.shutdown();
            assertTrue(
                executor.awaitTermination(JOIN_TIMEOUT_SECONDS, TimeUnit.SECONDS),
                "round " + round + " workers must finish");
          }

          // The returned producer handle is stale: every access fails deterministically.
          PooledBatch stale = producerBatch.get();
          assertThrows(IllegalStateException.class, stale::chunk, "round " + round);
          assertThrows(IllegalStateException.class, stale::markPublished, "round " + round);
          assertThrows(IllegalStateException.class, stale::close, "round " + round);
          assertEquals(2L, stale.generation(), "round " + round);
          assertEquals(2L, competitorBatch.get().generation(), "round " + round);

          MemoryMetrics.Snapshot snapshot = governor.metrics().snapshot();
          assertEquals(2, snapshot.poolAllocations(), "round " + round);
          assertEquals(0, snapshot.poolReuses(), "round " + round);
          assertEquals(1, snapshot.poolDiscards(), "round " + round);

          pool.close();
          // The consumer lease outlived the discard, the rebuild, and the pool itself.
          assertAllValuesReadable(consumerLease.get(), 1000L);
          consumerLease.get().close();
          consumerScope.close();

          ExecutionEnd.release(governor);
          MemoryMetrics.Snapshot closed = governor.metrics().snapshot();
          assertEquals(closed.ownersAllocated(), closed.ownersReleased(), "round " + round);
          assertEquals(0, closed.ownersOutstanding(), "round " + round);
          assertEquals(closed.leasesRetained(), closed.leasesReleased(), "round " + round);
          assertEquals(0, closed.leasesOutstanding(), "round " + round);
          assertEquals(0L, closed.currentBytes(), "round " + round);
          assertEquals(baseline, allocator.getAllocatedMemory(), "round " + round);
        }
      }
    }
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  @Timeout(120)
  void racingAcquireAndReacquireAwardTheIdleSlotExactlyOnceAndStaleViewsFail(
      SegmentLifetimeMode mode) throws Exception {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      long baseline = allocator.getAllocatedMemory();
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), mode);
      try (MemoryScope scope = MemoryScope.create("race-b", ScopeRole.WORKER)) {
        DataChunkPool pool = DataChunkPool.create("chunks", 1, 8, governor, scope);
        pool.defineShape(List.of(NUMBERS));

        PooledBatch first = pool.acquire();
        long shellDataAddress = first.chunk().vector(0).dataSnapshot().address();
        long firstGeneration = first.generation();
        first.chunk().vector(0).setLong(0, 7L);
        first.close();

        // Two waves of racers collide over the one idle slot: exactly one racer wins it, through
        // either entry point, and the shell generation increases by exactly two per wave - one
        // advance at return and one at the next acquisition.
        for (int wave = 0; wave < 2; wave++) {
          int racers = 6;
          ExecutorService executor = Executors.newFixedThreadPool(racers);
          RaceBarrier barrier = new RaceBarrier(racers);
          List<Future<PooledBatch>> outcomes = new ArrayList<>(racers);
          try {
            for (int i = 0; i < racers; i++) {
              boolean reacquire = i % 2 == 0;
              outcomes.add(
                  executor.submit(
                      () -> {
                        barrier.arriveAndAwaitRelease();
                        try {
                          return reacquire ? pool.reacquire(first) : pool.acquire();
                        } catch (IllegalStateException lost) {
                          return null;
                        }
                      }));
            }
            assertTrue(barrier.awaitArrivals(), "wave " + wave + " racers must arrive");
            barrier.release();
          } finally {
            executor.shutdown();
            assertTrue(
                executor.awaitTermination(JOIN_TIMEOUT_SECONDS, TimeUnit.SECONDS),
                "wave " + wave + " racers must finish");
          }
          PooledBatch winner = null;
          int winners = 0;
          for (Future<PooledBatch> outcome : outcomes) {
            PooledBatch batch = outcome.get(JOIN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (batch != null) {
              winners++;
              winner = batch;
            }
          }
          assertEquals(1, winners, "wave " + wave);
          assertEquals(
              shellDataAddress, winner.chunk().vector(0).dataSnapshot().address(), "wave " + wave);
          assertEquals(firstGeneration + 2 * (wave + 1), winner.generation(), "wave " + wave);
          assertEquals(wave + 1, governor.metrics().snapshot().poolReuses(), "wave " + wave);
          winner.close();
        }

        // The winner generation's publication path: retain outside the batch, return published,
        // so the slot is discarded while the consumer lease stays readable.
        PooledBatch published = pool.acquire();
        assertEquals(shellDataAddress, published.chunk().vector(0).dataSnapshot().address());
        DataChunk discardedShell = published.chunk();
        published.chunk().vector(0).setLong(1, 8L);
        MemoryScope consumerScope = scope.createChild("consumer", ScopeRole.WORKER);
        MemoryOwner valueOwner = published.chunk().vector(0).valueBufferForPublication().owner();
        BufferLease retained = valueOwner.lease(consumerScope);
        published.markPublished();
        published.close();

        // Every stale view fails deterministically: the returned handles, the discarded slot, and
        // the closed shell all reject access.
        assertThrows(IllegalStateException.class, first::chunk);
        assertThrows(IllegalStateException.class, first::markPublished);
        assertThrows(IllegalStateException.class, first::close);
        assertThrows(IllegalStateException.class, () -> pool.reacquire(first));
        assertThrows(IllegalStateException.class, () -> pool.reacquire(published));
        assertThrows(IllegalStateException.class, () -> discardedShell.vector(0).getLong(0));

        // The pool rebuilds a fresh slot instead of reusing anything, with a restarted generation
        // sequence, and the retained lease still carries the published bytes.
        PooledBatch rebuilt = pool.acquire();
        assertNotSame(discardedShell, rebuilt.chunk());
        assertEquals(2L, rebuilt.generation());
        rebuilt.close();
        pool.close();
        MemorySegment data = retained.segment();
        assertEquals(8L, data.get(NativeLayouts.LE_LONG, 8L));
        retained.close();
        consumerScope.close();
        ExecutionEnd.release(governor);

        MemoryMetrics.Snapshot snapshot = governor.metrics().snapshot();
        assertEquals(2, snapshot.poolAllocations());
        assertEquals(3, snapshot.poolReuses());
        assertEquals(1, snapshot.poolDiscards());
        assertEquals(snapshot.ownersAllocated(), snapshot.ownersReleased());
        assertEquals(0, snapshot.ownersOutstanding());
        assertEquals(snapshot.leasesRetained(), snapshot.leasesReleased());
        assertEquals(0, snapshot.leasesOutstanding());
        assertEquals(0L, snapshot.currentBytes());
        assertEquals(baseline, allocator.getAllocatedMemory());
      }
    }
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  @Timeout(120)
  void retainRacingPublishedReturnAndOwnerCloseKeepsAuthorityAndReconcilesMetrics(
      SegmentLifetimeMode mode) throws Exception {
    int rounds = 15;
    int successfulRetains = 0;
    for (int round = 0; round < rounds; round++) {
      try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
        long baseline = allocator.getAllocatedMemory();
        MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), mode);
        try (MemoryScope scope = MemoryScope.create("race-c-" + round, ScopeRole.WORKER)) {
          DataChunkPool pool = DataChunkPool.create("chunks", 1, CAPACITY, governor, scope);
          pool.defineShape(List.of(NUMBERS));
          PooledBatch batch = pool.acquire();
          DataChunk chunk = batch.chunk();
          for (int i = 0; i < CAPACITY; i++) {
            chunk.vector(0).setLong(i, 2000L + i);
          }
          MemoryOwner valueOwner = chunk.vector(0).valueBufferForPublication().owner();
          // The slot's vectors hold internal leases of their own regions; the race only accounts
          // for the leases the retainers create on top of that baseline.
          long leasesBefore = governor.metrics().snapshot().leasesRetained();

          int retainers = 4;
          List<MemoryScope> retainerScopes = new ArrayList<>(retainers);
          for (int i = 0; i < retainers; i++) {
            retainerScopes.add(scope.createChild("retainer-" + i, ScopeRole.WORKER));
          }
          ExecutorService executor = Executors.newFixedThreadPool(retainers + 1);
          RaceBarrier barrier = new RaceBarrier(retainers + 1);
          List<BufferLease> leases = new ArrayList<>(retainers);
          try {
            List<Future<BufferLease>> retainOutcomes = new ArrayList<>(retainers);
            for (int i = 0; i < retainers; i++) {
              MemoryScope retainerScope = retainerScopes.get(i);
              retainOutcomes.add(
                  executor.submit(
                      () -> {
                        barrier.arriveAndAwaitRelease();
                        try {
                          BufferLease lease = valueOwner.lease(retainerScope);
                          // The lease is the authority: read the producer's writes while the
                          // publisher's return may be discarding the slot underneath.
                          assertAllValuesReadable(lease, 2000L);
                          return lease;
                        } catch (IllegalStateException closed) {
                          assertTrue(
                              valueOwner.isClosed(),
                              "a rejected retain must have seen the closed owner");
                          return null;
                        }
                      }));
            }
            Future<?> publisher =
                executor.submit(
                    () -> {
                      barrier.arriveAndAwaitRelease();
                      // Program-ordered publication on the borrower thread: mark first, then
                      // return. The return discards the slot and closes its owners while the
                      // retainers race their retains.
                      batch.markPublished();
                      batch.close();
                      return null;
                    });

            assertTrue(barrier.awaitArrivals(), "round " + round + " racers must arrive");
            barrier.release();
            publisher.get(JOIN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            for (Future<BufferLease> outcome : retainOutcomes) {
              BufferLease lease = outcome.get(JOIN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
              if (lease != null) {
                leases.add(lease);
              }
            }
          } finally {
            executor.shutdown();
            assertTrue(
                executor.awaitTermination(JOIN_TIMEOUT_SECONDS, TimeUnit.SECONDS),
                "round " + round + " workers must finish");
          }
          successfulRetains += leases.size();

          MemoryMetrics.Snapshot snapshot = governor.metrics().snapshot();
          assertEquals(1, snapshot.poolAllocations(), "round " + round);
          assertEquals(0, snapshot.poolReuses(), "round " + round);
          assertEquals(1, snapshot.poolDiscards(), "round " + round);
          assertEquals(leasesBefore + leases.size(), snapshot.leasesRetained(), "round " + round);

          // Every surviving lease still carries the producer's bytes after the joins.
          for (BufferLease lease : leases) {
            assertAllValuesReadable(lease, 2000L);
            lease.close();
          }
          for (MemoryScope retainerScope : retainerScopes) {
            retainerScope.close();
          }
          ExecutionEnd.release(governor);
          assertEquals(0L, governor.metrics().snapshot().currentBytes(), "round " + round);
          assertEquals(baseline, allocator.getAllocatedMemory(), "round " + round);

          pool.close();
          ExecutionEnd.release(governor);
          MemoryMetrics.Snapshot closed = governor.metrics().snapshot();
          assertEquals(closed.ownersAllocated(), closed.ownersReleased(), "round " + round);
          assertEquals(0, closed.ownersOutstanding(), "round " + round);
          assertEquals(closed.leasesRetained(), closed.leasesReleased(), "round " + round);
          assertEquals(0, closed.leasesOutstanding(), "round " + round);
          assertEquals(0L, closed.currentBytes(), "round " + round);
          assertEquals(baseline, allocator.getAllocatedMemory(), "round " + round);
        }
      }
    }
    assertTrue(successfulRetains >= 1, "the retain race must have been exercised");
  }

  private static void assertAllValuesReadable(BufferLease lease, long base) {
    MemorySegment data = lease.segment();
    for (int i = 0; i < CAPACITY; i++) {
      assertEquals(base + i, data.get(NativeLayouts.LE_LONG, i * 8L), "row " + i);
    }
  }

  private static long deadlineNanos() {
    return System.nanoTime() + TimeUnit.SECONDS.toNanos(JOIN_TIMEOUT_SECONDS);
  }

  /**
   * A busy race barrier: every party arrives, then one release lets all of them proceed together.
   * The spin carries a finite deadline so a stalled party fails the test instead of hanging it.
   */
  private static final class RaceBarrier {

    private final CountDownLatch arrivals;
    private final AtomicBoolean released = new AtomicBoolean();
    private final long deadline =
        System.nanoTime() + TimeUnit.SECONDS.toNanos(JOIN_TIMEOUT_SECONDS);

    RaceBarrier(int parties) {
      arrivals = new CountDownLatch(parties);
    }

    void arriveAndAwaitRelease() {
      arrivals.countDown();
      while (!released.get()) {
        if (System.nanoTime() >= deadline) {
          throw new AssertionError("race barrier was not released in time");
        }
        Thread.onSpinWait();
      }
    }

    boolean awaitArrivals() throws InterruptedException {
      return arrivals.await(JOIN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    void release() {
      released.set(true);
    }
  }
}
