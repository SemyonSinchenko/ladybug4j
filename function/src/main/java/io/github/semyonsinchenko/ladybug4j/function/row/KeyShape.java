package io.github.semyonsinchenko.ladybug4j.function.row;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.NestedVectors;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import java.util.ArrayList;
import java.util.List;

/**
 * The complete, admitted schema of one hash or equality key: its logical type, its execution
 * layout, and either its scalar {@link KeyType} or the shapes of its children. Nested key semantics
 * come from this complete schema, resolved once at construction; a nested physical type ID alone
 * never supplies them. Two keys compare equal only under the same shape.
 *
 * <p>Admission is the one boundary for every key path ({@link #of(LogicalType)}): a scalar key is
 * admitted by {@link KeyType#ofOrNull}, and a nested key ({@code LIST}, {@code ARRAY}, {@code
 * STRUCT}, structural {@code MAP}, and dense {@code UNION}) when every descendant leaf is, every
 * struct has at least one field (the native struct hash starts from its first field), and no
 * descendant is a graph semantic type ({@code NODE}, {@code REL}, {@code RECURSIVE_REL}). Ordered
 * comparison is admitted separately ({@link #orderable()}): only over {@code BOOL}, the integer,
 * floating and exact numeric types, {@code DATE}, the timestamp types, {@code STRING}, and {@code
 * INTERNAL_ID} leaves. A timestamp key has the {@link KeyType} of its physical {@code INT64}, and
 * its complete logical type keeps it apart from an {@code INT64} key.
 *
 * <p>Lifetime: immutable metadata ({@code IMMUTABLE_PLAN}); no state, no buffers. The hash is
 * cached.
 */
public final class KeyShape {

  private final LogicalType type;
  private final VectorLayout layout;
  private final KeyType scalar;
  private final List<KeyShape> children;
  private final boolean orderable;

  private KeyShape(
      LogicalType type,
      VectorLayout layout,
      KeyType scalar,
      List<KeyShape> children,
      boolean orderable) {
    this.type = type;
    this.layout = layout;
    this.scalar = scalar;
    this.children = children;
    this.orderable = orderable;
  }

  /**
   * The admitted shape of a key of complete type {@code type}.
   *
   * @throws IllegalArgumentException with a message naming the type when a key cannot have it: an
   *     unsupported leaf, an empty struct, a graph semantic type, or an invalid nested shape
   */
  public static KeyShape of(LogicalType type) {
    KeyShape shape = ofOrNull(type);
    if (shape == null) {
      throw new IllegalArgumentException("no key type for " + type);
    }
    return shape;
  }

  /** The admitted shape of {@code type}, or {@code null} when a key cannot have that type. */
  public static KeyShape ofOrNull(LogicalType type) {
    return ofOrNull(type, false);
  }

  /**
   * {@link #ofOrNull} that also admits nodes and relationships inside a nested key, such as a
   * collected node list correlated into an optional leg: a hash table stores the value and compares
   * it whole, which for one node or relationship is equality of its internal ID. Such a shape is
   * never orderable; the binder's key checks keep using {@link #ofOrNull}.
   */
  public static KeyShape storedOrNull(LogicalType type) {
    return ofOrNull(type, true);
  }

  private static KeyShape ofOrNull(LogicalType type, boolean nestedGraphValues) {
    if (type == null || isGraphValue(type.id()) || !admissible(type, nestedGraphValues)) {
      return null;
    }
    VectorLayout layout;
    try {
      layout = NestedVectors.layoutOf(type);
    } catch (RuntimeException invalidShape) {
      return null;
    }
    return build(type, layout);
  }

  /**
   * The scalar shape of a physical key type, for key paths that carry only physical types; nested
   * physical types are never admitted this way.
   *
   * @throws IllegalArgumentException when a key cannot have that physical type
   */
  public static KeyShape scalar(PhysicalTypeId type) {
    KeyType key = KeyType.of(type);
    return new KeyShape(
        logicalOfPhysical(type), VectorLayout.forPhysicalType(type), key, List.of(), false);
  }

  private static boolean isGraphValue(LogicalTypeId id) {
    return id == LogicalTypeId.NODE || id == LogicalTypeId.REL || id == LogicalTypeId.RECURSIVE_REL;
  }

  private static boolean admissible(LogicalType type, boolean nestedGraphValues) {
    LogicalTypeId id = type.id();
    if (id == LogicalTypeId.RECURSIVE_REL || isGraphValue(id) && !nestedGraphValues) {
      return false;
    }
    return switch (type.extraTypeInfo()) {
      case LogicalType.ListTypeInfo list -> admissible(list.child(), nestedGraphValues);
      case LogicalType.ArrayTypeInfo array -> admissible(array.child(), nestedGraphValues);
      case LogicalType.StructTypeInfo struct -> {
        int first = id == LogicalTypeId.UNION ? 1 : 0;
        if (struct.fields().size() <= first) {
          yield false;
        }
        for (int i = first; i < struct.fields().size(); i++) {
          if (!admissible(struct.fields().get(i).type(), nestedGraphValues)) {
            yield false;
          }
        }
        yield true;
      }
      case LogicalType.DecimalTypeInfo decimal -> KeyType.ofOrNull(type.physicalType()) != null;
      case LogicalType.None none -> KeyType.ofOrNull(type.physicalType()) != null;
    };
  }

  private static KeyShape build(LogicalType type, VectorLayout layout) {
    if (!layout.isNested()) {
      KeyType key = KeyType.of(type.physicalType());
      return new KeyShape(type, layout, key, List.of(), orderableLeaf(type.id()));
    }
    List<LogicalType> childTypes = childTypes(type);
    List<KeyShape> shapes = new ArrayList<>(childTypes.size());
    boolean orderable = !isGraphValue(type.id());
    for (int i = 0; i < childTypes.size(); i++) {
      KeyShape child = build(childTypes.get(i), layout.child(i));
      orderable &= child.orderable;
      shapes.add(child);
    }
    return new KeyShape(type, layout, null, List.copyOf(shapes), orderable);
  }

  /** The child types in execution-layout child order; a union's native tag is not a child. */
  private static List<LogicalType> childTypes(LogicalType type) {
    return switch (type.extraTypeInfo()) {
      case LogicalType.ListTypeInfo list -> List.of(list.child());
      case LogicalType.ArrayTypeInfo array -> List.of(array.child());
      case LogicalType.StructTypeInfo struct -> {
        int first = type.id() == LogicalTypeId.UNION ? 1 : 0;
        List<LogicalType> types = new ArrayList<>(struct.fields().size());
        for (int i = first; i < struct.fields().size(); i++) {
          types.add(struct.fields().get(i).type());
        }
        yield types;
      }
      case LogicalType.DecimalTypeInfo decimal -> List.of();
      case LogicalType.None none -> List.of();
    };
  }

  private static boolean orderableLeaf(LogicalTypeId id) {
    return id == LogicalTypeId.BOOL
        || FunctionRegistry.isKernelInteger(id)
        || FunctionRegistry.isFloating(id)
        || FunctionRegistry.isTemporal(id)
        || id == LogicalTypeId.STRING
        || id == LogicalTypeId.BLOB
        || id == LogicalTypeId.JSON
        || id == LogicalTypeId.UUID
        || id == LogicalTypeId.INTERNAL_ID
        || id == LogicalTypeId.INT128
        || id == LogicalTypeId.UINT128
        || id == LogicalTypeId.INTERVAL
        || id == LogicalTypeId.DECIMAL;
  }

  private static LogicalType logicalOfPhysical(PhysicalTypeId type) {
    return switch (type) {
      case BOOL -> LogicalType.BOOL;
      case INT64 -> LogicalType.INT64;
      case INT32 -> LogicalType.of(LogicalTypeId.INT32);
      case INT16 -> LogicalType.of(LogicalTypeId.INT16);
      case INT8 -> LogicalType.of(LogicalTypeId.INT8);
      case UINT64 -> LogicalType.of(LogicalTypeId.UINT64);
      case UINT32 -> LogicalType.of(LogicalTypeId.UINT32);
      case UINT16 -> LogicalType.of(LogicalTypeId.UINT16);
      case UINT8 -> LogicalType.of(LogicalTypeId.UINT8);
      case DOUBLE -> LogicalType.of(LogicalTypeId.DOUBLE);
      case FLOAT -> LogicalType.of(LogicalTypeId.FLOAT);
      case INT128 -> LogicalType.of(LogicalTypeId.INT128);
      case UINT128 -> LogicalType.of(LogicalTypeId.UINT128);
      case INTERVAL -> LogicalType.of(LogicalTypeId.INTERVAL);
      case STRING -> LogicalType.STRING;
      case INTERNAL_ID -> LogicalType.INTERNAL_ID;
      case ANY, ALP_EXCEPTION_FLOAT, ALP_EXCEPTION_DOUBLE, JSON, LIST, ARRAY, STRUCT, POINTER ->
          throw new AssertionError("KeyType.of rejects " + type);
    };
  }

  /** The complete logical type of the key. */
  public LogicalType type() {
    return type;
  }

  /** The execution layout of the key. */
  public VectorLayout layout() {
    return layout;
  }

  /** Whether the key is nested; then {@link #scalar()} is {@code null}. */
  public boolean nested() {
    return scalar == null;
  }

  /** The scalar key type, or {@code null} for a nested key. */
  public KeyType scalar() {
    return scalar;
  }

  /** The shapes of the children in execution-layout child order; empty for scalar keys. */
  public List<KeyShape> children() {
    return children;
  }

  /**
   * Whether every leaf admits native ordered comparison ({@code BOOL}, the numeric types, {@code
   * DATE}, the timestamp types, {@code STRING}, {@code INTERNAL_ID}). This never admits a nested
   * SQL order key.
   */
  public boolean orderable() {
    return orderable;
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof KeyShape shape && type.equals(shape.type);
  }

  @Override
  public int hashCode() {
    return type.hashCode();
  }

  @Override
  public String toString() {
    return "KeyShape[" + type + "]";
  }
}
