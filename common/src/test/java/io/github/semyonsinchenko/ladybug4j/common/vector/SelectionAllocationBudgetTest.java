package io.github.semyonsinchenko.ladybug4j.common.vector;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import java.lang.foreign.MemorySegment;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Steady-state budgets of selection refinement and packed-slice publication: after warmup, no heap,
 * native, or arena allocation per batch for refinement, and no native or arena allocation per batch
 * for packed slices, with heap allocation inside the per-borrow shell constant.
 */
class SelectionAllocationBudgetTest {

  private static final int ROWS = Limits.DEFAULT_VECTOR_CAPACITY;

  @Tag("allocation")
  @Test
  @Timeout(120)
  void selectionRefinementAllocatesNothingPerBatch() {
    MemoryMetrics metrics = new MemoryMetrics();
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics);
    try (MemoryScope scope = MemoryScope.create("refine", ScopeRole.WORKER)) {
      DataChunk chunk = DataChunk.create(ROWS, governor, scope);
      ValueVector values =
          ValueVector.allocate(
              VectorLayout.fixedWidth(8, true), ROWS, chunk.state(), governor, scope);
      chunk.setVector(0, values);
      VectorView write = values.openWriteView(0, ROWS);
      for (int row = 0; row < ROWS; row++) {
        write.setLong(row, row * 7L);
      }
      values.setBaseAndCount(0, ROWS);
      Refinement refinement = new Refinement(chunk);
      refinement.run();
      MemoryMetrics.Snapshot before = metrics.snapshot();
      AllocationBudget.assertAtMost("selection refinement batch", 0, refinement);
      MemoryMetrics.Snapshot after = metrics.snapshot();
      assertEquals(before.ownersAllocated(), after.ownersAllocated(), "no native allocation");
      assertEquals(before.arenasCreated(), after.arenasCreated(), "no arena creation");
      assertEquals(before.leasesRetained(), after.leasesRetained());
      chunk.close();
    }
  }

  @Tag("allocation")
  @Test
  @Timeout(120)
  void packedSliceReuseAllocatesNoNativeMemoryPerBatch() {
    MemoryMetrics metrics = new MemoryMetrics();
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics);
    List<VectorLayout> shape = List.of(VectorLayout.internalId());
    try (MemoryScope scope = MemoryScope.create("packed", ScopeRole.WORKER);
        DataChunkPool pool = DataChunkPool.create("packed", 1, ROWS, governor, scope)) {
      pool.defineShape(shape);
      PackedExtend extend = new PackedExtend(pool);
      extend.run();
      MemoryMetrics.Snapshot before = metrics.snapshot();
      AllocationBudget.assertAtMost(
          "packed extend batch", DataChunkPool.borrowShellBudgetBytes(shape.size()), extend);
      MemoryMetrics.Snapshot after = metrics.snapshot();
      assertEquals(before.ownersAllocated(), after.ownersAllocated(), "no native allocation");
      assertEquals(before.arenasCreated(), after.arenasCreated(), "no arena creation");
      assertEquals(before.currentBytes(), after.currentBytes());
    }
  }

  /**
   * One filter batch: reset to all rows, then refine twice, alternating target forms. The value
   * view is taken once: obtaining a view is input acquisition, budgeted with the per-borrow shell
   * constant of the scan that produced the batch; refinement itself must allocate nothing.
   */
  private static final class Refinement implements Runnable {

    private final DataChunk chunk;
    private final VectorView values;
    private final SelectionCursor cursor = new SelectionCursor();
    private long checksum;

    Refinement(DataChunk chunk) {
      this.chunk = chunk;
      this.values = chunk.vector(0).view();
    }

    @Override
    public void run() {
      chunk.selectAll(ROWS);
      SelectionWriter writer = chunk.selectionWriter();
      // ALL -> BITMASK: keep multiples of three.
      MemorySegment words = writer.beginBitmask(ROWS);
      for (int row = 0; row < ROWS; row++) {
        if (values.getLong(row) % 3 == 0) {
          long offset = (long) (row >>> 6) << 3;
          words.set(
              NativeLayouts.LE_LONG,
              offset,
              words.get(NativeLayouts.LE_LONG, offset) | 1L << (row & 63));
        }
      }
      writer.publishBitmask();
      // BITMASK -> INDEXED: keep even values among the survivors.
      SelectionVector current = chunk.state().selection();
      MemorySegment positions = writer.beginIndexed(ROWS, (int) current.selectedCount());
      cursor.reset(current);
      int written = 0;
      for (int row = cursor.next(); row >= 0; row = cursor.next()) {
        if ((values.getLong(row) & 1) == 0) {
          positions.set(NativeLayouts.LE_INT, (long) written++ << 2, row);
        }
      }
      writer.publishIndexed(written);
      checksum += chunk.rowCount();
    }
  }

  /** One packed-extend-shaped batch: borrow, write children and packed slices, publish, return. */
  private static final class PackedExtend implements Runnable {

    private final DataChunkPool pool;
    private long checksum;

    PackedExtend(DataChunkPool pool) {
      this.pool = pool;
    }

    @Override
    public void run() {
      PooledBatch batch = pool.acquire();
      DataChunk chunk = batch.chunk();
      int parents = 256;
      int children = ROWS;
      VectorView ids = chunk.vector(0).openWriteView(0, children);
      for (int child = 0; child < children; child++) {
        ids.setId(child, 1, child);
      }
      PackedSliceWriter packed = chunk.packedSliceWriter();
      packed.begin(parents, ROWS);
      for (int parent = 0; parent < parents; parent++) {
        packed.setParentPosition(parent, parent * 3);
      }
      for (int parent = 0; parent <= parents; parent++) {
        packed.setPrefixOffset(parent, (long) parent * children / parents);
      }
      packed.publish(children);
      chunk.selectAll(children);
      chunk.vector(0).setBaseAndCount(0, children);
      chunk.validateForPublication();
      checksum += chunk.state().packedSlices().childCount();
      batch.close();
    }
  }
}
