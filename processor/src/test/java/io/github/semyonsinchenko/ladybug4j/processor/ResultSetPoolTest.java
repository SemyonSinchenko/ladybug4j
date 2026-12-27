package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.memory.SegmentLifetimeMode;
import io.github.semyonsinchenko.ladybug4j.common.memory.accounting.MemoryLeakException;
import io.github.semyonsinchenko.ladybug4j.common.testing.ExecutionEnd;
import io.github.semyonsinchenko.ladybug4j.common.vector.ArrowVectorView;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.processor.result.PooledResult;
import java.util.List;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * The bounded result-slot pool: shell-paired generations on the common chunk-pool protocol,
 * alternating result shapes over bounded shells, published-slot discard, and leak diagnostics.
 */
class ResultSetPoolTest {

  private static final VectorLayout NUMBERS = VectorLayout.fixedWidth(8, true);
  private static final VectorLayout NAMES = VectorLayout.utf8(true);

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void slotsPairAResultShellWithOneChunkSlotAcrossGenerations(SegmentLifetimeMode mode) {
    try (MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), mode);
      ResultSetPool pool = ResultSetPool.create("results", 1, 16, governor, scope);
      pool.defineShape(List.of(NUMBERS, NAMES));
      PooledResult first = pool.acquire();
      ResultSet shell = first.resultSet();
      long chunkDataAddress = shell.chunks().get(0).vector(0).dataSnapshot().address();
      assertEquals(2L, first.generation());
      shell.setMultiplicity(5L);
      first.close();

      PooledResult second = pool.acquire();
      assertSame(shell, second.resultSet(), "the result shell must be reused");
      // The chunk shell is per-borrow; the paired slot's storage keeps its address.
      assertEquals(
          chunkDataAddress,
          second.resultSet().chunks().get(0).vector(0).dataSnapshot().address(),
          "the chunk slot must stay paired");
      assertEquals(4L, second.generation());
      assertEquals(1L, second.resultSet().multiplicity(), "multiplicity resets at reacquire");
      assertEquals(16, second.resultSet().chunks().get(0).rowCount());
      second.close();
      pool.close();
    }
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void shapeFixesAndMismatchesAreRejected(SegmentLifetimeMode mode) {
    try (MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), mode);
      ResultSetPool pool = ResultSetPool.create("results", 2, 8, governor, scope);
      assertThrows(IllegalStateException.class, pool::acquire);
      assertThrows(IllegalArgumentException.class, () -> pool.defineShape(null));
      pool.defineShape(List.of(NUMBERS));
      assertThrows(
          IllegalStateException.class,
          () -> pool.defineShape(List.of(NAMES)),
          "the fixed shape never changes");
      PooledResult result = pool.acquire();
      assertEquals(NUMBERS, result.resultSet().chunks().get(0).vector(0).layout());
      result.close();
      assertThrows(
          IllegalStateException.class,
          () -> pool.acquire(List.of(NAMES, NUMBERS)),
          "the layout order is part of the fixed shape");
      pool.close();
    }
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void doubleReturnAndStaleAccessFail(SegmentLifetimeMode mode) {
    try (MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), mode);
      ResultSetPool pool = ResultSetPool.create("results", 1, 8, governor, scope);
      pool.defineShape(List.of(NUMBERS));
      PooledResult result = pool.acquire();
      result.close();
      assertThrows(IllegalStateException.class, result::resultSet);
      assertThrows(IllegalStateException.class, result::markPublished);
      assertThrows(IllegalStateException.class, result::close, "double return");
      pool.close();
    }
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void publishedResultsDiscardBothSlotsAndConsumerLeasesOutliveThem(SegmentLifetimeMode mode) {
    assumeFalse(ExecutionEnd.regionMode(mode), "region members cannot be published");
    try (MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), mode);
      ResultSetPool pool = ResultSetPool.create("results", 1, 8, governor, scope);
      pool.defineShape(List.of(NUMBERS));
      PooledResult result = pool.acquire();
      DataChunk chunk = result.resultSet().chunks().get(0);
      chunk.vector(0).setLong(0, 99L);
      chunk.vector(0).setBaseAndCount(0, 8);
      // The sanctioned publication boundary retains the vector's Arrow buffers outside the batch.
      ArrowVectorView published = ArrowVectorView.retain(chunk.vector(0), governor.metrics());
      result.markPublished();
      result.close();

      MemoryMetrics.Snapshot snapshot = governor.metrics().snapshot();
      assertEquals(0, snapshot.poolReuses(), "the only acquisition built a fresh slot");
      // Both layers record the discard: the result slot and its chunk slot.
      assertEquals(2, snapshot.poolDiscards());

      PooledResult next = pool.acquire();
      assertNotSame(chunk, next.resultSet().chunks().get(0));
      next.close();
      pool.close();

      // The published view outlived the pool and its discarded slot.
      assertEquals(8L, published.valueCount());
      published.close();
      ExecutionEnd.release(governor);
      assertEquals(0L, governor.metrics().snapshot().currentBytes());
    }
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void poolCloseReportsActiveResultsAsLeaksAndReturnsBytesToBaseline(SegmentLifetimeMode mode) {
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), mode);
    MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER);
    ResultSetPool pool = ResultSetPool.create("results", 1, 8, governor, scope);
    pool.defineShape(List.of(NUMBERS));
    PooledResult held = pool.acquire();
    long heldGeneration = held.generation();

    MemoryLeakException leak = assertThrows(MemoryLeakException.class, pool::close);
    assertEquals("results", leak.scopeName());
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
  void chunkPoolCeilingDiscardRetiresTheResultShellAtNextAcquire(SegmentLifetimeMode mode) {
    try (MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      // Default ceiling: 4 * capacity(4) * row bytes(1) = 16 data bytes for one UTF-8 column.
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), mode);
      ResultSetPool pool = ResultSetPool.create("results", 1, 4, governor, scope);
      pool.defineShape(List.of(VectorLayout.utf8(true)));
      PooledResult normal = pool.acquire();
      ResultSet shell = normal.resultSet();
      normal.resultSet().chunks().get(0).vector(0).appendUtf8(0, "ok".getBytes());
      normal.close();

      PooledResult oversized = pool.acquire();
      assertSame(shell, oversized.resultSet());
      oversized.resultSet().chunks().get(0).vector(0).appendUtf8(0, "y".repeat(50).getBytes());
      oversized.close();

      // The chunk pool discarded the oversized slot at return; the stale shell retires when the
      // pool next acquires, and a fresh pair is built.
      PooledResult fresh = pool.acquire();
      assertNotSame(shell, fresh.resultSet());
      assertEquals(4, fresh.resultSet().chunks().get(0).capacity());
      fresh.close();
      pool.close();
      ExecutionEnd.release(governor);
      assertEquals(0L, governor.metrics().snapshot().currentBytes());
    }
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  void slotBoundIsEnforcedWithoutBlocking(SegmentLifetimeMode mode) {
    try (MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), mode);
      ResultSetPool pool = ResultSetPool.create("results", 1, 8, governor, scope);
      pool.defineShape(List.of(NUMBERS));
      PooledResult held = pool.acquire();
      assertThrows(IllegalStateException.class, pool::acquire);
      assertEquals(8, held.resultSet().chunks().get(0).rowCount());
      assertEquals(0L, governor.metrics().snapshot().poolReuses());
      held.close();
      pool.close();
    }
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  @Timeout(60)
  void alternatingResultShapesReuseTheBoundedShells(SegmentLifetimeMode mode) {
    try (MemoryScope scope = MemoryScope.create("test", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), mode);
      ResultSetPool pool = ResultSetPool.create("results", 1, 16, governor, scope);
      pool.defineShape(List.of(NUMBERS, NAMES));
      PooledResult warmup = pool.acquire();
      ResultSet shell = warmup.resultSet();
      long chunkDataAddress = shell.chunks().get(0).vector(0).dataSnapshot().address();
      // Grow the UTF-8 data region once and warm the flat single-value scratch so the measured
      // loop is steady state.
      warmup.resultSet().chunks().get(0).vector(1).appendUtf8(0, "r".getBytes());
      warmup.resultSet().chunks().get(0).setFlatSingleValue(0);
      warmup.close();

      long stableBytes = -1;
      for (int round = 0; round < 24; round++) {
        PooledResult result = pool.acquire();
        // The chunk shell is per-borrow; every round reaches the slot through its current shell.
        DataChunk chunk = result.resultSet().chunks().get(0);
        // Steady state at the batch boundary: the previous batch's selection metadata was
        // released by the deferred reset, so the live native bytes never grow with the rounds.
        long currentBytes = governor.metrics().snapshot().currentBytes();
        if (stableBytes < 0) {
          stableBytes = currentBytes;
        } else {
          assertEquals(stableBytes, currentBytes, "round " + round);
        }
        assertSame(shell, result.resultSet(), "round " + round);
        assertEquals(chunkDataAddress, chunk.vector(0).dataSnapshot().address(), "round " + round);
        ResultSet resultSet = result.resultSet();
        switch (round % 4) {
          case 0 -> {
            // The fresh ALL domain over the full capacity, with multiplicity three.
            chunk.setCount(16);
            resultSet.setMultiplicity(3L);
            chunk.vector(0).setLong(0, round);
            chunk.vector(1).appendUtf8(0, "r".getBytes());
            assertEquals(48L, resultSet.tupleCount());
          }
          case 1 -> {
            // Flat single-value domain: one selected position.
            chunk.setFlatSingleValue(7);
            chunk.setCount(1);
            assertEquals(1L, resultSet.tupleCount());
          }
          case 2 -> {
            // A three-position BITMASK domain converted from an INDEXED source. Caller-installed
            // selections stay the caller's responsibility; the next reset drops them unclosed.
            SelectionVector source =
                SelectionVector.indexed(new int[] {1, 5, 9}, 16, governor, scope);
            SelectionVector scratch = SelectionVector.uninitialized(16, governor, scope);
            source.convertTo(SelectionForm.BITMASK, scratch, governor.metrics());
            chunk.setSelection(scratch);
            chunk.setCount(3);
            source.close();
            assertEquals(3L, resultSet.tupleCount());
            scratch.close();
          }
          default -> {
            // An empty selection: zero tuples regardless of multiplicity.
            SelectionVector empty = SelectionVector.indexed(new int[0], 16, governor, scope);
            chunk.setSelection(empty);
            resultSet.setMultiplicity(9L);
            assertEquals(0L, resultSet.tupleCount());
            empty.close();
          }
        }
        result.close();
      }
      MemoryMetrics.Snapshot snapshot = governor.metrics().snapshot();
      // One fresh pair (result slot plus its chunk slot, both recorded); every later acquisition
      // reused the shells at both layers.
      assertEquals(2, snapshot.poolAllocations());
      assertEquals(48, snapshot.poolReuses());
      assertEquals(0, snapshot.poolDiscards());
      pool.close();
      ExecutionEnd.release(governor);
      assertEquals(0L, governor.metrics().snapshot().currentBytes());
    }
  }
}
