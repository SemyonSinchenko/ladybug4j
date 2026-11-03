package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import java.util.List;
import org.junit.jupiter.api.Test;

/** A local state's installed vectors share one validity owner (change 104.5 design D3). */
class VectorLayoutsInstallTest {

  @Test
  void installedNullableVectorsShareOneValidityOwner() {
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    try (MemoryScope chunkScope = MemoryScope.create("chunk", ScopeRole.WORKER);
        MemoryScope scope = MemoryScope.create("operator", ScopeRole.WORKER)) {
      DataChunk chunk = DataChunk.create(TestPlans.capacity(), governor, chunkScope);
      ValueVector[] vectors =
          VectorLayouts.install(
              chunk,
              List.of(
                  VectorLayout.internalId(true),
                  VectorLayout.fixedWidth(8, true),
                  VectorLayout.utf8(true)),
              governor,
              scope);
      // The internal-ID array pair, the INT64 values, the UTF-8 offsets and data, and one
      // validity group for all three: five owners instead of eight.
      assertEquals(5, scope.registeredOwners());
      for (int slot = 0; slot < vectors.length; slot++) {
        assertSame(vectors[slot], chunk.vector(slot));
      }
      chunk.close();
    }
    assertEquals(0, governor.metrics().snapshot().currentBytes());
  }
}
