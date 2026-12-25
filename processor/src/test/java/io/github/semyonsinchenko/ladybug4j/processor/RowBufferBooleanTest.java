package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.processor.result.RowBuffer;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Hash-table row buffers store Booleans bit-packed; result-collector row buffers keep one byte per
 * Boolean. Both round-trip values and nulls through append and {@code copyRows}.
 */
class RowBufferBooleanTest {

  private static final VectorLayout BOOLS = VectorLayout.booleanLayout(true);
  private static final int ROWS = 150;

  private static Boolean valueOf(int row) {
    return row % 5 == 0 ? null : (row * 7) % 3 == 1;
  }

  @Test
  void packedBooleansRoundTripAcrossByteBoundariesAndAnUnalignedStart() {
    check(true);
  }

  @Test
  void resultCollectorBooleansStayOneBytePerRow() {
    check(false);
  }

  private void check(boolean packed) {
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("row-buffer-bool", ScopeRole.QUERY)) {
      DataChunkState state = DataChunkState.create(ROWS, governor, scope);
      ValueVector input = ValueVector.allocate(BOOLS, ROWS, state, governor, scope);
      ValueVector output = ValueVector.allocate(BOOLS, ROWS, state, governor, scope);
      RowBuffer buffer =
          packed
              ? RowBuffer.forHashTable(List.of(BOOLS), governor, scope, 16)
              : new RowBuffer(List.of(BOOLS), governor, scope, Limits.DEFAULT_VECTOR_CAPACITY);
      try {
        input.setBaseAndCount(0, ROWS);
        VectorView write = input.openWriteView(0, ROWS);
        for (int row = 0; row < ROWS; row++) {
          Boolean value = valueOf(row);
          if (value == null) {
            write.setNull(row);
          } else {
            write.setValid(row);
            write.setBoolean(row, value);
          }
        }
        // Appends of 3, 61, and 86 rows: each later append starts inside a byte and a word, and
        // a 16-row first allocation of the packed buffer grows twice on the way.
        int[][] positions = new int[1][ROWS];
        int done = 0;
        for (int count : new int[] {3, 61, 86}) {
          for (int i = 0; i < count; i++) {
            positions[0][i] = done + i;
          }
          buffer.append(new VectorView[] {input.view()}, new int[] {0}, positions, count);
          done += count;
        }
        assertEquals(ROWS, buffer.rows());
        long valueBytes = buffer.segment(0, RowBuffer.Part.VALUES).byteSize();
        if (packed) {
          assertEquals(256 / 8, valueBytes, "one bit per row of the 256-row capacity");
        } else {
          assertEquals(2048, valueBytes, "one byte per row of the default capacity");
        }
        for (long row = 0; row < ROWS; row++) {
          Boolean value = valueOf((int) row);
          assertEquals(value == null, buffer.isNull(row, 0), "row " + row);
          if (value != null) {
            assertEquals(value, buffer.booleanAt(row, 0), "row " + row);
            assertEquals(value ? 1 : 0, buffer.getFixed(row, 0));
          }
        }
        // copyRows from an unaligned start, across bytes and a word boundary.
        int start = 13;
        int count = 120;
        output.setBaseAndCount(0, count);
        buffer.copyRows(start, count, new ValueVector[] {output});
        VectorView read = output.view();
        for (int i = 0; i < count; i++) {
          Boolean value = valueOf(start + i);
          assertEquals(value == null, !read.isValid(i), "copied row " + i);
          if (value != null) {
            assertEquals(value, read.getBoolean(i), "copied row " + i);
          }
        }
      } finally {
        buffer.close();
        input.close();
        output.close();
        state.close();
      }
    }
    assertEquals(0, governor.outstandingBytes());
  }
}
