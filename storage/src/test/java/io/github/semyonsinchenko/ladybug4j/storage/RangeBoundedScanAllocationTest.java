package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkPool;
import io.github.semyonsinchenko.ladybug4j.common.vector.PooledBatch;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.model.TemporalAdjacencyBounds;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ReadSnapshot;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A warm range-bounded extend over the mid-scale {@code KNOWS} CSR, through a resident temporal
 * adjacency on {@code creationDate}, allocates per batch at most the plain CSR batch budget,
 * independent of the batch's row count: the in-range positions sort in the window's reused scratch,
 * and no native allocation or arena creation happens per batch.
 */
class RangeBoundedScanAllocationTest {

  private static final long ROW_COUNT_TOLERANCE_BYTES = 256;

  /** One range-bounded batch per call; re-initializes the bound batch once it is exhausted. */
  private static final class RangedBatch implements Runnable {
    private final RelTableScanState scan;
    private final ValueVector bound;
    private final DataChunkPool pool;
    private long children;

    RangedBatch(RelTableScanState scan, ValueVector bound, DataChunkPool pool) {
      this.scan = scan;
      this.bound = bound;
      this.pool = pool;
    }

    @Override
    public void run() {
      PooledBatch batch = pool.acquire();
      DataChunk chunk = batch.chunk();
      int produced = scan.next(chunk);
      if (produced < 0) {
        scan.init(bound);
        produced = scan.next(chunk);
      }
      children += Math.max(0, produced);
      batch.close();
    }
  }

  private static ValueVector boundBatch(
      DataChunk chunk, long tableId, long[] nodes, MemoryGovernor governor, MemoryScope scope) {
    ValueVector ids =
        ValueVector.allocate(
            VectorLayout.internalId(), chunk.capacity(), chunk.state(), governor, scope);
    chunk.setVector(0, ids);
    chunk.reset(nodes.length);
    for (int i = 0; i < nodes.length; i++) {
      ids.setId(i, new InternalId(tableId, nodes[i]));
    }
    return ids;
  }

  @Tag("allocation")
  @Test
  @Timeout(300)
  void warmRangeBoundedBatchesStayWithinThePlainCsrBudget() {
    long[] hub = {7};
    long[] lowDegree = new long[Limits.DEFAULT_VECTOR_CAPACITY];
    for (int i = 0; i < lowDegree.length; i++) {
      lowDegree[i] = 20_000 + i;
    }
    MemoryMetrics metrics = new MemoryMetrics();
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics);
    try (MidScaleFixtures.Opened opened = MidScaleFixtures.open();
        MemoryScope scope = MemoryScope.create("ranged-budget", ScopeRole.WORKER);
        TemporalAdjacencyStore store = new TemporalAdjacencyStore(governor, scope, true)) {
      RelTable knows = opened.relTable("KNOWS");
      TemporalAdjacencyKey key = new TemporalAdjacencyKey(knows.relTableId(), RelDirection.FWD, 2);
      ReadSnapshot snapshot = opened.file().acquireReadSnapshot();
      // A window over the middle three fifths of the hub's creation dates: more than one batch.
      TemporalAdjacencyBounds bounds;
      try (TemporalAdjacencyWindow probe =
          new TemporalAdjacencyWindow(TemporalAdjacencyBounds.ALL, 0, 1)) {
        store.attach(key, knows, snapshot, () -> {}, probe);
        TemporalAdjacency adjacency = probe.adjacency();
        long first = adjacency.entryStart(7);
        long count = adjacency.entryEnd(7) - first;
        assertTrue(count > 2 * Limits.DEFAULT_VECTOR_CAPACITY, "hub degree " + count);
        bounds =
            new TemporalAdjacencyBounds(
                adjacency.value(first + count / 5), adjacency.value(first + count * 4 / 5));
      }
      List<Integer> projection = List.of(0, 1, 2);
      List<VectorLayout> layouts = new ArrayList<>();
      layouts.add(VectorLayout.internalId());
      layouts.add(VectorLayout.internalId());
      layouts.add(Column.layoutOf(knows.columnType(2), "KNOWS", 2, knows.columnName(2)));
      TemporalAdjacencyFixtures.WindowFilter filter =
          new TemporalAdjacencyFixtures.WindowFilter(2, 8, bounds, false);
      try (TemporalAdjacencyWindow hubWindow = new TemporalAdjacencyWindow(bounds, 0, 1);
          TemporalAdjacencyWindow lowWindow = new TemporalAdjacencyWindow(bounds, 0, 1);
          RelTableScanState hubScan =
              knows.scan(
                  snapshot,
                  RelDirection.FWD,
                  projection,
                  null,
                  filter,
                  hubWindow,
                  governor,
                  scope);
          RelTableScanState lowScan =
              knows.scan(
                  snapshot,
                  RelDirection.FWD,
                  projection,
                  null,
                  filter,
                  lowWindow,
                  governor,
                  scope);
          DataChunk hubBound = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
          DataChunk lowBound = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
          DataChunkPool pool =
              DataChunkPool.create("ranged", 1, Limits.DEFAULT_VECTOR_CAPACITY, governor, scope)) {
        store.attach(key, knows, snapshot, () -> {}, hubWindow);
        store.attach(key, knows, snapshot, () -> {}, lowWindow);
        assertTrue(hubWindow.isAttached() && lowWindow.isAttached());
        pool.defineShape(layouts);
        ValueVector hubIds = boundBatch(hubBound, knows.srcTableId(), hub, governor, scope);
        ValueVector lowIds = boundBatch(lowBound, knows.srcTableId(), lowDegree, governor, scope);
        hubScan.init(hubIds);
        lowScan.init(lowIds);
        RangedBatch hubBatch = new RangedBatch(hubScan, hubIds, pool);
        RangedBatch lowBatch = new RangedBatch(lowScan, lowIds, pool);
        for (int i = 0; i < AllocationBudget.DEFAULT_WARMUP; i++) {
          hubBatch.run();
          lowBatch.run();
        }
        MemoryMetrics.Snapshot before = metrics.snapshot();
        long hubBytes = AllocationBudget.bytesPerIteration(hubBatch);
        long lowBytes = AllocationBudget.bytesPerIteration(lowBatch);
        MemoryMetrics.Snapshot after = metrics.snapshot();
        assertEquals(before.ownersAllocated(), after.ownersAllocated(), "native allocation");
        assertEquals(before.arenasCreated(), after.arenasCreated(), "arena creation");
        long budget =
            DataChunkPool.borrowShellBudgetBytes(projection.size())
                + NodeTableScanState.SCAN_STATE_BUDGET_BYTES;
        for (long measured : new long[] {hubBytes, lowBytes}) {
          assertTrue(
              measured <= budget, "ranged batch allocated " + measured + "; budget " + budget);
        }
        AllocationBudget.assertRowCountIndependent(
            "range-bounded expansion", lowBytes, hubBytes, ROW_COUNT_TOLERANCE_BYTES);
        assertTrue(hubBatch.children > 0);
        assertTrue(hubScan.metrics().adjacencyEdgesSkipped() > 0);
      }
    }
  }
}
