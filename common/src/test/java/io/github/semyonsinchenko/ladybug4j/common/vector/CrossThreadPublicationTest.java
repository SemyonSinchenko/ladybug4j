package io.github.semyonsinchenko.ladybug4j.common.vector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.TimeUnit;
import org.apache.arrow.memory.RootAllocator;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Publication retain through a {@link java.util.concurrent} queue: the producer retains the buffer
 * into the consumer's scope before closing its own leases, and the queue handoff provides the
 * happens-before edge. The edges are: (1) {@code owner.lease(consumerScope)} creates the lease
 * under the owner lock and registers it in the consumer scope under the scope lock, so the consumer
 * scope is responsible for the retain from that point on; (2) the queue {@code offer}/{@code poll}
 * pair establishes the Java memory-model happens-before edge from the producer's buffer writes to
 * the consumer's reads. Every wait is bounded.
 */
class CrossThreadPublicationTest {

  private static final int ROWS = 4;

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  @Timeout(60)
  void publishedLeaseOutlivesTheProducerScopeAndShowsItsWrites(SegmentLifetimeMode mode)
      throws Exception {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics, mode);
      MemoryScope producerScope = MemoryScope.create("producer", ScopeRole.WORKER);
      MemoryScope consumerScope = MemoryScope.create("consumer", ScopeRole.WORKER);
      DataChunkState state = DataChunkState.create(ROWS, governor, producerScope);
      ValueVector vector =
          ValueVector.allocate(
              VectorLayout.fixedWidth(8, false), ROWS, state, governor, producerScope);
      for (int i = 0; i < ROWS; i++) {
        vector.setLong(i, 100 + i);
      }
      long baseline = allocator.getAllocatedMemory();

      // Retain into the consumer scope BEFORE closing the producer lease, then publish through
      // the queue: the registration and the queue handoff are the happens-before edges.
      MemoryOwner owner = vector.valueBufferForPublication().owner();
      BufferLease consumerLease = owner.lease(consumerScope);
      SynchronousQueue<BufferLease> queue = new SynchronousQueue<>();
      CountDownLatch received = new CountDownLatch(1);
      CountDownLatch producerScopeClosed = new CountDownLatch(1);
      ExecutorService executor = Executors.newFixedThreadPool(1);
      Future<long[]> consumer;
      try {
        consumer =
            executor.submit(
                () -> {
                  BufferLease lease = queue.poll(30, TimeUnit.SECONDS);
                  assertNotNull(lease, "consumer must receive the published lease");
                  received.countDown();
                  assertTrue(
                      producerScopeClosed.await(30, TimeUnit.SECONDS), "producer scope must close");
                  // The read happens after the producer scope closed: the retained lease, not the
                  // producer's own lease, keeps the buffer alive.
                  long[] read = new long[ROWS];
                  MemorySegment data = lease.segment();
                  for (int i = 0; i < ROWS; i++) {
                    read[i] = data.get(NativeLayouts.LE_LONG, i * 8L);
                  }
                  return read;
                });
        assertTrue(
            queue.offer(consumerLease, 30, TimeUnit.SECONDS), "publication must be received");
        assertTrue(received.await(30, TimeUnit.SECONDS), "consumer must take the lease");
        vector.close();
        producerScope.close();
        assertTrue(producerScope.isClosed());
        producerScopeClosed.countDown();
        long[] read = consumer.get(30, TimeUnit.SECONDS);
        for (int i = 0; i < ROWS; i++) {
          assertEquals(100 + i, read[i], "row " + i + " must be visible after publication");
        }
      } finally {
        executor.shutdown();
        assertTrue(executor.awaitTermination(30, TimeUnit.SECONDS), "consumer must finish");
      }

      consumerLease.close();
      consumerScope.close();
      ExecutionEnd.release(governor);
      MemoryMetrics.Snapshot snapshot = metrics.snapshot();
      assertEquals(0, snapshot.ownersOutstanding());
      assertEquals(snapshot.ownersAllocated(), snapshot.ownersReleased());
      assertEquals(snapshot.leasesRetained(), snapshot.leasesReleased());
      assertEquals(0, snapshot.leasesOutstanding());
      assertEquals(0, snapshot.currentBytes());
      assertEquals(baseline, allocator.getAllocatedMemory());
    }
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  @Timeout(60)
  void consumerLeaseCloseReturnsTheBytesToBaselineBeforeTheProducerScopeCloses(
      SegmentLifetimeMode mode) throws Exception {
    try (RootAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics, mode);
      MemoryScope producerScope = MemoryScope.create("producer", ScopeRole.WORKER);
      MemoryScope consumerScope = MemoryScope.create("consumer", ScopeRole.WORKER);
      DataChunkState state = DataChunkState.create(ROWS, governor, producerScope);
      ValueVector vector =
          ValueVector.allocate(
              VectorLayout.fixedWidth(8, false), ROWS, state, governor, producerScope);
      vector.setLong(0, 41);
      long baseline = allocator.getAllocatedMemory();

      BufferLease consumerLease = vector.valueBufferForPublication().owner().lease(consumerScope);
      SynchronousQueue<BufferLease> queue = new SynchronousQueue<>();
      ExecutorService executor = Executors.newFixedThreadPool(1);
      Future<?> consumer;
      try {
        consumer =
            executor.submit(
                () -> {
                  BufferLease lease = queue.poll(30, TimeUnit.SECONDS);
                  assertNotNull(lease, "consumer must receive the published lease");
                  assertEquals(41, lease.segment().get(NativeLayouts.LE_LONG, 0));
                  // The consumer releases first; the producer scope closes afterwards.
                  lease.close();
                  return null;
                });
        assertTrue(
            queue.offer(consumerLease, 30, TimeUnit.SECONDS), "publication must be received");
        consumer.get(30, TimeUnit.SECONDS);
      } finally {
        executor.shutdown();
        assertTrue(executor.awaitTermination(30, TimeUnit.SECONDS), "consumer must finish");
      }

      // The consumer release deferred the physical release until the producer's root reference
      // also dropped; either close order must return every byte.
      vector.close();
      producerScope.close();
      consumerScope.close();
      ExecutionEnd.release(governor);
      MemoryMetrics.Snapshot snapshot = metrics.snapshot();
      assertEquals(snapshot.leasesRetained(), snapshot.leasesReleased());
      assertEquals(0, snapshot.leasesOutstanding());
      assertEquals(0, snapshot.currentBytes());
      assertEquals(baseline, allocator.getAllocatedMemory());
    }
  }
}
