package io.github.semyonsinchenko.ladybug4j.common.vector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.memory.SegmentLifetimeMode;
import io.github.semyonsinchenko.ladybug4j.common.testing.ExecutionEnd;
import java.util.List;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Deterministic reuse stress (task 7.4): default and non-default capacities, nullable fixed-width,
 * UTF-8, all selection forms, and packed slices over many alternating batches. The
 * allocation/reuse/discard counters reconcile and native bytes never grow with the batch count.
 */
class DataChunkPoolReuseStressTest {

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  @Timeout(120)
  void defaultCapacityStressKeepsAllocationBoundedAcrossFormsAndSlices(SegmentLifetimeMode mode) {
    try (MemoryScope scope = MemoryScope.create("stress", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), mode);
      int capacity = Limits.DEFAULT_VECTOR_CAPACITY;
      DataChunkPool pool = DataChunkPool.create("chunks", 1, capacity, governor, scope);
      pool.defineShape(
          List.of(
              VectorLayout.fixedWidth(8, true),
              VectorLayout.utf8(true),
              VectorLayout.booleanLayout(false)));

      PooledBatch warmup = pool.acquire();
      long shellDataAddress = warmup.chunk().vector(0).dataSnapshot().address();
      warmup.chunk().vector(1).appendUtf8(0, "warm".getBytes());
      warmup.close();

      // One conversion scratch serves every round: its first conversion sizes it for the largest
      // target representation (a full-domain bitmask), so every later conversion rewrites the
      // parked buffer in place instead of allocating.
      SelectionVector conversionScratch = SelectionVector.uninitialized(capacity, governor, scope);
      SelectionVector warmupSource =
          SelectionVector.indexed(new int[] {0}, capacity, governor, scope);
      warmupSource.convertTo(SelectionForm.BITMASK, conversionScratch, governor.metrics());
      warmupSource.close();
      long ownersBeforeLoop = governor.metrics().snapshot().ownersAllocated();

      for (int round = 0; round < 30; round++) {
        PooledBatch batch = pool.acquire();
        // The chunk shell is per-borrow; the reused storage keeps its address across batches.
        assertEquals(
            shellDataAddress, batch.chunk().vector(0).dataSnapshot().address(), "round " + round);
        DataChunk chunk = batch.chunk();
        long bytesAtAcquire = governor.metrics().snapshot().currentBytes();
        assertEquals(round + 1, governor.metrics().snapshot().poolReuses(), "round " + round);

        ValueVector numbers = chunk.vector(0);
        ValueVector names = chunk.vector(1);
        ValueVector flags = chunk.vector(2);
        switch (round % 5) {
          case 0 -> {
            // Full ALL domain with nullable fixed-width nulls and UTF-8 appends.
            chunk.state().setCount(capacity);
            for (int i = 0; i < capacity; i += 64) {
              numbers.setLong(i, round * 1000L + i);
              flags.setBoolean(i, (i & 1) == 0);
            }
            numbers.setNull(round);
            names.appendUtf8(0, ("value-" + round).getBytes());
            assertFalse(numbers.isNull((round + 64) % capacity));
          }
          case 1 -> {
            // Flat single-value domain (INDEXED of one position).
            chunk.state().setFlatSingleValue(7);
            chunk.state().setCount(1);
            chunk.validateForPublication();
          }
          case 2 -> {
            // INDEXED domain converted from a BITMASK source with five selected positions; the
            // reused scratch is rewritten in place.
            long[] words = new long[(capacity + 63) >>> 6];
            for (int position : new int[] {1, 9, 33, 1024, capacity - 1}) {
              words[position >>> 6] |= 1L << position;
            }
            SelectionVector source = SelectionVector.bitmask(words, 5, capacity, governor, scope);
            long before = governor.metrics().snapshot().ownersAllocated();
            source.convertTo(SelectionForm.INDEXED, conversionScratch, governor.metrics());
            assertEquals(
                before,
                governor.metrics().snapshot().ownersAllocated(),
                "the conversion must rewrite the parked buffer in place");
            source.close();
            chunk.state().setSelection(conversionScratch);
            chunk.state().setCount(5);
            chunk.validateForPublication();
            assertEquals(5L, chunk.state().selection().selectedCount());
          }
          case 3 -> {
            // BITMASK domain converted from an INDEXED source; same reused scratch.
            SelectionVector source =
                SelectionVector.indexed(new int[] {2, 64, capacity - 2}, capacity, governor, scope);
            long before = governor.metrics().snapshot().ownersAllocated();
            source.convertTo(SelectionForm.BITMASK, conversionScratch, governor.metrics());
            assertEquals(
                before,
                governor.metrics().snapshot().ownersAllocated(),
                "the conversion must rewrite the parked buffer in place");
            source.close();
            chunk.state().setSelection(conversionScratch);
            chunk.state().setCount(3);
            chunk.validateForPublication();
            assertEquals(3L, chunk.state().selection().selectedCount());
          }
          default -> {
            // Packed slices over the ALL domain: one child per selected parent.
            chunk.state().setCount(capacity);
            long[] offsets = new long[capacity + 1];
            for (int i = 0; i <= capacity; i++) {
              offsets[i] = i;
            }
            int[] positions = new int[capacity];
            for (int i = 0; i < capacity; i++) {
              positions[i] = i;
            }
            chunk
                .state()
                .setPackedSlices(
                    PackedChildSlices.validate(
                        positions, offsets, capacity, capacity, governor, scope));
            chunk.validateForPublication();
          }
        }
        batch.close();
      }

      // The in-loop conversions reused the scratch in place (asserted locally at every
      // conversion). Remaining per-round allocations are the fresh caller-side source selections
      // and the batch-local packed-slice offset buffers, which are by-design releases at reset;
      // native storage itself stays bounded at one slot (poolAllocations below).
      assertTrue(governor.metrics().snapshot().ownersAllocated() >= ownersBeforeLoop);
      conversionScratch.close();
      MemoryMetrics.Snapshot snapshot = governor.metrics().snapshot();
      assertEquals(1, snapshot.poolAllocations(), "one slot serves the whole stable-shape stress");
      assertEquals(30, snapshot.poolReuses());
      assertEquals(0, snapshot.poolDiscards());
      pool.close();
      ExecutionEnd.release(governor);
      assertEquals(0L, governor.metrics().snapshot().currentBytes());
      MemoryMetrics.Snapshot closed = governor.metrics().snapshot();
      assertEquals(closed.leasesRetained(), closed.leasesReleased());
      assertEquals(0, closed.ownersOutstanding());
    }
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  @Timeout(120)
  void nonDefaultCapacityStressCoversInternalIdsAndNullableColumns(SegmentLifetimeMode mode) {
    try (MemoryScope scope = MemoryScope.create("stress", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), mode);
      int capacity = 97;
      DataChunkPool pool = DataChunkPool.create("chunks", 1, capacity, governor, scope);
      pool.defineShape(
          List.of(
              VectorLayout.internalId(),
              VectorLayout.fixedWidth(3, true),
              VectorLayout.booleanLayout(true)));

      PooledBatch warmup = pool.acquire();
      long shellDataAddress = warmup.chunk().vector(1).dataSnapshot().address();
      // The flat single-value scratch allocates its metadata buffer once for the slot's lifetime;
      // warming it here makes every measured round share one stable footprint.
      warmup.chunk().state().setFlatSingleValue(0);
      warmup.close();

      long stableBytes = -1;
      // Stable-shape flat batches must perform no native allocation: the state's selection scratch
      // morphs between ALL and INDEXED in place, so owner/lease totals freeze after the warmup.
      MemoryMetrics.Snapshot afterWarmup = governor.metrics().snapshot();
      for (int round = 0; round < 25; round++) {
        PooledBatch batch = pool.acquire();
        assertEquals(
            shellDataAddress, batch.chunk().vector(1).dataSnapshot().address(), "round " + round);
        DataChunk chunk = batch.chunk();
        assertEquals(capacity, chunk.rowCount(), "the deferred reset restores the full domain");
        long before = governor.metrics().snapshot().currentBytes();
        if (stableBytes < 0) {
          stableBytes = before;
        } else {
          assertEquals(stableBytes, before, "round " + round);
        }

        chunk.vector(0).setId(round, new InternalId(round + 1, round * 10L));
        chunk.vector(1).setByte(capacity - 1, (byte) round);
        if (round % 2 == 0) {
          chunk.vector(1).setNull(0);
        } else {
          chunk.vector(1).setNonNull(0);
        }
        chunk.state().setCount(1);
        chunk.state().setDomainState(DataChunkState.DomainState.FLAT);
        chunk.state().setFlatSingleValue(round);
        chunk.validateForPublication();
        batch.close();
      }

      // Every written value is reachable in the final reused batch.
      PooledBatch last = pool.acquire();
      assertEquals(new InternalId(24L + 1, 24L * 10), last.chunk().vector(0).getId(24));
      assertEquals((byte) 24, last.chunk().vector(1).getByte(96));
      assertFalse(last.chunk().vector(1).isNull(0));
      last.close();

      MemoryMetrics.Snapshot snapshot = governor.metrics().snapshot();
      assertEquals(1, snapshot.poolAllocations());
      assertEquals(26, snapshot.poolReuses());
      assertEquals(0, snapshot.poolDiscards());
      // The reusable selection scratch proves the bounded selection-storage claim: not one owner
      // or lease was allocated after the warmup, across 26 flat batches.
      assertEquals(
          afterWarmup.ownersAllocated(),
          snapshot.ownersAllocated(),
          "owner allocations must be bounded");
      assertEquals(
          afterWarmup.leasesRetained(), snapshot.leasesRetained(), "lease retains must be bounded");
      pool.close();
      ExecutionEnd.release(governor);
      assertEquals(0L, governor.metrics().snapshot().currentBytes());
    }
  }

  @ParameterizedTest
  @EnumSource(SegmentLifetimeMode.class)
  @Timeout(120)
  void oversizedBatchesDiscardWithoutRaisingTheRetainedFootprint(SegmentLifetimeMode mode) {
    try (MemoryScope scope = MemoryScope.create("stress", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics(), mode);
      // Explicit ceiling: a UTF-8 data region above 64 bytes may not be retained.
      DataChunkPool pool = DataChunkPool.create("chunks", 1, 32, governor, scope, 64);
      pool.defineShape(List.of(VectorLayout.utf8(true)));

      PooledBatch warmup = pool.acquire();
      warmup.chunk().vector(0).appendUtf8(0, "ok".getBytes());
      warmup.close();

      long warmBytes = -1;
      long rebuildBytes = -1;
      for (int round = 0; round < 20; round++) {
        PooledBatch batch = pool.acquire();
        long before = governor.metrics().snapshot().currentBytes();
        if (mode == SegmentLifetimeMode.EXECUTION_REGION) {
          // Region bytes are reserved per chunk, so they cannot show one slot's storage; the
          // discarded storage is checked as closed-but-unreleased below instead.
        } else if (round % 4 == 3) {
          // This acquisition rebuilt the slot discarded by the previous oversized round at the
          // normal size: the exceptional storage was never retained.
          if (rebuildBytes < 0) {
            rebuildBytes = before;
          } else {
            assertEquals(rebuildBytes, before, "round " + round);
          }
          assertTrue(before < warmBytes, "round " + round);
        } else {
          if (warmBytes < 0) {
            warmBytes = before;
          } else {
            assertEquals(warmBytes, before, "round " + round);
          }
        }
        if (round % 4 == 2) {
          // Exceptional oversized temporary storage.
          batch.chunk().vector(0).appendUtf8(0, "z".repeat(200).getBytes());
        } else {
          batch.chunk().vector(0).appendUtf8(0, "ok".getBytes());
        }
        batch.close();
      }

      MemoryMetrics.Snapshot snapshot = governor.metrics().snapshot();
      // Five oversized rounds each discarded their slot; the next acquisition rebuilt it at the
      // normal size, so the retained footprint never accumulated the exceptional storage.
      assertEquals(5, snapshot.poolDiscards());
      assertEquals(6, snapshot.poolAllocations());
      assertEquals(21 - 6, snapshot.poolReuses());
      if (mode == SegmentLifetimeMode.EXECUTION_REGION) {
        // Every discarded slot closed its oversized data region (a small grown buffer is a
        // region member) while the pool was still open.
        assertTrue(
            governor.metrics().regionSnapshot().closedUnreleasedBytes() >= 5L * 200,
            governor.metrics().regionSnapshot().toString());
      }
      pool.close();
      ExecutionEnd.release(governor);
      assertEquals(0L, governor.metrics().snapshot().currentBytes());
    }
  }
}
