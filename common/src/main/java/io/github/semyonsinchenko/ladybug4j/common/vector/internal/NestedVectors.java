package io.github.semyonsinchenko.ladybug4j.common.vector.internal;

import io.github.semyonsinchenko.ladybug4j.common.CommonContracts;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import java.util.ArrayList;
import java.util.List;

/**
 * The structural mapping from complete native logical types to nested execution layouts, and the
 * stable rejection path for layouts execution cannot hold. Every construction entry of {@link
 * ValueVector} calls {@link #reject} for an unsupported layout before any owner creation,
 * reservation, metric update, or scope registration, so an unsupported layout request observes no
 * side effect.
 *
 * <p>The mapping reads the complete parameterized type, never a bare physical type ID. Native
 * metadata stays unchanged: a {@code MAP} keeps its native {@code LIST} of {@code STRUCT(KEY,
 * VALUE)} declaration and maps structurally to that list of struct; a {@code UNION} keeps its
 * native {@code STRUCT(tag UINT16, members)} declaration and maps to a dense union of the members
 * in declaration order, with type ID {@code i} for member {@code i}, no member for the tag, and an
 * execution-only parent validity bitmap.
 */
public final class NestedVectors {

  private NestedVectors() {}

  /** Raises the stable {@code LBJ-common-nested-vectors} unsupported-feature diagnostic. */
  public static void reject(String kind) {
    io.github.semyonsinchenko.ladybug4j.common.support.Placeholder.fail(
        CommonContracts.NESTED_VECTORS, "unsupported nested/extension layout: " + kind);
  }

  /**
   * The nullable execution layout of a complete logical type: the physical-type layout for scalar
   * types, and the matching nested form for {@code LIST}, {@code ARRAY}, {@code STRUCT}, {@code
   * MAP}, and {@code UNION}. Unsupported scalar types map to their unsupported layout at the top
   * level, and fail with the stable diagnostic as a descendant.
   *
   * <p>A complete {@code NODE} or {@code REL} value maps to the struct layout of its fields,
   * exactly as a {@code STRUCT}; the logical type keeps the graph type ID. A complete {@code
   * RECURSIVE_REL} maps to the struct layout of its {@code _NODES} and {@code _RELS} lists.
   *
   * @throws io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException for a
   *     field-less {@code NODE}, {@code REL} or {@code RECURSIVE_REL}, and an unsupported
   *     descendant
   * @throws IllegalArgumentException for an invalid shape, such as duplicate field names, too many
   *     union members, or a depth beyond the contract nesting limit
   */
  public static VectorLayout layoutOf(LogicalType type) {
    return switch (type.extraTypeInfo()) {
      case LogicalType.ListTypeInfo list -> VectorLayout.list(layoutOf(list.child()), true);
      case LogicalType.ArrayTypeInfo array -> {
        if (array.numElements() > Integer.MAX_VALUE) {
          throw new IllegalArgumentException("ARRAY size exceeds the int32 range: " + type);
        }
        yield VectorLayout.fixedList(layoutOf(array.child()), (int) array.numElements(), true);
      }
      case LogicalType.StructTypeInfo struct -> structLayout(type.id(), struct.fields());
      case LogicalType.DecimalTypeInfo decimal -> VectorLayout.forPhysicalType(type.physicalType());
      case LogicalType.None none -> VectorLayout.forPhysicalType(type.physicalType());
    };
  }

  private static VectorLayout structLayout(LogicalTypeId id, List<LogicalType.StructField> fields) {
    if ((id == LogicalTypeId.NODE || id == LogicalTypeId.REL || id == LogicalTypeId.RECURSIVE_REL)
        && fields.isEmpty()) {
      reject("field-less " + id.name() + " graph value");
    }
    List<String> names = new ArrayList<>(fields.size());
    List<VectorLayout> children = new ArrayList<>(fields.size());
    // A native union's first field is its UINT16 tag; the dense union carries it as type IDs.
    int first = id == LogicalTypeId.UNION ? 1 : 0;
    for (int i = first; i < fields.size(); i++) {
      LogicalType.StructField field = fields.get(i);
      names.add(field.name());
      children.add(layoutOf(field.type()));
    }
    return id == LogicalTypeId.UNION
        ? VectorLayout.denseUnion(names, children)
        : VectorLayout.struct(names, children, true);
  }
}
