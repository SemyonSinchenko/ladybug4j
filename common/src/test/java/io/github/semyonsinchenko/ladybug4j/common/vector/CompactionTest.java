package io.github.semyonsinchenko.ladybug4j.common.vector;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.Compaction;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.Validity;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/**
 * Explicit compaction over every selection form: selected values and validity land densely in
 * selection order, runs and isolated rows alike, and the copy is counted in the compaction metrics.
 */
class CompactionTest {

  private static final int CAPACITY = 200;
  private static final int ROWS = 150;

  /** Runs, isolated rows, word boundaries, and the last row. */
  private static final int[] SPARSE =
      IntStream.concat(
              IntStream.of(0, 1, 2, 3, 9, 62, 63, 64, 65, 100),
              IntStream.range(120, ROWS).filter(i -> i % 3 != 0))
          .toArray();

  private final MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
  private final List<AutoCloseable> opened = new ArrayList<>();

  @Test
  void fixedWidthValuesAndNullsCompactForEveryForm() throws Exception {
    try (MemoryScope scope = MemoryScope.create("compact-fixed", ScopeRole.WORKER)) {
      ValueVector source = allocate(VectorLayout.fixedWidth(8, true), scope);
      for (int row = 0; row < ROWS; row++) {
        source.setLong(row, row * 1_000_003L);
        if (row % 11 == 2) {
          source.setNull(row);
        }
      }
      source.setBaseAndCount(0, ROWS);
      for (SelectionForm form : SelectionForm.values()) {
        int[] selected = selected(form);
        try (SelectionVector selection = selection(form, scope)) {
          ValueVector target = allocate(VectorLayout.fixedWidth(8, true), scope);
          MemoryMetrics.Snapshot before = governor.metrics().snapshot();
          assertEquals(
              selected.length, Compaction.compact(source, selection, target, governor.metrics()));
          assertCounted(before, selected.length, 8L * selected.length);
          assertEquals(selected.length, target.count());
          for (int i = 0; i < selected.length; i++) {
            assertEquals(source.isNull(selected[i]), target.isNull(i), form + " row " + i);
            assertEquals(source.getLong(selected[i]), target.getLong(i), form + " row " + i);
          }
          assertTrue(target.mayHaveNulls(), "a source that may have nulls copies validity");
        }
      }
      closeOpened();
    }
  }

  @Test
  void nullFreeSourcesKeepTheTargetFastPath() throws Exception {
    try (MemoryScope scope = MemoryScope.create("compact-no-nulls", ScopeRole.WORKER)) {
      ValueVector source = allocate(VectorLayout.fixedWidth(4, true), scope);
      for (int row = 0; row < ROWS; row++) {
        source.setInt(row, -row);
      }
      source.setBaseAndCount(0, ROWS);
      try (SelectionVector selection = selection(SelectionForm.BITMASK, scope)) {
        ValueVector target = allocate(VectorLayout.fixedWidth(4, true), scope);
        Compaction.compact(source, selection, target, governor.metrics());
        assertFalse(target.mayHaveNulls());
        VectorView view = target.view();
        assertTrue(Validity.allValid(view.validity(), 0, view.count()));
        assertEquals(-SPARSE[5], target.getInt(5));
      }
      closeOpened();
    }
  }

  @Test
  void internalIdsCompactBothComponentsForEveryForm() throws Exception {
    try (MemoryScope scope = MemoryScope.create("compact-ids", ScopeRole.WORKER)) {
      ValueVector source = allocate(VectorLayout.internalId(), scope);
      for (int row = 0; row < ROWS; row++) {
        source.setId(row, new InternalId(row % 4, 10_000L + row));
      }
      source.setBaseAndCount(0, ROWS);
      for (SelectionForm form : SelectionForm.values()) {
        int[] selected = selected(form);
        try (SelectionVector selection = selection(form, scope)) {
          ValueVector target = allocate(VectorLayout.internalId(), scope);
          MemoryMetrics.Snapshot before = governor.metrics().snapshot();
          Compaction.compact(source, selection, target, governor.metrics());
          assertCounted(before, selected.length, 16L * selected.length);
          for (int i = 0; i < selected.length; i++) {
            assertEquals(source.tableIdAt(selected[i]), target.tableIdAt(i), form + " row " + i);
            assertEquals(source.offsetAt(selected[i]), target.offsetAt(i), form + " row " + i);
          }
        }
      }
      closeOpened();
    }
  }

  @Test
  void utf8ValuesCompactForEveryForm() throws Exception {
    try (MemoryScope scope = MemoryScope.create("compact-utf8", ScopeRole.WORKER)) {
      ValueVector source = allocate(VectorLayout.utf8(true), scope);
      for (int row = 0; row < ROWS; row++) {
        source.appendUtf8(row, value(row).getBytes(StandardCharsets.UTF_8));
        if (row % 13 == 4) {
          source.setNull(row);
        }
      }
      source.setBaseAndCount(0, ROWS);
      for (SelectionForm form : SelectionForm.values()) {
        int[] selected = selected(form);
        try (SelectionVector selection = selection(form, scope)) {
          ValueVector target = allocate(VectorLayout.utf8(true), scope);
          MemoryMetrics.Snapshot before = governor.metrics().snapshot();
          Compaction.compact(source, selection, target, governor.metrics());
          long bytes = 0;
          for (int row : selected) {
            bytes += value(row).getBytes(StandardCharsets.UTF_8).length;
          }
          // Null rows keep their stored bytes, so they are copied and counted as well.
          assertCounted(before, selected.length, bytes);
          for (int i = 0; i < selected.length; i++) {
            assertEquals(source.isNull(selected[i]), target.isNull(i), form + " row " + i);
            assertArrayEquals(
                source.utf8Bytes(selected[i]).toArray(ValueLayout.JAVA_BYTE),
                target.utf8Bytes(i).toArray(ValueLayout.JAVA_BYTE),
                form + " row " + i);
          }
        }
      }
      closeOpened();
    }
  }

  @Test
  void selectionsPastTheSourceRowsAreRejected() throws Exception {
    try (MemoryScope scope = MemoryScope.create("compact-reject", ScopeRole.WORKER)) {
      ValueVector source = allocate(VectorLayout.fixedWidth(8, false), scope);
      source.setBaseAndCount(0, 10);
      ValueVector target = allocate(VectorLayout.fixedWidth(8, false), scope);
      try (SelectionVector past = SelectionVector.indexed(new int[] {2, 10}, 20, governor, scope)) {
        assertThrows(
            IllegalArgumentException.class,
            () -> Compaction.compact(source, past, target, governor.metrics()));
      }
      assertThrows(
          IllegalArgumentException.class,
          () -> Compaction.compact(source, SelectionVector.all(5, 6), target, governor.metrics()));
      assertEquals(0, governor.metrics().snapshot().compactions());
      closeOpened();
    }
  }

  private static String value(int row) {
    return "v" + row + "é".repeat(row % 4);
  }

  private void assertCounted(MemoryMetrics.Snapshot before, long rows, long bytes) {
    MemoryMetrics.Snapshot after = governor.metrics().snapshot();
    assertEquals(before.compactions() + 1, after.compactions());
    assertEquals(before.compactedRows() + rows, after.compactedRows());
    assertEquals(before.compactedBytes() + bytes, after.compactedBytes());
  }

  private static int[] selected(SelectionForm form) {
    return form == SelectionForm.ALL ? IntStream.range(7, 7 + 100).toArray() : SPARSE;
  }

  private SelectionVector selection(SelectionForm form, MemoryScope scope) {
    return switch (form) {
      case ALL -> SelectionVector.all(7, 100);
      case INDEXED -> SelectionVector.indexed(SPARSE, ROWS, governor, scope);
      case BITMASK -> {
        long[] words = new long[(ROWS + 63) >>> 6];
        for (int row : SPARSE) {
          words[row >>> 6] |= 1L << (row & 63);
        }
        yield SelectionVector.bitmask(words, SPARSE.length, ROWS, governor, scope);
      }
    };
  }

  private ValueVector allocate(VectorLayout layout, MemoryScope scope) {
    DataChunkState state = DataChunkState.create(CAPACITY, governor, scope);
    ValueVector vector = ValueVector.allocate(layout, CAPACITY, state, governor, scope);
    opened.add(state::close);
    opened.add(vector);
    return vector;
  }

  private void closeOpened() throws Exception {
    for (int i = opened.size() - 1; i >= 0; i--) {
      opened.get(i).close();
    }
    opened.clear();
  }
}
