package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;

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
}
