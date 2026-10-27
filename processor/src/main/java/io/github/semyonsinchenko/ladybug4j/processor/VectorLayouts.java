package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import java.util.List;

/** The execution vector layout of a logical type, matching the storage decoders' layouts. */
final class VectorLayouts {

  private VectorLayouts() {}

  /** The layout, or an unsupported layout naming the type when execution cannot hold it. */
  static VectorLayout of(LogicalTypeId type) {
    if (type == LogicalTypeId.INTERNAL_ID) {
      return VectorLayout.internalId();
    }
    if (type.physicalType() == null) {
      return VectorLayout.unsupported(type.name());
    }
    return switch (type.physicalType()) {
      case BOOL -> VectorLayout.booleanLayout(true);
      case INT64, UINT64, DOUBLE -> VectorLayout.fixedWidth(8, true);
      case INT32, UINT32, FLOAT -> VectorLayout.fixedWidth(4, true);
      case INT16, UINT16 -> VectorLayout.fixedWidth(2, true);
      case INT8, UINT8 -> VectorLayout.fixedWidth(1, true);
      case STRING -> VectorLayout.utf8(true);
      case INTERNAL_ID -> VectorLayout.internalId();
      default -> VectorLayout.unsupported(type.name());
    };
  }

  /**
   * Allocates one vector per layout into slots {@code [0, layouts.size())} of {@code chunk}, which
   * then owns them. A vector the chunk rejects is closed before the failure propagates, so it never
   * outlives its operator unowned.
   */
  static ValueVector[] install(
      DataChunk chunk, List<VectorLayout> layouts, MemoryGovernor governor, MemoryScope scope) {
    ValueVector[] vectors = new ValueVector[layouts.size()];
    for (int slot = 0; slot < vectors.length; slot++) {
      ValueVector vector =
          ValueVector.allocate(layouts.get(slot), chunk.capacity(), chunk.state(), governor, scope);
      try {
        chunk.setVector(slot, vector);
      } catch (RuntimeException | Error failure) {
        vector.close();
        throw failure;
      }
      vectors[slot] = vector;
    }
    return vectors;
  }
}
