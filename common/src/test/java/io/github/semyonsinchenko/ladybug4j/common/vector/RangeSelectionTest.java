package io.github.semyonsinchenko.ladybug4j.common.vector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import java.lang.foreign.MemorySegment;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * {@link DataChunk#selectRange}: an {@code ALL(start, count)} selection on the chunk's own scratch,
 * the form a decoded relationship batch uses to serve one bound node's children (change 135.1).
 */
class RangeSelectionTest {

  private static final int CAPACITY = 2048;

  @Test
  void installsAllWithStartAndCountOnTheStateScratch() {
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("range", ScopeRole.WORKER)) {
      DataChunk chunk = DataChunk.create(CAPACITY, governor, scope);
      chunk.selectAll(CAPACITY);
      SelectionVector scratch = chunk.state().selection();

      chunk.selectRange(700, 5);
      SelectionVector selection = chunk.state().selection();
      assertSame(scratch, selection, "the state's own scratch, no new selection");
      assertEquals(SelectionForm.ALL, selection.form());
      assertEquals(700, selection.start());
      assertEquals(5, selection.selectedCount());
      assertEquals(CAPACITY, selection.domainCount());
      assertEquals(5, chunk.state().count());
      chunk.state().validateForPublication();

      chunk.selectRange(CAPACITY - 1, 1);
      assertEquals(CAPACITY - 1, chunk.state().selection().start());
      chunk.selectRange(CAPACITY, 0);
      assertEquals(0, chunk.state().count());
      chunk.state().validateForPublication();

      chunk.reset(CAPACITY);
      assertEquals(0, chunk.state().selection().start(), "a batch reset returns to ALL(0, n)");
      assertEquals(CAPACITY, chunk.state().selection().selectedCount());
      chunk.close();
    }
  }

  @Test
  void rejectsRangesOutsideTheCapacityWithoutChangingTheSelection() {
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("range-bounds", ScopeRole.WORKER)) {
      DataChunk chunk = DataChunk.create(CAPACITY, governor, scope);
      chunk.selectRange(10, 20);
      assertThrows(IllegalArgumentException.class, () -> chunk.selectRange(-1, 2));
      assertThrows(IllegalArgumentException.class, () -> chunk.selectRange(2, -1));
      assertThrows(IllegalArgumentException.class, () -> chunk.selectRange(CAPACITY - 1, 2));
      assertThrows(IllegalArgumentException.class, () -> chunk.selectRange(Integer.MAX_VALUE, 1));
      assertEquals(10, chunk.state().selection().start());
      assertEquals(20, chunk.state().count());
      chunk.close();
    }
  }

  @Test
  void anIndexedSelectionReturnsToARangeOnTheSameScratch() {
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("range-after-indexed", ScopeRole.WORKER)) {
      DataChunk chunk = DataChunk.create(CAPACITY, governor, scope);
      chunk.selectAll(CAPACITY);
      SelectionWriter writer = chunk.selectionWriter();
      MemorySegment positions = writer.beginIndexed(CAPACITY, 2);
      positions.set(NativeLayouts.LE_INT, 0L, 3);
      positions.set(NativeLayouts.LE_INT, 4L, 9);
      writer.publishIndexed(2);
      assertEquals(SelectionForm.INDEXED, chunk.state().selection().form());

      chunk.selectRange(30, 4);
      assertEquals(SelectionForm.ALL, chunk.state().selection().form());
      assertEquals(30, chunk.state().selection().start());
      assertEquals(4, chunk.state().count());
      chunk.close();
    }
  }

  @Tag("allocation")
  @Test
  @Timeout(120)
  void servingRangesAllocatesNothing() {
    MemoryMetrics metrics = new MemoryMetrics();
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics);
    try (MemoryScope scope = MemoryScope.create("range-budget", ScopeRole.WORKER)) {
      DataChunk chunk = DataChunk.create(CAPACITY, governor, scope);
      chunk.selectAll(CAPACITY);
      Runnable serveEveryNode =
          () -> {
            for (int start = 0; start + 2 <= CAPACITY; start += 2) {
              chunk.selectRange(start, 2);
            }
          };
      serveEveryNode.run();
      MemoryMetrics.Snapshot before = metrics.snapshot();
      AllocationBudget.assertAtMost("range serving", 0, serveEveryNode);
      MemoryMetrics.Snapshot after = metrics.snapshot();
      assertEquals(before.ownersAllocated(), after.ownersAllocated(), "no native allocation");
      assertEquals(before.arenasCreated(), after.arenasCreated(), "no arena creation");
      chunk.close();
    }
  }
}
