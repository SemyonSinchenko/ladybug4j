package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionCursor;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionWriter;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Round-trips of {@link SavedSelection}: the saved form, domain, and positions survive a rewrite of
 * the chunk's selection through its {@link SelectionWriter}. {@code ALL} saves without copying its
 * positions; a nonzero {@code ALL} start restores the equivalent {@code INDEXED} selection, because
 * every producer installs {@code ALL} at start 0 and the writer's reusable scratch is the only
 * allocation-free representation.
 */
class SavedSelectionTest {

  private static final int CAPACITY = 200;
  private static final int FULL = CAPACITY;

  private final MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());

  @Test
  void allAtStartZeroRoundTrips() {
    for (int count : new int[] {0, 8, FULL}) {
      try (MemoryScope scope = MemoryScope.create("all-zero", ScopeRole.WORKER)) {
        DataChunk chunk = DataChunk.create(CAPACITY, governor, scope);
        try {
          chunk.selectAll(count);
          roundTrip(chunk, SelectionForm.ALL, CAPACITY, ascending(0, count), null);
        } finally {
          chunk.close();
        }
      }
    }
  }

  @Test
  void allWithPositiveStartKeepsItsPositions() {
    for (int[] range : new int[][] {{3, 5}, {7, CAPACITY - 7}}) {
      int start = range[0];
      int count = range[1];
      try (MemoryScope scope = MemoryScope.create("all-start", ScopeRole.WORKER)) {
        DataChunk chunk = DataChunk.create(CAPACITY, governor, scope);
        SelectionVector caller = SelectionVector.all(start, count);
        try {
          chunk.setSelection(caller);
          chunk.setCount(count);
          // A nonzero ALL start cannot be reinstalled as ALL without an allocation, so the saved
          // selection restores the same positions as INDEXED over the saved domain.
          roundTrip(chunk, SelectionForm.INDEXED, start + count, ascending(start, count), caller);
        } finally {
          chunk.close();
          caller.close();
        }
      }
    }
  }

  @Test
  void indexedRoundTrips() {
    for (int[] positions : new int[][] {new int[0], {1, 3, 9, 100}, ascending(0, FULL)}) {
      try (MemoryScope scope = MemoryScope.create("indexed", ScopeRole.WORKER)) {
        DataChunk chunk = DataChunk.create(CAPACITY, governor, scope);
        SelectionVector caller = SelectionVector.indexed(positions, CAPACITY, governor, scope);
        try {
          chunk.setSelection(caller);
          chunk.setCount(positions.length);
          roundTrip(chunk, SelectionForm.INDEXED, CAPACITY, positions, caller);
        } finally {
          chunk.close();
          caller.close();
        }
      }
    }
  }

  @Test
  void bitmaskRoundTrips() {
    for (int[] positions : new int[][] {new int[0], {1, 3, 9, 100}, ascending(0, FULL)}) {
      try (MemoryScope scope = MemoryScope.create("bitmask", ScopeRole.WORKER)) {
        DataChunk chunk = DataChunk.create(CAPACITY, governor, scope);
        long[] words = new long[(CAPACITY + 63) >>> 6];
        for (int position : positions) {
          words[position >>> 6] |= 1L << (position & 63);
        }
        SelectionVector caller =
            SelectionVector.bitmask(words, positions.length, CAPACITY, governor, scope);
        try {
          chunk.setSelection(caller);
          chunk.setCount(positions.length);
          roundTrip(chunk, SelectionForm.BITMASK, CAPACITY, positions, caller);
        } finally {
          chunk.close();
          caller.close();
        }
      }
    }
  }

  @Test
  void positionRejectsAnIndexOutsideTheSavedSelection() {
    try (MemoryScope scope = MemoryScope.create("bounds", ScopeRole.WORKER)) {
      DataChunk chunk = DataChunk.create(CAPACITY, governor, scope);
      try {
        chunk.selectAll(3);
        SavedSelection saved = new SavedSelection(CAPACITY);
        saved.save(chunk);
        assertEquals(3, saved.selected());
        assertEquals(2, saved.position(2));
        assertThrows(IndexOutOfBoundsException.class, () -> saved.position(3));
        assertThrows(IndexOutOfBoundsException.class, () -> saved.position(-1));
      } finally {
        chunk.close();
      }
    }
  }

  @Test
  void aNegativeCapacityIsRejected() {
    assertThrows(IllegalArgumentException.class, () -> new SavedSelection(-1));
  }

  /**
   * Saves the chunk's selection, overwrites it through the writer with a different form, and
   * restores it. Asserts the saved positions, the restored form, domain, and positions, and that
   * the overwrite was really visible in between.
   */
  private static void roundTrip(
      DataChunk chunk,
      SelectionForm restoredForm,
      int restoredDomain,
      int[] expectedPositions,
      SelectionVector caller) {
    SavedSelection saved = new SavedSelection(CAPACITY);
    saved.save(chunk);
    assertEquals(expectedPositions.length, saved.selected());
    for (int i = 0; i < expectedPositions.length; i++) {
      assertEquals(expectedPositions[i], saved.position(i), "saved position " + i);
    }
    int[] overwritten = {4, 5, 6};
    publishIndexed(chunk, overwritten);
    assertEquals(SelectionForm.INDEXED, chunk.state().selection().form());
    assertEquals(3, chunk.state().selection().selectedCount());

    saved.restore(chunk);
    SelectionVector restored = chunk.state().selection();
    assertEquals(restoredForm, restored.form());
    assertEquals(restoredDomain, restored.domainCount());
    assertEquals(expectedPositions.length, restored.selectedCount());
    List<Integer> positions = positions(restored);
    for (int i = 0; i < expectedPositions.length; i++) {
      assertEquals(expectedPositions[i], positions.get(i), "restored position " + i);
    }
    if (caller != null) {
      // The caller-installed selection is never the state's own scratch after an overwrite.
      assertEquals(false, chunk.state().selection() == caller);
    }
  }

  /** Overwrites the chunk's selection with an INDEXED selection, through the reusable writer. */
  private static void publishIndexed(DataChunk chunk, int[] positions) {
    SelectionWriter writer = chunk.selectionWriter();
    MemorySegment out = writer.beginIndexed(chunk.capacity(), positions.length);
    for (int i = 0; i < positions.length; i++) {
      out.set(NativeLayouts.LE_INT, (long) i << 2, positions[i]);
    }
    writer.publishIndexed(positions.length);
  }

  private static List<Integer> positions(SelectionVector selection) {
    List<Integer> positions = new ArrayList<>();
    SelectionCursor cursor = new SelectionCursor();
    cursor.reset(selection);
    for (int position = cursor.next(); position >= 0; position = cursor.next()) {
      positions.add(position);
    }
    return positions;
  }

  private static int[] ascending(int start, int count) {
    int[] positions = new int[count];
    for (int i = 0; i < count; i++) {
      positions[i] = start + i;
    }
    return positions;
  }
}
