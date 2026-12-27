package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ListWriter;
import io.github.semyonsinchenko.ladybug4j.processor.result.RowBuffer;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * A one-column hash-table row buffer as the element store of a {@code COLLECT} over nested values:
 * appended and copied elements read back whole, and appending one element per collected value
 * allocates no heap per element.
 */
class RowBufferElementStoreTest {

  private static final VectorLayout LIST =
      VectorLayout.list(VectorLayout.fixedWidth(8, true), true);
  private static final int ROWS = 64;

  /** {@code ROWS} lists, list {@code r} holding {@code r % 4} integers from {@code r}. */
  private static ValueVector lists(
      DataChunkState state, MemoryGovernor governor, MemoryScope scope) {
    ValueVector vector = ValueVector.allocate(LIST, ROWS, state, governor, scope);
    vector.setBaseAndCount(0, ROWS);
    try (ListWriter writer = new ListWriter(LIST, governor)) {
      writer.bind(vector);
      for (int row = 0; row < ROWS; row++) {
        writer.begin(row);
        writer.appendIntegerSequence(row, 1, row % 4);
        writer.end(row);
      }
      writer.finish();
    }
    return vector;
  }

  private static List<Long> element(VectorView view, int row) {
    List<Long> values = new ArrayList<>();
    VectorView child = view.child(0);
    for (int i = view.listStart(row); i < view.listEnd(row); i++) {
      values.add(child.getLong(i));
    }
    return values;
  }

  @Test
  void appendedAndCopiedElementsReadBackWhole() {
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("element-store", ScopeRole.QUERY)) {
      DataChunkState state = DataChunkState.create(ROWS, governor, scope);
      ValueVector input = lists(state, governor, scope);
      RowBuffer store = RowBuffer.forHashTable(List.of(LIST), governor, scope, 2);
      RowBuffer other = RowBuffer.forHashTable(List.of(LIST), governor, scope, 2);
      try {
        VectorView view = input.view();
        for (int row = 0; row < ROWS; row++) {
          assertEquals(row, store.appendElement(view, row));
        }
        assertEquals(0, other.copyElement(store, 7));
        assertEquals(1, other.copyElement(store, 2));
        for (int row = 0; row < ROWS; row++) {
          assertEquals(element(view, row), element(store.elementView(), row), "row " + row);
        }
        assertEquals(List.of(7L, 8L, 9L), element(other.elementView(), 0));
        assertEquals(List.of(2L, 3L), element(other.elementView(), 1));
      } finally {
        other.close();
        store.close();
        input.close();
        state.close();
      }
    }
  }

  @Tag("allocation")
  @Test
  void appendingAnElementAllocatesNoHeapPerElement() {
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("element-store-allocation", ScopeRole.QUERY)) {
      DataChunkState state = DataChunkState.create(ROWS, governor, scope);
      ValueVector input = lists(state, governor, scope);
      // A large first capacity: growth is rare, so the measure is the per-element path.
      RowBuffer store = RowBuffer.forHashTable(List.of(LIST), governor, scope, 1 << 22);
      try {
        VectorView view = input.view();
        long[] measured = new long[2];
        int[] counts = {4, ROWS};
        for (int c = 0; c < counts.length; c++) {
          int count = counts[c];
          measured[c] =
              AllocationBudget.bytesPerIteration(
                  20,
                  200,
                  () -> {
                    for (int row = 0; row < count; row++) {
                      store.appendElement(view, row);
                    }
                  });
        }
        assertTrue(
            measured[1] - measured[0] <= 64,
            "element appends allocate per element: "
                + measured[0]
                + " bytes for 4 elements, "
                + measured[1]
                + " for "
                + ROWS);
      } finally {
        store.close();
        input.close();
        state.close();
      }
    }
  }
}
