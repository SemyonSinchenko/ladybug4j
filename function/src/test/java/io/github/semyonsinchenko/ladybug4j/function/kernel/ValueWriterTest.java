package io.github.semyonsinchenko.ladybug4j.function.kernel;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import org.junit.jupiter.api.Test;

/**
 * Copies into layouts without a validity bitmap: a list lambda captures a non-nullable internal-ID
 * column of its input (found by change 150's differential test), and a copied valid value then has
 * no validity bit to set.
 */
class ValueWriterTest {

  @Test
  void copiesIntoANonNullableInternalIdLayout() {
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("value writer", ScopeRole.WORKER);
        DataChunk chunk = DataChunk.create(4, governor, scope);
        ValueWriter writer = new ValueWriter(VectorLayout.internalId(false), 4, governor)) {
      ValueVector source =
          ValueVector.allocate(VectorLayout.internalId(false), 4, chunk.state(), governor, scope);
      ValueVector target =
          ValueVector.allocate(VectorLayout.internalId(false), 4, chunk.state(), governor, scope);
      chunk.setVector(0, source);
      chunk.setVector(1, target);
      chunk.reset(2);
      source.openWriteView(0, 2).setId(0, 3, 7);
      source.openWriteView(0, 2).setId(1, 3, 9);
      writer.bind(target);
      writer.copy(source.view(), 1, 0);
      writer.copy(source.view(), 0, 1);
      writer.finish();
      assertEquals(9, target.offsetAt(0));
      assertEquals(7, target.offsetAt(1));
      assertEquals(3, target.tableIdAt(1));
    } finally {
      governor.close();
    }
  }
}
