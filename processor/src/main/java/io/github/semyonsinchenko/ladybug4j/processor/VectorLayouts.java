package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.TypeAdmission;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.NestedVectors;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import java.util.List;

/** The execution vector layout of a logical type, matching the storage decoders' layouts. */
final class VectorLayouts {

  private VectorLayouts() {}

  /**
   * The layout of a complete type: the structural layout of a query-admitted {@code LIST} or {@code
   * ARRAY}, the scalar layout otherwise, or an unsupported layout naming the type when queries
   * cannot hold it.
   */
  static VectorLayout of(LogicalType type) {
    if (type.id() == LogicalTypeId.LIST || type.id() == LogicalTypeId.ARRAY) {
      return TypeAdmission.isQueryAdmitted(type)
          ? NestedVectors.layoutOf(type)
          : VectorLayout.unsupported(type.toString());
    }
    if (type.extraTypeInfo() != LogicalType.None.NONE) {
      return VectorLayout.unsupported(type.toString());
    }
    return of(type.id());
  }

  /** The layout, or an unsupported layout naming the type when execution cannot hold it. */
  static VectorLayout of(LogicalTypeId type) {
    if (type.physicalType() == null) {
      return VectorLayout.unsupported(type.name());
    }
    VectorLayout layout = VectorLayout.forPhysicalType(type.physicalType());
    return layout.form() == VectorLayout.Form.UNSUPPORTED
        ? VectorLayout.unsupported(type.name())
        : layout;
  }

  /**
   * Allocates one vector per layout into slots {@code [0, layouts.size())} of {@code chunk}, which
   * then owns them, through {@link ValueVector#allocateAll}, so their validity bitmaps can share
   * one owner. A vector the chunk rejects is closed before the failure propagates, together with
   * every vector not yet installed, so none outlives its operator unowned.
   */
  static ValueVector[] install(
      DataChunk chunk, List<VectorLayout> layouts, MemoryGovernor governor, MemoryScope scope) {
    ValueVector[] vectors =
        ValueVector.allocateAll(layouts, chunk.capacity(), chunk.state(), governor, scope);
    for (int slot = 0; slot < vectors.length; slot++) {
      try {
        chunk.setVector(slot, vectors[slot]);
      } catch (RuntimeException | Error failure) {
        for (int rest = slot; rest < vectors.length; rest++) {
          vectors[rest].close();
        }
        throw failure;
      }
    }
    return vectors;
  }
}
