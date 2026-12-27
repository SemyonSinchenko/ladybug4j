package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.HeapScratch;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Scenario "Scratch follows the rows served" of the per-execution allocation requirement. */
class RelScanScratchGrowthTest {

  private static final int CAPACITY = Limits.DEFAULT_VECTOR_CAPACITY;
  private static final int PREFIX_OFFSETS = 3;
  private static final int ROW_SCRATCH = 4;

  @Test
  @Timeout(120)
  void scratchFollowsTheRowsServedAndReachesCapacityOnce() {
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    try (MidScaleFixtures.Opened opened = MidScaleFixtures.open();
        MemoryScope scope = MemoryScope.create("scratch-growth", ScopeRole.WORKER)) {
      RelTable knows = opened.relTable("KNOWS");
      try (RelTableScanState scan =
              knows.scan(
                  opened.file().acquireReadSnapshot(),
                  RelDirection.FWD,
                  List.of(0, 1),
                  governor,
                  scope);
          DataChunk bound = DataChunk.create(CAPACITY, governor, scope);
          DataChunk output = DataChunk.create(CAPACITY, governor, scope)) {
        for (int slot = 0; slot < 2; slot++) {
          output.setVector(
              slot,
              ValueVector.allocate(
                  VectorLayout.internalId(), CAPACITY, output.state(), governor, scope));
        }
        ValueVector ids =
            ValueVector.allocate(
                VectorLayout.internalId(), CAPACITY, bound.state(), governor, scope);
        bound.setVector(0, ids);
        long tableId = knows.srcTableId();

        int largestServed = 0;
        long smallChildren = 0;
        for (int parents = 1; parents <= 3; parents++) {
          bind(bound, ids, tableId, 20_000 + 10L * parents, parents);
          scan.init(ids);
          largestServed = Math.max(largestServed, parents);
          for (int children = scan.next(output); children >= 0; children = scan.next(output)) {
            largestServed = Math.max(largestServed, children);
            smallChildren += children;
          }
        }
        assertTrue(smallChildren > 0, "the small batches served children");
        int bound1 = HeapScratch.lengthFor(largestServed, CAPACITY);
        int[] small = scan.scratchLengths();
        for (int i = 0; i < small.length; i++) {
          int limit = i == PREFIX_OFFSETS ? bound1 + 1 : bound1;
          assertTrue(
              small[i] <= limit,
              "scratch " + i + " has " + small[i] + " entries; largest served " + largestServed);
        }

        bind(bound, ids, tableId, 20_000, CAPACITY);
        scan.init(ids);
        drain(scan, output);
        int[] full = scan.scratchLengths();
        for (int i = 0; i < full.length; i++) {
          if (i == ROW_SCRATCH) {
            assertTrue(full[i] <= CAPACITY, "row scratch stays within the batch capacity");
          } else {
            assertEquals(i == PREFIX_OFFSETS ? CAPACITY + 1 : CAPACITY, full[i], "scratch " + i);
          }
        }

        scan.init(ids);
        drain(scan, output);
        bind(bound, ids, tableId, 20_000, 2);
        scan.init(ids);
        drain(scan, output);
        assertArrayEquals(full, scan.scratchLengths(), "scratch does not grow again");
      }
    }
  }

  private static void bind(
      DataChunk chunk, ValueVector ids, long tableId, long firstNode, int count) {
    chunk.reset(count);
    for (int i = 0; i < count; i++) {
      ids.setId(i, new InternalId(tableId, firstNode + i));
    }
  }

  private static void drain(RelTableScanState scan, DataChunk output) {
    while (scan.next(output) >= 0) {
      // Each batch only grows scratch; its rows are checked by the differential tests.
    }
  }
}
