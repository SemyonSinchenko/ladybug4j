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
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * Appended validity bits: runs from a view without nulls and from a nullable view, with repeated
 * positions (a tuple stored once per multiplicity), appended at offsets inside a byte and a word,
 * keep every row's validity, and leave the bits of rows not yet appended clear.
 */
class RowBufferValidityTest {

  private static final VectorLayout LONGS = VectorLayout.fixedWidth(8, true);
  private static final int INPUT_ROWS = 100;

  @Test
  void runsFromViewsWithAndWithoutNullsKeepEveryRowsValidity() {
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("row-buffer-validity", ScopeRole.QUERY)) {
      DataChunkState state = DataChunkState.create(Limits.DEFAULT_VECTOR_CAPACITY, governor, scope);
      ValueVector nullable =
          ValueVector.allocate(LONGS, Limits.DEFAULT_VECTOR_CAPACITY, state, governor, scope);
      ValueVector dense =
          ValueVector.allocate(LONGS, Limits.DEFAULT_VECTOR_CAPACITY, state, governor, scope);
      ValueVector output =
          ValueVector.allocate(LONGS, Limits.DEFAULT_VECTOR_CAPACITY, state, governor, scope);
      RowBuffer buffer =
          new RowBuffer(List.of(LONGS), governor, scope, Limits.DEFAULT_VECTOR_CAPACITY);
      try {
        nullable.setBaseAndCount(0, INPUT_ROWS);
        dense.setBaseAndCount(0, INPUT_ROWS);
        VectorView nullWrite = nullable.openWriteView(0, INPUT_ROWS);
        VectorView denseWrite = dense.openWriteView(0, INPUT_ROWS);
        for (int row = 0; row < INPUT_ROWS; row++) {
          if (row % 3 == 0) {
            nullWrite.setNull(row);
          } else {
            nullWrite.setValid(row);
            nullWrite.setLong(row, row);
          }
          denseWrite.setValid(row);
          denseWrite.setLong(row, 1000 + row);
        }
        Random random = new Random(94);
        List<Boolean> expected = new ArrayList<>();
        int[][] positions = new int[1][INPUT_ROWS * 4];
        for (int append = 0; append < 40; append++) {
          boolean fromNullable = random.nextBoolean();
          int count = 1 + random.nextInt(70);
          // Runs of one repeated position model a tuple stored once per multiplicity.
          int position = random.nextInt(INPUT_ROWS);
          for (int i = 0; i < count; i++) {
            if (random.nextInt(4) == 0) {
              position = random.nextInt(INPUT_ROWS);
            }
            positions[0][i] = position;
            expected.add(!fromNullable || position % 3 != 0);
          }
          VectorView view = fromNullable ? nullable.view() : dense.view();
          buffer.append(new VectorView[] {view}, new int[] {0}, positions, count);
        }
        assertEquals(expected.size(), buffer.rows());
        for (int row = 0; row < expected.size(); row++) {
          assertEquals(!expected.get(row), buffer.isNull(row, 0), "row " + row);
        }
        int count = (int) buffer.rows();
        output.setBaseAndCount(0, count);
        buffer.copyRows(0, count, new ValueVector[] {output});
        VectorView read = output.view();
        for (int row = 0; row < count; row++) {
          assertEquals(expected.get(row), read.isValid(row), "copied row " + row);
        }
      } finally {
        buffer.close();
        nullable.close();
        dense.close();
        output.close();
        state.close();
      }
    }
    assertEquals(0, governor.outstandingBytes());
  }
}
