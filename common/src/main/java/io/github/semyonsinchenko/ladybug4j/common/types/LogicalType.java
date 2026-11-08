package io.github.semyonsinchenko.ladybug4j.common.types;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.SerializedLogicalType;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.UnsupportedFormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * A native logical type: a {@link LogicalTypeId} and the native extra type information its ID
 * needs. {@code DECIMAL} carries precision and scale; {@code LIST} its child; {@code ARRAY} its
 * child and element count; {@code STRUCT}, {@code UNION}, {@code NODE}, and {@code REL} ordered
 * named fields. As in native {@code v0.22.1}, a {@code MAP(K, V)} is a list of {@code STRUCT(KEY K,
 * VALUE V)} and a {@code UNION} is a struct whose first field is {@code tag UINT16}. {@code NODE}
 * and {@code REL} built by {@link #of} carry no fields: a bound pattern exposes its properties
 * directly.
 *
 * <p>Which types Ladybug4j can scan or type expressions with is the support class of the contract
 * table ({@link Types.TypeSupport}); the parameterized types are declarations only. {@code DATE} is
 * {@code INT32} days since 1970-01-01. Nullability is not part of a native type; bound expressions
 * carry it separately.
 *
 * <p>Equality and hashing are structural over the ID and the complete extra information, including
 * field names and order. The hash is computed once at construction from the children's cached
 * hashes.
 *
 * <p>Lifetime: immutable metadata ({@code IMMUTABLE_PLAN}).
 */
public final class LogicalType {

  /** The highest precision native {@code DECIMAL} supports. */
  public static final int MAX_DECIMAL_PRECISION = 38;

  /** Native {@code UnionType::TAG_FIELD_NAME}. */
  public static final String UNION_TAG_FIELD = "tag";

  /** Native {@code InternalKeyword::MAP_KEY}. */
  public static final String MAP_KEY_FIELD = "KEY";

  /** Native {@code InternalKeyword::MAP_VALUE}. */
  public static final String MAP_VALUE_FIELD = "VALUE";

  public static final LogicalType ANY = of(LogicalTypeId.ANY);
  public static final LogicalType BOOL = of(LogicalTypeId.BOOL);
  public static final LogicalType INT64 = of(LogicalTypeId.INT64);
  public static final LogicalType DATE = of(LogicalTypeId.DATE);
  public static final LogicalType TIMESTAMP = of(LogicalTypeId.TIMESTAMP);
  public static final LogicalType STRING = of(LogicalTypeId.STRING);
  public static final LogicalType INTERNAL_ID = of(LogicalTypeId.INTERNAL_ID);
  public static final LogicalType NODE = of(LogicalTypeId.NODE);
  public static final LogicalType REL = of(LogicalTypeId.REL);

  private final LogicalTypeId id;
  private final ExtraTypeInfo extraTypeInfo;
  private final int hash;

  private LogicalType(LogicalTypeId id, ExtraTypeInfo extraTypeInfo) {
    this.id = id;
    this.extraTypeInfo = extraTypeInfo;
    this.hash = 31 * id.hashCode() + extraTypeInfo.hashCode();
  }

  /**
   * The native extra type information of a logical type. The permitted shapes mirror native's class
   * set: {@code MAP} uses {@link ListTypeInfo}; {@code UNION}, {@code NODE}, and {@code REL} use
   * {@link StructTypeInfo}.
   */
  public sealed interface ExtraTypeInfo {}

  /** No extra type information. */
  public enum None implements ExtraTypeInfo {
    /** The single absent-info value. */
    NONE
  }

  /** {@code DECIMAL} precision and scale. */
  public record DecimalTypeInfo(int precision, int scale) implements ExtraTypeInfo {}

  /** The child of a {@code LIST} or {@code MAP}. */
  public record ListTypeInfo(LogicalType child) implements ExtraTypeInfo {}

  /** The child and element count of an {@code ARRAY}. */
  public record ArrayTypeInfo(LogicalType child, long numElements) implements ExtraTypeInfo {}

  /** The ordered named fields of a {@code STRUCT}, {@code UNION}, {@code NODE}, or {@code REL}. */
  public record StructTypeInfo(List<StructField> fields) implements ExtraTypeInfo {
    public StructTypeInfo {
      fields = List.copyOf(fields);
    }
  }

  /** One named struct field. */
  public record StructField(String name, LogicalType type) {
    public StructField {
      Objects.requireNonNull(name, "name");
      Objects.requireNonNull(type, "type");
    }
  }

  /**
   * The type with ID {@code id} and no extra information; {@code NODE} and {@code REL} get an empty
   * field list. As native's ID-only constructor, IDs that need extra information are rejected.
   *
   * @throws IllegalArgumentException for {@code DECIMAL}, {@code LIST}, {@code ARRAY}, {@code
   *     STRUCT}, {@code MAP}, {@code UNION}, and {@code RECURSIVE_REL}
   */
  public static LogicalType of(LogicalTypeId id) {
    Objects.requireNonNull(id, "id");
    if (id == LogicalTypeId.NODE || id == LogicalTypeId.REL) {
      return new LogicalType(id, new StructTypeInfo(List.of()));
    }
    if (id == LogicalTypeId.DECIMAL || LogicalTypeUtils.isNested(id)) {
      throw new IllegalArgumentException(id + " needs extra type information");
    }
    return new LogicalType(id, None.NONE);
  }

  /**
   * {@code DECIMAL(precision, scale)}.
   *
   * @throws IllegalArgumentException unless {@code 1 <= precision <= 38} and {@code 0 <= scale <=
   *     precision}
   */
  public static LogicalType decimal(int precision, int scale) {
    if (precision < 1 || precision > MAX_DECIMAL_PRECISION || scale < 0 || scale > precision) {
      throw new IllegalArgumentException(
          "DECIMAL("
              + precision
              + ", "
              + scale
              + ") is outside precision 1..38, scale 0..precision");
    }
    return new LogicalType(LogicalTypeId.DECIMAL, new DecimalTypeInfo(precision, scale));
  }

  /** {@code child[]}. */
  public static LogicalType list(LogicalType child) {
    return new LogicalType(LogicalTypeId.LIST, new ListTypeInfo(Objects.requireNonNull(child)));
  }

  /**
   * {@code child[numElements]}.
   *
   * @throws IllegalArgumentException unless {@code numElements} is positive
   */
  public static LogicalType array(LogicalType child, long numElements) {
    if (numElements < 1) {
      throw new IllegalArgumentException("ARRAY needs a positive element count: " + numElements);
    }
    return new LogicalType(
        LogicalTypeId.ARRAY, new ArrayTypeInfo(Objects.requireNonNull(child), numElements));
  }

  /** {@code STRUCT(fields)} in declaration order. */
  public static LogicalType struct(List<StructField> fields) {
    return new LogicalType(LogicalTypeId.STRUCT, new StructTypeInfo(fields));
  }

  /** {@code MAP(key, value)}: a list of {@code STRUCT(KEY key, VALUE value)}. */
  public static LogicalType map(LogicalType key, LogicalType value) {
    LogicalType entry =
        struct(
            List.of(new StructField(MAP_KEY_FIELD, key), new StructField(MAP_VALUE_FIELD, value)));
    return new LogicalType(LogicalTypeId.MAP, new ListTypeInfo(entry));
  }

  /** {@code UNION(members)}: a struct of {@code tag UINT16} followed by the members. */
  public static LogicalType union(List<StructField> members) {
    List<StructField> fields = new ArrayList<>(members.size() + 1);
    fields.add(new StructField(UNION_TAG_FIELD, of(LogicalTypeId.UINT16)));
    fields.addAll(members);
    return new LogicalType(LogicalTypeId.UNION, new StructTypeInfo(fields));
  }

  /** A {@code NODE} with its native struct fields. */
  public static LogicalType node(List<StructField> fields) {
    return new LogicalType(LogicalTypeId.NODE, new StructTypeInfo(fields));
  }

  /** A {@code REL} with its native struct fields. */
  public static LogicalType rel(List<StructField> fields) {
    return new LogicalType(LogicalTypeId.REL, new StructTypeInfo(fields));
  }

  /**
   * A {@code RECURSIVE_REL} path value with native fields {@code _NODES} as {@code LIST(node)} and
   * {@code _RELS} as {@code LIST(rel)}, in that order.
   */
  public static LogicalType recursiveRel(LogicalType node, LogicalType rel) {
    return new LogicalType(
        LogicalTypeId.RECURSIVE_REL,
        new StructTypeInfo(
            List.of(new StructField("_NODES", list(node)), new StructField("_RELS", list(rel)))));
  }

  /**
   * Builds the type a decoded native frame declares: {@code id} with the extra information read
   * after it. Fails when the shape does not fit the ID, as native's typed constructors would.
   *
   * @throws IllegalArgumentException when {@code extra} is not the shape {@code id} needs, or a
   *     {@code MAP} child is not a {@code KEY}/{@code VALUE} struct, or a {@code UNION} does not
   *     start with {@code tag UINT16}
   */
  public static LogicalType withExtraTypeInfo(LogicalTypeId id, ExtraTypeInfo extra) {
    return switch (extra) {
      case None none -> of(id);
      case DecimalTypeInfo decimal -> {
        requireId(id, LogicalTypeId.DECIMAL, extra);
        yield decimal(decimal.precision(), decimal.scale());
      }
      case ListTypeInfo listInfo -> {
        if (id == LogicalTypeId.MAP) {
          requireMapEntry(listInfo.child());
          yield new LogicalType(id, listInfo);
        }
        requireId(id, LogicalTypeId.LIST, extra);
        yield list(listInfo.child());
      }
      case ArrayTypeInfo arrayInfo -> {
        requireId(id, LogicalTypeId.ARRAY, extra);
        yield array(arrayInfo.child(), arrayInfo.numElements());
      }
      case StructTypeInfo structInfo -> {
        if (id == LogicalTypeId.UNION) {
          requireUnionTag(structInfo.fields());
        } else if (id != LogicalTypeId.STRUCT
            && id != LogicalTypeId.NODE
            && id != LogicalTypeId.REL
            && id != LogicalTypeId.RECURSIVE_REL) {
          throw new IllegalArgumentException(id + " does not take struct fields");
        }
        yield new LogicalType(id, structInfo);
      }
    };
  }

  private static void requireId(LogicalTypeId id, LogicalTypeId expected, ExtraTypeInfo extra) {
    if (id != expected) {
      throw new IllegalArgumentException(id + " does not take " + extra.getClass().getSimpleName());
    }
  }

  private static void requireMapEntry(LogicalType entry) {
    if (entry.id != LogicalTypeId.STRUCT
        || !(entry.extraTypeInfo instanceof StructTypeInfo info)
        || info.fields().size() != 2
        || !info.fields().get(0).name().equals(MAP_KEY_FIELD)
        || !info.fields().get(1).name().equals(MAP_VALUE_FIELD)) {
      throw new IllegalArgumentException("MAP child " + entry + " is not STRUCT(KEY k, VALUE v)");
    }
  }

  private static void requireUnionTag(List<StructField> fields) {
    if (fields.isEmpty()
        || !fields.getFirst().name().equals(UNION_TAG_FIELD)
        || fields.getFirst().type().id != LogicalTypeId.UINT16) {
      throw new IllegalArgumentException("UNION does not start with its tag UINT16 field");
    }
  }

  /** The logical type ID. */
  public LogicalTypeId id() {
    return id;
  }

  /** The native extra type information; {@link None#NONE} when the ID needs none. */
  public ExtraTypeInfo extraTypeInfo() {
    return extraTypeInfo;
  }

  /**
   * Native {@code LogicalType::getPhysicalType}: the contract's physical type of the ID, except
   * {@code DECIMAL}, whose physical type follows its precision ({@code INT16} up to 4, {@code
   * INT32} up to 9, {@code INT64} up to 18, {@code INT128} up to 38).
   */
  public PhysicalTypeId physicalType() {
    if (extraTypeInfo instanceof DecimalTypeInfo decimal) {
      return decimalPhysicalType(decimal.precision());
    }
    return id.physicalType();
  }

  /** The native physical type of a decimal of {@code precision}. */
  public static PhysicalTypeId decimalPhysicalType(int precision) {
    if (precision < 1 || precision > MAX_DECIMAL_PRECISION) {
      throw new IllegalArgumentException("decimal precision " + precision + " is outside 1..38");
    }
    if (precision <= 4) {
      return PhysicalTypeId.INT16;
    }
    if (precision <= 9) {
      return PhysicalTypeId.INT32;
    }
    if (precision <= 18) {
      return PhysicalTypeId.INT64;
    }
    return PhysicalTypeId.INT128;
  }

  /**
   * Maps one serialized identity of a type without extra information. Unknown codes are malformed
   * input; decimal, nested, and user-defined identities, and physical codes that disagree with the
   * logical code, are well-formed types this mapping cannot represent without their extra bytes.
   */
  public static LogicalType fromSerialized(SerializedLogicalType serialized) {
    LogicalTypeId id = LogicalTypeUtils.logicalByCode(serialized.logicalCode());
    if (serialized.categoryCode() != SerializedLogicalType.CATEGORY_INTERNAL) {
      throw new UnsupportedFormatException("user-defined type " + serialized + " has no mapping");
    }
    if (id == LogicalTypeId.DECIMAL || LogicalTypeUtils.isNested(id)) {
      throw new UnsupportedFormatException(id + " needs extra type information");
    }
    if (id.physicalType().nativeCode() != serialized.physicalCode()) {
      throw new FormatException(
          "physical type code " + serialized.physicalCode() + " does not match " + id);
    }
    return of(id);
  }

  @Override
  public boolean equals(Object other) {
    return this == other
        || (other instanceof LogicalType that
            && hash == that.hash
            && id == that.id
            && extraTypeInfo.equals(that.extraTypeInfo));
  }

  @Override
  public int hashCode() {
    return hash;
  }

  /** Native {@code LogicalType::toString}. */
  @Override
  public String toString() {
    return switch (extraTypeInfo) {
      case None none -> id.name();
      case DecimalTypeInfo decimal ->
          "DECIMAL(" + decimal.precision() + ", " + decimal.scale() + ")";
      case ListTypeInfo listInfo -> {
        if (id == LogicalTypeId.MAP) {
          List<StructField> entry = ((StructTypeInfo) listInfo.child().extraTypeInfo).fields();
          yield "MAP(" + entry.get(0).type() + ", " + entry.get(1).type() + ")";
        }
        yield listInfo.child() + "[]";
      }
      case ArrayTypeInfo arrayInfo -> arrayInfo.child() + "[" + arrayInfo.numElements() + "]";
      case StructTypeInfo structInfo -> renderFields(structInfo.fields());
    };
  }

  private String renderFields(List<StructField> fields) {
    if (id == LogicalTypeId.NODE || id == LogicalTypeId.REL || id == LogicalTypeId.RECURSIVE_REL) {
      return id.name();
    }
    StringBuilder name = new StringBuilder(id.name()).append('(');
    if (id == LogicalTypeId.UNION) {
      // Native skips the tag field and closes the parenthesis after the last member only.
      for (int i = 1; i < fields.size(); i++) {
        StructField field = fields.get(i);
        name.append(field.name()).append(' ').append(field.type());
        name.append(i == fields.size() - 1 ? ")" : ", ");
      }
      return name.toString();
    }
    for (int i = 0; i < fields.size(); i++) {
      if (i > 0) {
        name.append(", ");
      }
      StructField field = fields.get(i);
      name.append(field.name()).append(' ').append(field.type());
    }
    return name.append(')').toString();
  }
}
