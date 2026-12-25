package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.memory.SegmentLifetimeMode;
import io.github.semyonsinchenko.ladybug4j.common.testing.ExecutionEnd;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.PackedChildSlices;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.processor.result.PooledResult;
import java.util.List;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Deterministic result-slot reuse stress: many alternating result shapes (row domains, every
 * selection form, flat and unflat domains, packed slices, multiplicities) over one bounded shell
 * pair. Counters reconcile and native bytes never grow with the batch count.
 */
class ResultSetPoolReuseStressTest {

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  @Timeout(120)
  void alternatingResultShapesReuseBoundedShellsWithReconcilingCounters(SegmentLifetimeMode mode) {
    // Operator result-set pools live under execution governors; the result-stream region mode is
    // for client results only, where reserved bytes grow in chunks with released transients.
    assumeFalse(mode == SegmentLifetimeMode.RESULT_STREAM_REGION, "client results only");
    try (MemoryScope scope = MemoryScope.create("stress", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), mode);
      int capacity = 64;
      ResultSetPool pool = ResultSetPool.create("results", 1, capacity, governor, scope);
      pool.defineShape(
          List.of(
              VectorLayout.fixedWidth(4, true),
              VectorLayout.utf8(true),
              VectorLayout.booleanLayout(false)));

      PooledResult warmup = pool.acquire();
      ResultSet shell = warmup.resultSet();
      long chunkDataAddress = shell.chunks().get(0).vector(0).dataSnapshot().address();
      warmup.resultSet().chunks().get(0).vector(1).appendUtf8(0, "warm".getBytes());
      // The flat single-value scratch allocates once for the slot's lifetime; warming it here
      // makes every measured round share one stable footprint.
      warmup.resultSet().chunks().get(0).setFlatSingleValue(0);
      // Packed-slice buffers are state-owned and retained across batches once grown; warm them to
      // the largest packed shape the rounds publish.
      int[] warmPositions = new int[capacity];
      long[] warmOffsets = new long[capacity + 1];
      for (int i = 0; i < capacity; i++) {
        warmPositions[i] = i;
        warmOffsets[i + 1] = i + 1;
      }
      warmup
          .resultSet()
          .chunks()
          .get(0)
          .setPackedSlices(
              PackedChildSlices.validate(
                  warmPositions, warmOffsets, capacity, capacity, governor, scope));
      warmup.close();

      long stableBytes = -1;
      for (int round = 0; round < 36; round++) {
        PooledResult result = pool.acquire();
        assertSame(shell, result.resultSet(), "round " + round);
        // The chunk shell is per-borrow; the paired slot's storage keeps its address.
        DataChunk chunk = result.resultSet().chunks().get(0);
        assertEquals(chunkDataAddress, chunk.vector(0).dataSnapshot().address(), "round " + round);
        ResultSet resultSet = result.resultSet();
        assertEquals(1L, resultSet.multiplicity(), "round " + round);
        long before = governor.metrics().snapshot().currentBytes();
        if (stableBytes < 0) {
          stableBytes = before;
        } else {
          assertEquals(stableBytes, before, "round " + round);
        }

        switch (round % 6) {
          case 0 -> {
            // Full ALL domain with multiplicity two.
            chunk.setCount(capacity);
            resultSet.setMultiplicity(2L);
            chunk.vector(0).setInt(round, round);
            assertEquals(128L, resultSet.tupleCount());
          }
          case 1 -> {
            // Six-position INDEXED domain installed directly. Caller-installed selections stay
            // the caller's responsibility; the next reset drops the selection without closing it.
            SelectionVector indexed =
                SelectionVector.indexed(
                    new int[] {0, 7, 13, 31, 50, capacity - 1}, capacity, governor, scope);
            chunk.setSelection(indexed);
            chunk.setCount(6);
            chunk.validateForPublication();
            assertEquals(6L, resultSet.tupleCount());
            indexed.close();
          }
          case 2 -> {
            // Flat single-value domain with multiplicity five.
            chunk.setFlatSingleValue(9);
            chunk.setCount(1);
            resultSet.setMultiplicity(5L);
            chunk.validateForPublication();
            assertEquals(DataChunkState.DomainState.FLAT, chunk.state().domainState());
            assertEquals(5L, resultSet.tupleCount());
          }
          case 3 -> {
            // Four-position BITMASK domain converted from an INDEXED source.
            SelectionVector source =
                SelectionVector.indexed(new int[] {3, 21, 40, 62}, capacity, governor, scope);
            SelectionVector scratch = SelectionVector.uninitialized(capacity, governor, scope);
            source.convertTo(SelectionForm.BITMASK, scratch, governor.metrics());
            chunk.setSelection(scratch);
            chunk.setCount(4);
            source.close();
            chunk.validateForPublication();
            assertEquals(4L, resultSet.tupleCount());
            scratch.close();
          }
          case 4 -> {
            // Empty domain: zero tuples regardless of multiplicity.
            SelectionVector empty = SelectionVector.indexed(new int[0], capacity, governor, scope);
            chunk.setSelection(empty);
            chunk.setCount(0);
            resultSet.setMultiplicity(9L);
            chunk.validateForPublication();
            assertEquals(0L, resultSet.tupleCount());
            empty.close();
          }
          default -> {
            // Packed slices over the ALL domain: one ordered child per selected parent.
            chunk.setCount(capacity);
            long[] offsets = new long[capacity + 1];
            for (int i = 0; i <= capacity; i++) {
              offsets[i] = i;
            }
            int[] positions = new int[capacity];
            for (int i = 0; i < capacity; i++) {
              positions[i] = i;
            }
            chunk.setPackedSlices(
                PackedChildSlices.validate(
                    positions, offsets, capacity, capacity, governor, scope));
            for (long parent = 0; parent < 3; parent++) {
              assertEquals(1L, chunk.state().packedSlices().parentChildCount(parent));
              assertEquals(parent, chunk.state().packedSlices().parentChildStart(parent));
            }
            chunk.validateForPublication();
            assertEquals(capacity, chunk.state().packedSlices().childCount());
          }
        }
        result.close();
      }

      // The final reused batch still writes and publishes cleanly.
      PooledResult last = pool.acquire();
      last.resultSet().chunks().get(0).setCount(capacity);
      last.resultSet().chunks().get(0).validateForPublication();
      assertEquals(capacity, last.resultSet().tupleCount());
      last.close();

      MemoryMetrics.Snapshot snapshot = governor.metrics().snapshot();
      // One fresh pair (recorded at both layers); every other acquisition reused the shells.
      assertEquals(2, snapshot.poolAllocations());
      assertEquals(74, snapshot.poolReuses());
      assertEquals(0, snapshot.poolDiscards());
      pool.close();
      ExecutionEnd.release(governor);
      assertEquals(0L, governor.metrics().snapshot().currentBytes());
      MemoryMetrics.Snapshot closed = governor.metrics().snapshot();
      assertEquals(closed.leasesRetained(), closed.leasesReleased());
      assertEquals(0, closed.ownersOutstanding());
    }
  }
}
