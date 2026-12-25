package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.processor.result.PooledResult;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Steady-state budget of a pooled result loop: per batch, no native allocation, no arena, and heap
 * allocation within the pool's per-acquire shell constant, independent of the row count.
 */
class ResultSetPoolAllocationBudgetTest {

  private static final List<VectorLayout> SHAPE =
      List.of(VectorLayout.fixedWidth(8, true), VectorLayout.fixedWidth(8, false));

  @Tag("allocation")
  @Test
  @Timeout(120)
  void pooledResultLoopStaysWithinTheShellConstant() {
    MemoryMetrics metrics = new MemoryMetrics();
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics);
    try (MemoryScope scope = MemoryScope.create("results", ScopeRole.WORKER)) {
      ResultSetPool pool =
          ResultSetPool.create("results", 1, Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
      pool.defineShape(SHAPE);
      ResultLoop fewRows = new ResultLoop(pool, 16);
      ResultLoop manyRows = new ResultLoop(pool, Limits.DEFAULT_VECTOR_CAPACITY);
      for (int i = 0; i < AllocationBudget.DEFAULT_WARMUP; i++) {
        fewRows.run();
        manyRows.run();
      }
      MemoryMetrics.Snapshot before = metrics.snapshot();
      long few = AllocationBudget.bytesPerIteration(fewRows);
      long many = AllocationBudget.bytesPerIteration(manyRows);
      MemoryMetrics.Snapshot after = metrics.snapshot();
      assertEquals(before.ownersAllocated(), after.ownersAllocated(), "no native allocation");
      assertEquals(before.arenasCreated(), after.arenasCreated(), "no arena creation");
      assertEquals(before.currentBytes(), after.currentBytes());
      AllocationBudget.assertRowCountIndependent("pooled result batch", few, many, 64);
      long budget = ResultSetPool.acquireShellBudgetBytes(SHAPE.size());
      if (many > budget) {
        throw new AssertionError(
            "pooled result batch allocated " + many + " heap bytes; shell budget is " + budget);
      }
      pool.close();
    }
  }

  /** One batch: borrow a result, fill and read its chunk through views, return it. */
  private static final class ResultLoop implements Runnable {

    private final ResultSetPool pool;
    private final int rows;
    private long checksum;

    ResultLoop(ResultSetPool pool, int rows) {
      this.pool = pool;
      this.rows = rows;
    }

    @Override
    public void run() {
      PooledResult result = pool.acquire();
      DataChunk chunk = result.resultSet().chunks().get(0);
      VectorView keys = chunk.vector(0).openWriteView(0, rows);
      VectorView values = chunk.vector(1).openWriteView(0, rows);
      for (int row = 0; row < rows; row++) {
        keys.setLong(row, row);
        values.setLong(row, -row);
      }
      chunk.setCount(rows);
      chunk.vector(0).setBaseAndCount(0, rows);
      chunk.vector(1).setBaseAndCount(0, rows);
      VectorView readKeys = chunk.vector(0).view();
      VectorView readValues = chunk.vector(1).view();
      long sum = 0;
      for (int row = 0; row < readKeys.count(); row++) {
        sum += readKeys.getLong(row) + readValues.getLong(row);
      }
      checksum += sum;
      result.close();
    }
  }
}
