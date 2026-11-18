package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import org.junit.jupiter.api.Test;

/**
 * Limit and skip edits on a range selection {@code ALL(start, count)} keep the range form in O(1)
 * instead of writing the positions as {@code INDEXED} (change 135.1).
 */
class SelectionEditsRangeTest {

  private static final int CAPACITY = 2048;

  @Test
  void keepPrefixOfARangeStaysARange() {
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("keep", ScopeRole.WORKER)) {
      DataChunk chunk = DataChunk.create(CAPACITY, governor, scope);
      chunk.selectRange(100, 40);
      SelectionEdits.keepPrefix(chunk, 7);
      assertRange(chunk, 100, 7);
      chunk.close();
    }
  }

  @Test
  void dropPrefixOfARangeMovesItsStart() {
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("drop", ScopeRole.WORKER)) {
      DataChunk chunk = DataChunk.create(CAPACITY, governor, scope);
      chunk.selectRange(100, 40);
      SelectionEdits.dropPrefix(chunk, 15);
      assertRange(chunk, 115, 25);
      SelectionEdits.dropPrefix(chunk, 25);
      assertRange(chunk, 140, 0);
      chunk.close();
    }
  }

  @Test
  void aDenseAllPrefixIsUnchanged() {
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("dense", ScopeRole.WORKER)) {
      DataChunk chunk = DataChunk.create(CAPACITY, governor, scope);
      chunk.selectAll(64);
      SelectionEdits.keepPrefix(chunk, 10);
      assertRange(chunk, 0, 10);
      SelectionEdits.dropPrefix(chunk, 4);
      assertRange(chunk, 4, 6);
      chunk.close();
    }
  }

  private static void assertRange(DataChunk chunk, int start, int count) {
    SelectionVector selection = chunk.state().selection();
    assertEquals(SelectionForm.ALL, selection.form());
    assertEquals(start, selection.start());
    assertEquals(count, selection.selectedCount());
    assertEquals(count, chunk.state().count());
    chunk.state().validateForPublication();
  }
}
