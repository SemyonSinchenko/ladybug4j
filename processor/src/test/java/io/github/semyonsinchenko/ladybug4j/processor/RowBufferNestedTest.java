package io.github.semyonsinchenko.ladybug4j.processor;

import static io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues.list;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryLimitExceededException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.NestedVectors;
import io.github.semyonsinchenko.ladybug4j.processor.result.RowBuffer;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Nested row-buffer columns beside scalar ones: selected append across growth, range copy, gather
 * in a different order with repeats, the sort compaction move, canonical base-zero output offsets,
 * descendant copy counts, out-of-range rows, memory denial, and cleanup. The scalar byte layouts
 * stay pinned by {@code HashTableStoredRowBytesTest} and the other row-buffer tests.
 */
class RowBufferNestedTest {

  private static final int BATCH = 1500;

  private final MemoryGovernor governor = new MemoryGovernor(1L << 32, new MemoryMetrics());

  /** {@code count} values cycling through the distinct values of {@code type} and a null. */
  private static List<Object> values(LogicalType type, int count, int shift) {
    List<Object> distinct = new ArrayList<>(NestedKeyTypes.distinctValues(type));
    distinct.add(null);
    List<Object> values = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      values.add(distinct.get((i + shift) % distinct.size()));
    }
    return values;
  }

  private static List<Object> normalized(List<Object> values) {
    List<Object> out = new ArrayList<>();
    for (Object value : values) {
      out.add(NestedKeyTypes.normalized(value));
    }
    return out;
  }

  @Test
  @Timeout(300)
  void nestedColumnsAppendCopyGatherAndMoveEveryForm() {
    for (LogicalType type : NestedKeyTypes.ALL) {
      long baseline = governor.outstandingBytes();
      VectorLayout layout = NestedVectors.layoutOf(type);
      VectorLayout scalar = VectorLayout.fixedWidth(8, true);
      try (MemoryScope scope = MemoryScope.create("row-buffer-nested", ScopeRole.QUERY)) {
        DataChunkState state = DataChunkState.create(BATCH, governor, scope);
        List<Object> first = values(type, BATCH, 0);
        List<Object> second = values(type, BATCH, 3);
        ValueVector firstVector = NestedTestValues.vector(type, first, state, governor, scope);
        ValueVector secondVector = NestedTestValues.vector(type, second, state, governor, scope);
        ValueVector numbers = ValueVector.allocate(scalar, BATCH, state, governor, scope);
        VectorView numberView = numbers.openWriteView(0, BATCH);
        for (int i = 0; i < BATCH; i++) {
          numberView.setLong(i, i);
        }
        numbers.setBaseAndCount(0, BATCH);
        List<Object> expected = new ArrayList<>(first);
        int[] all = new int[BATCH];
        int[] odd = new int[BATCH / 2];
        for (int i = 0; i < BATCH; i++) {
          all[i] = i;
        }
        for (int i = 0; i < odd.length; i++) {
          odd[i] = 2 * i + 1;
          expected.add(second.get(2 * i + 1));
        }
        try (RowBuffer buffer =
            new RowBuffer(
                List.of(scalar, layout), governor, scope, Limits.DEFAULT_VECTOR_CAPACITY)) {
          buffer.append(
              new VectorView[] {numbers.view(), firstVector.view()},
              new int[] {0, 0},
              new int[][] {all},
              BATCH);
          // The second, selected batch crosses the first allocation of 2 048 rows.
          long copiedBefore = buffer.copiedBytes();
          buffer.append(
              new VectorView[] {numbers.view(), secondVector.view()},
              new int[] {0, 1},
              new int[][] {odd, odd},
              odd.length);
          assertTrue(buffer.copiedBytes() - copiedBefore > 8L * odd.length, "descendant bytes");
          int rows = (int) buffer.rows();
          assertEquals(BATCH + odd.length, rows);
          assertEquals(
              normalized(expected),
              normalized(NestedTestValues.readAll(buffer.nestedStore(1).storeView())),
              type + " stored");
          for (int row = 0; row < rows; row++) {
            assertEquals(expected.get(row) == null, buffer.isNull(row, 1), type + " row " + row);
          }
          assertTrue(buffer.allocatedBytes() > buffer.nestedStore(1).allocatedTreeBytes());

          // A range copy produces canonical base-zero storage.
          int start = BATCH - 7;
          int count = 300;
          try (ValueVector range = ValueVector.allocate(layout, BATCH, state, governor, scope);
              ValueVector rangeNumbers =
                  ValueVector.allocate(scalar, BATCH, state, governor, scope)) {
            long copiedMetric = governor.metrics().snapshot().resultCopyBytes();
            long copied = buffer.copyRows(start, count, new ValueVector[] {rangeNumbers, range});
            range.setBaseAndCount(0, count);
            assertEquals(copied, governor.metrics().snapshot().resultCopyBytes() - copiedMetric);
            assertEquals(
                normalized(expected.subList(start, start + count)),
                normalized(NestedTestValues.readAll(range.view())),
                type + " range");
            if (layout.form() == VectorLayout.Form.LIST) {
              assertEquals(0, range.view().listStart(0), type + ": canonical offsets start at 0");
            }
          }

          // A gather in another order, with repeats, in two calls at ascending output rows.
          long[] picks = new long[400];
          List<Object> picked = new ArrayList<>();
          for (int i = 0; i < picks.length; i++) {
            picks[i] = (rows - 1 - (i * 37L) % rows);
            picked.add(expected.get((int) picks[i]));
          }
          try (ValueVector gathered = ValueVector.allocate(layout, BATCH, state, governor, scope);
              ValueVector gatheredNumbers =
                  ValueVector.allocate(scalar, BATCH, state, governor, scope)) {
            ValueVector[] outs = {gatheredNumbers, gathered};
            long copied = buffer.copyRows(picks, 0, 150, outs, 0);
            copied += buffer.copyRows(picks, 150, picks.length - 150, outs, 150);
            assertTrue(copied > 0);
            gathered.setBaseAndCount(0, picks.length);
            assertEquals(
                normalized(picked),
                normalized(NestedTestValues.readAll(gathered.view())),
                type + " gather");
          }

          // The sort compaction moves stored rows into another buffer through the same operations.
          try (RowBuffer moved =
              new RowBuffer(
                  List.of(scalar, layout), governor, scope, Limits.DEFAULT_VECTOR_CAPACITY)) {
            moved.appendRows(buffer, picks, picks.length);
            assertEquals(
                normalized(picked),
                normalized(NestedTestValues.readAll(moved.nestedStore(1).storeView())),
                type + " moved");
          }

          // A stored row outside the buffer fails before any byte is copied.
          try (ValueVector out = ValueVector.allocate(layout, BATCH, state, governor, scope)) {
            RowBuffer nestedOnly = buffer;
            assertThrows(
                IndexOutOfBoundsException.class,
                () ->
                    nestedOnly
                        .nestedValues(1)
                        .gather(nestedOnly.nestedStore(1), new long[] {rows}, 0, 1, out, 0));
          }
        } finally {
          firstVector.close();
          secondVector.close();
          numbers.close();
          state.close();
        }
      }
      assertEquals(baseline, governor.outstandingBytes(), type + ": every byte returns");
    }
  }

  @Test
  void deniedNestedStoreGrowthFailsAndClosingReturnsEveryByte() {
    MemoryGovernor small = new MemoryGovernor(4L << 20, new MemoryMetrics());
    LogicalType type = NestedKeyTypes.LIST_INT64;
    VectorLayout layout = NestedVectors.layoutOf(type);
    try (MemoryScope scope = MemoryScope.create("row-buffer-nested-denial", ScopeRole.QUERY)) {
      DataChunkState state = DataChunkState.create(16, small, scope);
      List<Object> values = new ArrayList<>();
      for (int i = 0; i < 16; i++) {
        Object[] elements = new Object[256];
        for (int e = 0; e < elements.length; e++) {
          elements[e] = (long) (i * 1000 + e);
        }
        values.add(list(elements));
      }
      ValueVector vector = NestedTestValues.vector(type, values, state, small, scope);
      int[] all = new int[16];
      for (int i = 0; i < all.length; i++) {
        all[i] = i;
      }
      long before = small.outstandingBytes();
      MemoryLimitExceededException denied = null;
      RowBuffer buffer =
          new RowBuffer(List.of(layout), small, scope, Limits.DEFAULT_VECTOR_CAPACITY);
      try {
        for (int batch = 0; batch < 10_000 && denied == null; batch++) {
          try {
            buffer.append(new VectorView[] {vector.view()}, new int[] {0}, new int[][] {all}, 16);
          } catch (MemoryLimitExceededException failure) {
            denied = failure;
          }
        }
      } finally {
        buffer.close();
      }
      assertNotEquals(null, denied, "the nested store growth is denied");
      assertEquals(before, small.outstandingBytes(), "closing the buffer returns its bytes");
      vector.close();
      state.close();
    }
    assertEquals(0, small.outstandingBytes());
  }
}
