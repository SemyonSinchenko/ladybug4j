package io.github.semyonsinchenko.ladybug4j.common.vector;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Steady-state budget of a pooled fixed-width scan: per batch, a warmed pool loop allocates no
 * native memory and no arena, and its heap allocation is the per-borrow shell constant of {@link
 * DataChunkPool}, independent of the row count. Under a governor that is a child of a database
 * budget, the warmed loop makes no budget reservation at all.
 */
class PooledScanAllocationBudgetTest {

  private static final List<VectorLayout> SHAPE =
      List.of(VectorLayout.fixedWidth(8, true), VectorLayout.fixedWidth(4, false));

  @Tag("allocation")
  @Test
  @Timeout(120)
  void pooledFixedWidthScanStaysWithinTheShellConstant() {
    MemoryMetrics metrics = new MemoryMetrics();
    assertSteadyState(new MemoryGovernor(Long.MAX_VALUE, metrics), metrics, null);
  }

  @Tag("allocation")
  @Test
  @Timeout(120)
  void managedGovernorMakesNoBudgetReservationPerBatch() {
    MemoryManager manager = new MemoryManager(256L << 20, Long.MAX_VALUE, Duration.ofMillis(50));
    MemoryMetrics metrics = new MemoryMetrics();
    MemoryGovernor governor =
        MemoryGovernor.child(manager, MemoryPool.EXECUTION, "query 1", 256L << 20, 0, metrics);
    assertSteadyState(governor, metrics, manager);
    governor.close();
    assertEquals(0, manager.totalBytes());
  }

  /**
   * Warms and measures the pooled loop. With a {@code manager}, the free budget is filled after
   * warm-up, so any budget reservation during the measured batches would fail the test.
   */
  private static void assertSteadyState(
      MemoryGovernor governor, MemoryMetrics metrics, MemoryManager manager) {
    try (MemoryScope scope = MemoryScope.create("scan", ScopeRole.WORKER);
        DataChunkPool pool =
            DataChunkPool.create("scan", 2, Limits.DEFAULT_VECTOR_CAPACITY, governor, scope)) {
      pool.defineShape(SHAPE);
      ScanLoop fewRows = new ScanLoop(pool, 16);
      ScanLoop manyRows = new ScanLoop(pool, Limits.DEFAULT_VECTOR_CAPACITY);
      // Warm both shapes first, so neither measurement sees the other's JIT transitions.
      for (int i = 0; i < AllocationBudget.DEFAULT_WARMUP; i++) {
        fewRows.run();
        manyRows.run();
      }
      MemoryManager.Holder filler = null;
      long held = governor.holder().bytes();
      if (manager != null) {
        filler = manager.createHolder("filler", MemoryPool.EXECUTION);
        manager.reserve(filler, manager.budgetBytes() - manager.totalBytes());
      }
      MemoryMetrics.Snapshot before = metrics.snapshot();
      long few = AllocationBudget.bytesPerIteration(fewRows);
      long many = AllocationBudget.bytesPerIteration(manyRows);
      MemoryMetrics.Snapshot after = metrics.snapshot();
      assertEquals(before.ownersAllocated(), after.ownersAllocated(), "no native allocation");
      assertEquals(before.arenasCreated(), after.arenasCreated(), "no arena creation");
      assertEquals(before.leasesRetained(), after.leasesRetained(), "no lease per batch");
      assertEquals(before.currentBytes(), after.currentBytes());
      assertEquals(held, governor.holder().bytes(), "no budget reservation or release per batch");
      if (filler != null) {
        manager.release(filler, filler.bytes());
      }
      AllocationBudget.assertRowCountIndependent("pooled scan batch", few, many, 64);
      long budget = DataChunkPool.borrowShellBudgetBytes(SHAPE.size());
      if (many > budget) {
        throw new AssertionError(
            "pooled scan batch allocated " + many + " heap bytes; shell budget is " + budget);
      }
    }
  }

  /** One batch: borrow, produce through write views, consume through read views, return. */
  private static final class ScanLoop implements Runnable {

    private final DataChunkPool pool;
    private final int rows;
    private long checksum;

    ScanLoop(DataChunkPool pool, int rows) {
      this.pool = pool;
      this.rows = rows;
    }

    @Override
    public void run() {
      PooledBatch batch = pool.acquire();
      DataChunk chunk = batch.chunk();
      VectorView longs = chunk.vector(0).openWriteView(0, rows);
      VectorView ints = chunk.vector(1).openWriteView(0, rows);
      for (int row = 0; row < rows; row++) {
        longs.setLong(row, row);
        ints.setInt(row, row);
      }
      longs.setNull(rows - 1);
      chunk.setCount(rows);
      chunk.vector(0).setBaseAndCount(0, rows);
      chunk.vector(1).setBaseAndCount(0, rows);
      VectorView readLongs = chunk.vector(0).view();
      VectorView readInts = chunk.vector(1).view();
      long sum = 0;
      boolean nulls = readLongs.mayHaveNulls();
      for (int row = 0; row < readLongs.count(); row++) {
        if (!nulls || readLongs.isValid(row)) {
          sum += readLongs.getLong(row);
        }
        sum += readInts.getInt(row);
      }
      checksum += sum;
      batch.close();
    }
  }
}
