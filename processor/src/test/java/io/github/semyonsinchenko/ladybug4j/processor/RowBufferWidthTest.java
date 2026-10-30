package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * A fixed width other than 1, 2, 4, 8, or 16 bytes fails naming the width, never copies one byte.
 */
class RowBufferWidthTest {

  @Test
  void anUnsupportedFixedWidthFailsNamingTheWidth() {
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    VectorLayout layout = VectorLayout.fixedWidth(12, false);
    try (MemoryScope scope = MemoryScope.create("row-buffer-width", ScopeRole.QUERY)) {
      DataChunkState state = DataChunkState.create(4, governor, scope);
      ValueVector vector = ValueVector.allocate(layout, 4, state, governor, scope);
      RowBuffer buffer = new RowBuffer(List.of(layout), governor, scope);
      try {
        vector.setBaseAndCount(0, 2);
        VectorView view = vector.view();
        IllegalStateException failure =
            assertThrows(
                IllegalStateException.class,
                () ->
                    buffer.append(new VectorView[] {view}, new int[] {0}, new int[][] {{0, 1}}, 2));
        assertEquals("unsupported fixed width 12", failure.getMessage());
      } finally {
        buffer.close();
        vector.close();
        state.close();
      }
    }
    assertEquals(0, governor.outstandingBytes());
  }
}
