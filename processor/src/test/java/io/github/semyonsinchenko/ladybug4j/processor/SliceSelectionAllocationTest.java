package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionWriter;
import java.lang.foreign.MemorySegment;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The cut a sliced node scan makes on every batch, a prefix kept and a prefix dropped, on range,
 * indexed and bitmask selections: nothing is allocated per batch.
 */
class SliceSelectionAllocationTest {

  private static final int CAPACITY = 2048;

  @Tag("allocation")
  @Test
  @Timeout(120)
  void cuttingASliceOutOfEverySelectionFormAllocatesNothing() {
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("slice", ScopeRole.WORKER)) {
      DataChunk chunk = DataChunk.create(CAPACITY, governor, scope);
      long range =
          AllocationBudget.bytesPerIteration(
              () -> {
                chunk.selectAll(CAPACITY);
                cut(chunk, 3, 8);
              });
      long indexed =
          AllocationBudget.bytesPerIteration(
              () -> {
                selectEvenPositions(chunk);
                cut(chunk, 3, 8);
              });
      long bitmask =
          AllocationBudget.bytesPerIteration(
              () -> {
                selectOddBits(chunk);
                cut(chunk, 3, 8);
              });
      assertEquals(0, range, "bytes per range slice");
      assertEquals(0, indexed, "bytes per indexed slice");
      assertEquals(0, bitmask, "bytes per bitmask slice");
      chunk.close();
    }
  }

  /** The cut of {@code ScanNodeTable}'s slice {@code slice} of {@code count}. */
  private static void cut(DataChunk chunk, int slice, int count) {
    int selected = (int) chunk.state().selection().selectedCount();
    int from = selected * slice / count;
    int to = selected * (slice + 1) / count;
    SelectionEdits.keepPrefix(chunk, to);
    SelectionEdits.dropPrefix(chunk, from);
    assertEquals(to - from, chunk.state().selection().selectedCount());
  }

  private static void selectEvenPositions(DataChunk chunk) {
    chunk.selectAll(CAPACITY);
    SelectionWriter writer = chunk.selectionWriter();
    MemorySegment positions = writer.beginIndexed(CAPACITY, CAPACITY / 2);
    for (int i = 0; i < CAPACITY / 2; i++) {
      positions.set(NativeLayouts.LE_INT, (long) i << 2, 2 * i);
    }
    writer.publishIndexed(CAPACITY / 2);
  }

  private static void selectOddBits(DataChunk chunk) {
    chunk.selectAll(CAPACITY);
    SelectionWriter writer = chunk.selectionWriter();
    MemorySegment words = writer.beginBitmask(CAPACITY);
    for (int w = 0; w < CAPACITY / 64; w++) {
      words.set(NativeLayouts.LE_LONG, (long) w << 3, 0xAAAA_AAAA_AAAA_AAAAL);
    }
    writer.publishBitmask();
  }
}
