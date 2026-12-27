package io.github.semyonsinchenko.ladybug4j.common.vector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.memory.BufferLease;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.memory.SegmentLifetimeMode;
import io.github.semyonsinchenko.ladybug4j.common.memory.accounting.MemoryLeakException;
import io.github.semyonsinchenko.ladybug4j.common.testing.ExecutionEnd;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * The bounded chunk-slot pool: generation guards, deterministic return, published-slot discard,
 * retention-ceiling discards, governor admission, and leak diagnostics on close under bounded
 * waits.
 */
class DataChunkPoolTest {

  private static final VectorLayout NUMBERS = VectorLayout.fixedWidth(8, true);
  private static final VectorLayout NAMES = VectorLayout.utf8(true);

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void shapeFixesOnFirstAcquireAndRejectsMismatches(SegmentLifetimeMode mode) {
    try (MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), mode);
      DataChunkPool pool = DataChunkPool.create("chunks", 2, 8, governor, scope);
      assertThrows(
          IllegalStateException.class,
          pool::acquire,
          "acquire without a fixed shape must fail deterministically");
      pool.defineShape(List.of(NUMBERS, NAMES));

      PooledBatch batch = pool.acquire();
      assertEquals(8, batch.chunk().capacity());
      assertEquals(2, batch.chunk().filledSlots());
      assertEquals(NUMBERS, batch.chunk().vector(0).layout());
      assertEquals(NAMES, batch.chunk().vector(1).layout());
      batch.close();

      assertThrows(IllegalStateException.class, () -> pool.acquire(List.of(NUMBERS)));
      assertThrows(IllegalStateException.class, () -> pool.defineShape(List.of(NUMBERS)));
      assertThrows(
          IllegalArgumentException.class,
          () -> pool.acquire(java.util.Arrays.asList((VectorLayout) null)));
      assertThrows(
          io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException.class,
          () -> pool.acquire(List.of(VectorLayout.unsupported("list"))));
      batch = pool.acquire();
      assertSame(NUMBERS, batch.chunk().vector(0).layout());
      batch.close();
      pool.close();
    }
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void reuseKeepsTheShellAndDefersTheResetToTheNextAcquire(SegmentLifetimeMode mode) {
    try (MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), mode);
      DataChunkPool pool = DataChunkPool.create("chunks", 1, 8, governor, scope);

      PooledBatch first = pool.acquire(List.of(NUMBERS, NAMES));
      long numbersAddress = first.chunk().vector(0).dataSnapshot().address();
      assertEquals(2L, first.generation());
      first.chunk().vector(0).setLong(3, 42L);
      first.chunk().vector(0).setNull(3);
      first.chunk().vector(1).appendUtf8(1, "stale".getBytes());
      first.chunk().state().setFlatSingleValue(2);
      first.chunk().state().setCount(3);
      DataChunk firstShell = first.chunk();
      first.close();

      PooledBatch second = pool.acquire();
      // The chunk and vector shells are per-borrow; the underlying buffers are the reused storage.
      assertNotSame(firstShell, second.chunk());
      assertEquals(numbersAddress, second.chunk().vector(0).dataSnapshot().address());
      assertEquals(4L, second.generation());
      // The deferred reset happened at this acquire: full-capacity ALL output state, no stale
      // values, nulls, offsets, or flatness.
      assertEquals(8, second.chunk().rowCount());
      assertEquals(DataChunkState.DomainState.UNFLAT, second.chunk().state().domainState());
      assertEquals(SelectionForm.ALL, second.chunk().state().selection().form());
      for (int i = 0; i < 8; i++) {
        assertFalse(second.chunk().vector(0).isNull(i));
      }
      second.chunk().vector(1).appendUtf8(0, "X".getBytes());
      assertEquals(1, second.chunk().vector(1).utf8Length(0));
      second.close();
      pool.close();
    }
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void staleGenerationAccessAndDoubleReturnFail(SegmentLifetimeMode mode) {
    try (MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), mode);
      DataChunkPool pool = DataChunkPool.create("chunks", 2, 8, governor, scope);
      PooledBatch stale = pool.acquire(List.of(NUMBERS));
      long staleDataAddress = stale.chunk().vector(0).dataSnapshot().address();
      PooledBatch live = pool.acquire(List.of(NUMBERS));

      assertThrows(
          IllegalStateException.class,
          () -> pool.reacquire(live),
          "reacquire requires a returned batch");
      stale.close();

      assertThrows(IllegalStateException.class, stale::chunk, "chunk() after return must fail");
      assertThrows(
          IllegalStateException.class, stale::markPublished, "a returned batch cannot publish");
      assertThrows(IllegalStateException.class, stale::close, "a double return must be rejected");

      // Reacquiring the slot of the returned batch is the API's purpose; a second attempt while
      // the slot is acquired again fails deterministically.
      PooledBatch again = pool.reacquire(stale);
      assertEquals(staleDataAddress, again.chunk().vector(0).dataSnapshot().address());
      assertEquals(stale.generation() + 2, again.generation());
      assertThrows(
          IllegalStateException.class,
          () -> pool.reacquire(stale),
          "the slot is not idle while the reacquired batch is live");
      again.close();
      live.close();
      pool.close();
    }
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void staleReferencesFromAnEarlierGenerationFailAfterReacquire(SegmentLifetimeMode mode) {
    try (MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), mode);
      DataChunkPool pool = DataChunkPool.create("chunks", 1, 8, governor, scope);
      PooledBatch first = pool.acquire(List.of(NUMBERS));
      ValueVector savedVector = first.chunk().vector(0);
      DataChunk savedChunk = first.chunk();
      savedVector.setLong(0, 111L);
      first.close();

      PooledBatch second = pool.acquire(List.of(NUMBERS));
      second.chunk().vector(0).setLong(3, 555L);
      // References saved from the returned borrow hold the earlier shells and must fail every
      // accessor instead of silently touching the reacquired live generation. (The shared
      // DataChunkState is one object per slot and is covered by the returned-window guard; see
      // PoolGuard for the boundary.)
      assertThrows(IllegalStateException.class, () -> savedVector.setLong(3, 1234L));
      assertThrows(IllegalStateException.class, () -> savedVector.getLong(3));
      assertThrows(IllegalStateException.class, () -> savedChunk.setVector(0, null));
      assertEquals(555L, second.chunk().vector(0).getLong(3), "the live batch is untouched");
      second.close();
      pool.close();
    }
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void reacquireReturnsTheSameSlotAndRejectsDiscardedSlots(SegmentLifetimeMode mode) {
    try (MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), mode);
      DataChunkPool pool = DataChunkPool.create("chunks", 1, 8, governor, scope);
      PooledBatch first = pool.acquire(List.of(NUMBERS));
      long shellDataAddress = first.chunk().vector(0).dataSnapshot().address();
      first.close();

      PooledBatch second = pool.reacquire(first);
      assertEquals(shellDataAddress, second.chunk().vector(0).dataSnapshot().address());
      assertEquals(first.generation() + 2, second.generation());
      second.markPublished();
      DataChunk secondShell = second.chunk();
      second.close();

      assertThrows(
          IllegalStateException.class,
          () -> pool.reacquire(second),
          "a discarded slot cannot be reacquired");
      // The pool builds a fresh slot instead.
      PooledBatch third = pool.acquire();
      assertNotSame(secondShell, third.chunk());
      assertEquals(2L, third.generation(), "a fresh slot restarts its generation sequence");
      third.close();
      pool.close();
    }
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void publishedBatchDiscardsTheSlotAndConsumerLeaseOutlivesIt(SegmentLifetimeMode mode) {
    try (MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), mode);
      DataChunkPool pool = DataChunkPool.create("chunks", 1, 8, governor, scope);
      PooledBatch batch = pool.acquire(List.of(NUMBERS));
      batch.chunk().vector(0).setLong(0, 4242L);
      ValueVector vector = batch.chunk().vector(0);

      // The borrower retains a view into a consumer scope before returning the batch.
      MemoryScope consumer = scope.createChild("consumer", ScopeRole.WORKER);
      BufferLease published = vector.valueBufferForPublication().owner().lease(consumer);
      batch.markPublished();
      assertEquals(4242L, batch.chunk().vector(0).getLong(0));
      batch.close();

      MemoryMetrics.Snapshot afterDiscard = governor.metrics().snapshot();
      assertEquals(1, afterDiscard.poolDiscards());
      assertEquals(1, afterDiscard.poolAllocations());
      assertEquals(0, afterDiscard.poolReuses());

      // The slot was discarded, so the next acquisition builds a fresh one and the published
      // lease still observes the written bytes: no reset ever raced the consumer.
      PooledBatch next = pool.acquire();
      assertNotSame(vector, next.chunk().vector(0));
      assertEquals(4242L, published.slice(0, 8).get(NativeLayouts.LE_LONG, 0));
      next.close();

      published.close();
      consumer.close();
      pool.close();
      ExecutionEnd.release(governor);
      assertEquals(0L, governor.metrics().snapshot().currentBytes());
    }
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void poolCloseReportsActiveSlotsAsLeaksAndIsIdempotent(SegmentLifetimeMode mode) {
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), mode);
    MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER);
    DataChunkPool pool = DataChunkPool.create("chunks", 2, 8, governor, scope);
    PooledBatch held = pool.acquire(List.of(NUMBERS));
    long heldGeneration = held.generation();

    MemoryLeakException leak =
        assertThrows(MemoryLeakException.class, pool::close, "close must report the active slot");
    assertEquals("chunks", leak.scopeName());
    assertEquals(List.of(heldGeneration), leak.allocationIds());
    pool.close();
    assertThrows(IllegalStateException.class, pool::acquire);
    held.close();

    scope.close();
    ExecutionEnd.release(governor);
    assertEquals(0L, governor.metrics().snapshot().currentBytes());
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void poolCloseFromAnotherWorkerIsBoundedAndStillReportsTheLeak(SegmentLifetimeMode mode)
      throws Exception {
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), mode);
    MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER);
    DataChunkPool pool = DataChunkPool.create("chunks", 1, 8, governor, scope);
    PooledBatch held = pool.acquire(List.of(NUMBERS));

    ExecutorService closer = Executors.newSingleThreadExecutor();
    var failed =
        closer.submit(
            (java.util.concurrent.Callable<MemoryLeakException>)
                () -> {
                  try {
                    pool.close();
                    return null;
                  } catch (MemoryLeakException leak) {
                    return leak;
                  }
                });
    MemoryLeakException leak = failed.get(10, TimeUnit.SECONDS);
    closer.shutdown();
    assertTrue(closer.awaitTermination(10, TimeUnit.SECONDS), "pool close must not hang");
    assertEquals(List.of(held.generation()), leak.allocationIds());
    held.close();
    scope.close();
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void slotBoundAndGovernorDenialLeavePriorSlotsUsable(SegmentLifetimeMode mode) {
    assumeFalse(
        ExecutionEnd.regionMode(mode),
        "measures pool slot bytes released before the execution ends");
    long slotBytes;
    MemoryMetrics metrics = new MemoryMetrics();
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics, mode);
    MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER);
    DataChunkPool probe = DataChunkPool.create("probe", 4, 8, governor, scope);
    PooledBatch probeBatch = probe.acquire(List.of(NUMBERS));
    slotBytes = metrics.snapshot().currentBytes();
    probeBatch.close();
    probe.close();
    assertEquals(0L, metrics.snapshot().currentBytes());

    MemoryGovernor tight = new MemoryGovernor(slotBytes, new MemoryMetrics(), mode);
    DataChunkPool pool = DataChunkPool.create("chunks", 1, 8, tight, scope);
    PooledBatch batch = pool.acquire(List.of(NUMBERS));
    assertEquals(slotBytes, tight.metrics().snapshot().currentBytes());

    // A second concurrent batch can neither reuse an idle slot (none) nor build one (limit).
    assertThrows(IllegalStateException.class, pool::acquire);
    // The denied acquisition changed no byte accounting and the prior slot is fully usable.
    assertEquals(slotBytes, tight.metrics().snapshot().currentBytes());
    assertEquals(1, tight.metrics().snapshot().poolAllocations());
    batch.chunk().vector(0).setLong(0, 7L);
    assertEquals(7L, batch.chunk().vector(0).getLong(0));
    batch.close();

    // Reuse needs no allocation, so the tight pool keeps working after the return.
    PooledBatch reused = pool.acquire();
    assertEquals(slotBytes, tight.metrics().snapshot().currentBytes());
    assertEquals(7L, reused.chunk().vector(0).getLong(0));
    reused.close();
    pool.close();
    assertEquals(0L, tight.metrics().snapshot().currentBytes());
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void oversizedUtf8StorageIsDiscardedOnReturn(SegmentLifetimeMode mode) {
    assumeFalse(
        ExecutionEnd.regionMode(mode),
        "asserts a discard releases bytes before the execution ends");
    try (MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), mode);
      // Default ceiling: 4 * capacity(8) * max row bytes(1) = 32 data bytes for one UTF-8 column.
      DataChunkPool pool = DataChunkPool.create("chunks", 1, 8, governor, scope);
      PooledBatch normal = pool.acquire(List.of(NAMES));
      normal.chunk().vector(0).appendUtf8(0, "small".getBytes());
      long stableBytes = governor.metrics().snapshot().currentBytes();
      normal.close();
      MemoryMetrics.Snapshot afterNormalReturn = governor.metrics().snapshot();
      assertEquals(0, afterNormalReturn.poolDiscards());
      assertEquals(stableBytes, governor.metrics().snapshot().currentBytes());

      PooledBatch oversized = pool.acquire();
      oversized.chunk().vector(0).appendUtf8(0, "x".repeat(100).getBytes());
      assertTrue(governor.metrics().snapshot().currentBytes() > stableBytes);
      oversized.close();

      MemoryMetrics.Snapshot afterOversizedReturn = governor.metrics().snapshot();
      assertEquals(1, afterOversizedReturn.poolDiscards());
      assertEquals(
          0L, afterOversizedReturn.currentBytes(), "the discard releases the whole oversized slot");
      PooledBatch fresh = pool.acquire();
      assertEquals(2, governor.metrics().snapshot().poolAllocations());
      fresh.close();
      pool.close();
      ExecutionEnd.release(governor);
      assertEquals(0L, governor.metrics().snapshot().currentBytes());
    }
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void stableShapeLoopsKeepNativeAndShellAllocationBounded(SegmentLifetimeMode mode) {
    try (MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), mode);
      DataChunkPool pool = DataChunkPool.create("chunks", 1, 16, governor, scope);
      PooledBatch warmup = pool.acquire(List.of(NUMBERS, NAMES));
      long warmupDataAddress = warmup.chunk().vector(0).dataSnapshot().address();
      warmup.chunk().vector(0).setLong(0, 0L);
      warmup.chunk().vector(1).appendUtf8(0, "abc".getBytes());
      long warmupBytes = governor.metrics().snapshot().currentBytes();
      long warmupOwners = governor.metrics().snapshot().ownersAllocated();
      warmup.close();

      for (int round = 0; round < 25; round++) {
        PooledBatch batch = pool.acquire();
        assertEquals(
            warmupDataAddress, batch.chunk().vector(0).dataSnapshot().address(), "round " + round);
        batch.chunk().vector(0).setLong(round % 16, round);
        batch.chunk().vector(1).appendUtf8(0, "abc".getBytes());
        batch.close();
        MemoryMetrics.Snapshot snapshot = governor.metrics().snapshot();
        assertEquals(warmupBytes, snapshot.currentBytes(), "round " + round);
        assertEquals(warmupOwners, snapshot.ownersAllocated(), "round " + round);
        assertEquals(1, snapshot.poolAllocations());
        assertEquals(round + 1, snapshot.poolReuses());
        assertEquals(0, snapshot.poolDiscards());
      }
      pool.close();
      ExecutionEnd.release(governor);
      assertEquals(0L, governor.metrics().snapshot().currentBytes());
    }
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void nonDefaultCapacityAndInternalIdShapesRoundTrip(SegmentLifetimeMode mode) {
    try (MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), mode);
      VectorLayout ids = VectorLayout.internalId();
      DataChunkPool pool = DataChunkPool.create("chunks", 1, 97, governor, scope);
      PooledBatch batch = pool.acquire(List.of(ids, VectorLayout.booleanLayout(true)));
      assertEquals(97, batch.chunk().capacity());
      batch
          .chunk()
          .vector(0)
          .setId(96, new io.github.semyonsinchenko.ladybug4j.common.compat.InternalId(5L, 96L));
      batch.chunk().vector(1).setBoolean(96, true);
      batch.close();

      PooledBatch reused = pool.acquire();
      assertEquals(
          new io.github.semyonsinchenko.ladybug4j.common.compat.InternalId(5L, 96L),
          reused.chunk().vector(0).getId(96));
      reused.chunk().vector(1).setBoolean(96, false);
      assertFalse(reused.chunk().vector(1).getBoolean(96));
      reused.close();
      pool.close();
    }
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void returnedWindowRejectsSavedShellsBeforeAnyReacquire(SegmentLifetimeMode mode) {
    try (MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), mode);
      DataChunkPool pool = DataChunkPool.create("chunks", 1, 8, governor, scope);
      PooledBatch batch = pool.acquire(List.of(NUMBERS));
      DataChunk savedChunk = batch.chunk();
      ValueVector savedVector = savedChunk.vector(0);
      savedVector.setLong(0, 10L);
      batch.close();

      // The returned window: the guard token advanced at return, so saved shells fail every
      // accessor before the slot is handed out again.
      assertThrows(IllegalStateException.class, () -> savedChunk.setCount(3));
      assertThrows(IllegalStateException.class, () -> savedChunk.state().setCount(3));
      assertThrows(IllegalStateException.class, () -> savedVector.getLong(0));
      assertThrows(IllegalStateException.class, () -> savedVector.setLong(1, 11L));

      // After reacquisition the saved references still hold the retired generation. The deferred
      // reset declares the full row domain but does not zero data bytes, so the rewritten value
      // is readable through the live shells; the saved shells still fail every accessor.
      PooledBatch again = pool.reacquire(batch);
      assertThrows(IllegalStateException.class, () -> savedVector.getLong(0));
      assertEquals(10L, again.chunk().vector(0).getLong(0));
      again.close();
      pool.close();
    }
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void undeclaredPublicationDiscardsTheSlotAtReturn(SegmentLifetimeMode mode) {
    try (MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), mode);
      DataChunkPool pool = DataChunkPool.create("chunks", 1, 8, governor, scope);
      PooledBatch batch = pool.acquire(List.of(NUMBERS));
      batch.chunk().vector(0).setLong(0, 99L);
      long publishedAddress = batch.chunk().vector(0).dataSnapshot().address();

      // A consumer lease escapes the batch WITHOUT markPublished: the return path must detect
      // the foreign authority and discard the slot instead of handing out aliased storage.
      MemoryScope consumerScope = scope.createChild("consumer", ScopeRole.WORKER);
      BufferLease consumerLease =
          batch.chunk().vector(0).valueBufferForPublication().owner().lease(consumerScope);
      batch.close();

      PooledBatch next = pool.acquire();
      assertNotEquals(
          publishedAddress,
          next.chunk().vector(0).dataSnapshot().address(),
          "a fresh slot must be built; the aliased slot was discarded");
      assertEquals(2L, next.generation(), "the rebuilt slot restarts its generation sequence");
      next.close();

      // The consumer still reads the published bytes through its own lease.
      assertEquals(99L, consumerLease.segment().get(NativeLayouts.LE_LONG, 0L));
      consumerLease.close();
      consumerScope.close();
      pool.close();
      ExecutionEnd.release(governor);
      assertEquals(0L, governor.metrics().snapshot().currentBytes());
    }
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void createValidatesItsArguments(SegmentLifetimeMode mode) {
    try (MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), mode);
      assertThrows(
          IllegalArgumentException.class, () -> DataChunkPool.create(" ", 1, 8, governor, scope));
      assertThrows(
          IllegalArgumentException.class, () -> DataChunkPool.create("p", 0, 8, governor, scope));
      assertThrows(
          IllegalArgumentException.class, () -> DataChunkPool.create("p", 1, 0, governor, scope));
      assertThrows(
          IllegalArgumentException.class, () -> DataChunkPool.create("p", 1, 8, governor, null));
      assertThrows(
          IllegalArgumentException.class,
          () -> DataChunkPool.create("p", 1, 8, governor, scope, -1));
      DataChunkPool pool = DataChunkPool.create("p", 1, 8, governor, scope);
      pool.close();
      assertThrows(IllegalStateException.class, pool::acquire);
      pool.close();
    }
  }
}
