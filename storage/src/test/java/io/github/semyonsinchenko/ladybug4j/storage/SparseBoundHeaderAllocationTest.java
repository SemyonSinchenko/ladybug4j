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
import io.github.semyonsinchenko.ladybug4j.storage.spi.ReadSnapshot;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A warm extend of sparse bound nodes over the mid-scale {@code KNOWS} CSR gathers its headers in
 * reused scratch: per batch it allocates at most the plain CSR batch budget, independent of the
 * number of bound parents, and no native memory or arena.
 */
class SparseBoundHeaderAllocationTest {

  private static final long PARENT_COUNT_TOLERANCE_BYTES = 256;

  /** One sparse extend batch per call; re-initializes the bound batch once it is exhausted. */
  private static final class SparseBatch implements Runnable {
    private final RelTableScanState scan;
    private final ValueVector bound;
    private final DataChunkPool pool;
    private long children;

    SparseBatch(RelTableScanState scan, ValueVector bound, DataChunkPool pool) {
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
      DataChunk chunk, long tableId, int count, MemoryGovernor governor, MemoryScope scope) {
    ValueVector ids =
        ValueVector.allocate(
            VectorLayout.internalId(), chunk.capacity(), chunk.state(), governor, scope);
    chunk.setVector(0, ids);
    chunk.reset(count);
    for (int i = 0; i < count; i++) {
      // A stride of 7 keeps the batch below the dense-window span, so headers are gathered.
      ids.setId(i, new InternalId(tableId, 7L * i));
    }
    return ids;
  }

  @Tag("allocation")
  @Test
  @Timeout(300)
  void sparseBoundBatchesStayWithinThePlainCsrBudget() {
    MemoryMetrics metrics = new MemoryMetrics();
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics);
    try (MidScaleFixtures.Opened opened = MidScaleFixtures.open();
        MemoryScope scope = MemoryScope.create("sparse-header-budget", ScopeRole.WORKER)) {
      RelTable knows = opened.relTable("KNOWS");
      ReadSnapshot snapshot = opened.file().acquireReadSnapshot();
      List<Integer> projection = List.of(0, 1);
      try (RelTableScanState fewScan =
              knows.scan(snapshot, RelDirection.FWD, projection, governor, scope);
          RelTableScanState manyScan =
              knows.scan(snapshot, RelDirection.FWD, projection, governor, scope);
          DataChunk fewBound = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
          DataChunk manyBound = DataChunk.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
          DataChunkPool pool =
              DataChunkPool.create("sparse", 1, Limits.DEFAULT_VECTOR_CAPACITY, governor, scope)) {
        pool.defineShape(List.of(VectorLayout.internalId(), VectorLayout.internalId()));
        ValueVector fewIds = boundBatch(fewBound, knows.srcTableId(), 64, governor, scope);
        ValueVector manyIds =
            boundBatch(
                manyBound, knows.srcTableId(), Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
        fewScan.init(fewIds);
        manyScan.init(manyIds);
        SparseBatch few = new SparseBatch(fewScan, fewIds, pool);
        SparseBatch many = new SparseBatch(manyScan, manyIds, pool);
        for (int i = 0; i < AllocationBudget.DEFAULT_WARMUP; i++) {
          few.run();
          many.run();
        }
        MemoryMetrics.Snapshot before = metrics.snapshot();
        long fewBytes = AllocationBudget.bytesPerIteration(few);
        long manyBytes = AllocationBudget.bytesPerIteration(many);
        MemoryMetrics.Snapshot after = metrics.snapshot();
        assertEquals(before.ownersAllocated(), after.ownersAllocated(), "native allocation");
        assertEquals(before.arenasCreated(), after.arenasCreated(), "arena creation");
        long budget =
            DataChunkPool.borrowShellBudgetBytes(projection.size())
                + NodeTableScanState.SCAN_STATE_BUDGET_BYTES;
        for (long measured : new long[] {fewBytes, manyBytes}) {
          assertTrue(
              measured <= budget, "sparse batch allocated " + measured + "; budget " + budget);
        }
        AllocationBudget.assertRowCountIndependent(
            "sparse bound headers", fewBytes, manyBytes, PARENT_COUNT_TOLERANCE_BYTES);
        assertTrue(few.children > 0 && many.children > 0);
      }
    }
  }
}
