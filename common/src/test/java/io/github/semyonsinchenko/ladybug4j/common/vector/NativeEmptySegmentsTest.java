package io.github.semyonsinchenko.ladybug4j.common.vector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.TestVectors;
import java.lang.foreign.MemorySegment;
import org.junit.jupiter.api.Test;

/**
 * Change 124.9 "Empty views are native": absent and zero-length components of vector and selection
 * views are native segments of length zero, so kernel call sites never see a heap segment.
 */
class NativeEmptySegmentsTest {

  private final MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());

  @Test
  void anEmptyVectorExposesOnlyNativeSegments() {
    try (MemoryScope scope = MemoryScope.create("empty", ScopeRole.WORKER)) {
      DataChunk chunk = DataChunk.create(4, governor, scope);
      ValueVector vector =
          ValueVector.allocate(VectorLayout.fixedWidth(8, true), 4, chunk.state(), governor, scope);
      chunk.setVector(0, vector);
      vector.setBaseAndCount(0, 0);
      VectorView view = vector.view();
      for (MemorySegment segment :
          new MemorySegment[] {
            view.data(), view.validity(), view.offsets(), view.tableIds(), view.idOffsets()
          }) {
        assertTrue(segment.isNative(), segment.toString());
      }
      assertEquals(0, view.offsets().byteSize());
      chunk.close();
    }
  }

  @Test
  void anEmptySelectionExposesANativeSegment() {
    try (MemoryScope scope = MemoryScope.create("empty", ScopeRole.WORKER)) {
      SelectionVector indexed =
          TestVectors.selection(SelectionForm.INDEXED, new int[0], 0, governor, scope);
      assertTrue(indexed.positionsSegment().isNative());
      indexed.close();
    }
  }
}
