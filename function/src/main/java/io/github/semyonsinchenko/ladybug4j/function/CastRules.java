package io.github.semyonsinchenko.ladybug4j.function;

import static io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId.*;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.LogicalTypeUtils;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import java.util.ArrayList;
import java.util.List;

/**
 * Native implicit-cast rules of Ladybug {@code v0.22.1} over type identities without extra type
 * information: {@code BuiltInFunctionsUtils::getCastCost}, {@code
 * LogicalTypeUtils::tryGetMaxLogicalType}, and {@code CastFunction::hasImplicitCast}. Overload
 * matching and comparison type combination both rely on them, so they live with the functions.
 * Decimal and nested combinations, which need extra type information, are outside this table.
 */
public final class CastRules {

  /** Native {@code UNDEFINED_CAST_COST}: no implicit cast exists. */
  public static final int UNDEFINED = -1;

  private CastRules() {}

  /** Native {@code getCastCost(input, target)}, or {@link #UNDEFINED}. */
  public static int castCost(LogicalTypeId input, LogicalTypeId target) {
    if (input == target) {
      return 0;
    }
    if (input == ANY || target == ANY) {
      return 1;
    }
    if (target == STRING || target == JSON) {
      return castFromString(input);
    }
    return switch (input) {
      case INT64 ->
          switch (target) {
            case INT128, FLOAT, DOUBLE, DECIMAL -> targetCost(target);
            case SERIAL -> 0;
            case ANY,
                NODE,
                REL,
                RECURSIVE_REL,
                BOOL,
                INT64,
                INT32,
                INT16,
                INT8,
                UINT64,
                UINT32,
                UINT16,
                UINT8,
                DATE,
                TIMESTAMP,
                TIMESTAMP_SEC,
                TIMESTAMP_MS,
                TIMESTAMP_NS,
                TIMESTAMP_TZ,
                INTERVAL,
                INTERNAL_ID,
                UINT128,
                STRING,
                BLOB,
                LIST,
                ARRAY,
                STRUCT,
                MAP,
                UNION,
                POINTER,
                UUID,
                JSON ->
                UNDEFINED;
          };
      case INT32 ->
          switch (target) {
            case SERIAL, INT64, INT128, FLOAT, DOUBLE, DECIMAL -> targetCost(target);
            case ANY,
                NODE,
                REL,
                RECURSIVE_REL,
                BOOL,
                INT32,
                INT16,
                INT8,
                UINT64,
                UINT32,
                UINT16,
                UINT8,
                DATE,
                TIMESTAMP,
                TIMESTAMP_SEC,
                TIMESTAMP_MS,
                TIMESTAMP_NS,
                TIMESTAMP_TZ,
                INTERVAL,
                INTERNAL_ID,
                UINT128,
                STRING,
                BLOB,
                LIST,
                ARRAY,
                STRUCT,
                MAP,
                UNION,
                POINTER,
                UUID,
                JSON ->
                UNDEFINED;
          };
      case INT16 ->
          switch (target) {
            case SERIAL, INT32, INT64, INT128, FLOAT, DOUBLE, DECIMAL -> targetCost(target);
            case ANY,
                NODE,
                REL,
                RECURSIVE_REL,
                BOOL,
                INT16,
                INT8,
                UINT64,
                UINT32,
                UINT16,
                UINT8,
                DATE,
                TIMESTAMP,
                TIMESTAMP_SEC,
                TIMESTAMP_MS,
                TIMESTAMP_NS,
                TIMESTAMP_TZ,
                INTERVAL,
                INTERNAL_ID,
                UINT128,
                STRING,
                BLOB,
                LIST,
                ARRAY,
                STRUCT,
                MAP,
                UNION,
                POINTER,
                UUID,
                JSON ->
                UNDEFINED;
          };
      case INT8 ->
          switch (target) {
            case SERIAL, INT16, INT32, INT64, INT128, FLOAT, DOUBLE, DECIMAL -> targetCost(target);
            case ANY,
                NODE,
                REL,
                RECURSIVE_REL,
                BOOL,
                INT8,
                UINT64,
                UINT32,
                UINT16,
                UINT8,
                DATE,
                TIMESTAMP,
                TIMESTAMP_SEC,
                TIMESTAMP_MS,
                TIMESTAMP_NS,
                TIMESTAMP_TZ,
                INTERVAL,
                INTERNAL_ID,
                UINT128,
                STRING,
                BLOB,
                LIST,
                ARRAY,
                STRUCT,
                MAP,
                UNION,
                POINTER,
                UUID,
                JSON ->
                UNDEFINED;
          };
      case UINT64 ->
          switch (target) {
            case INT128, FLOAT, DOUBLE, DECIMAL -> targetCost(target);
            case ANY,
                NODE,
                REL,
                RECURSIVE_REL,
                SERIAL,
                BOOL,
                INT64,
                INT32,
                INT16,
                INT8,
                UINT64,
                UINT32,
                UINT16,
                UINT8,
                DATE,
                TIMESTAMP,
                TIMESTAMP_SEC,
                TIMESTAMP_MS,
                TIMESTAMP_NS,
                TIMESTAMP_TZ,
                INTERVAL,
                INTERNAL_ID,
                UINT128,
                STRING,
                BLOB,
                LIST,
                ARRAY,
                STRUCT,
                MAP,
                UNION,
                POINTER,
                UUID,
                JSON ->
                UNDEFINED;
          };
      case INT128 ->
          switch (target) {
            case FLOAT, DOUBLE, DECIMAL -> targetCost(target);
            case ANY,
                NODE,
                REL,
                RECURSIVE_REL,
                SERIAL,
                BOOL,
                INT64,
                INT32,
                INT16,
                INT8,
                UINT64,
                UINT32,
                UINT16,
                UINT8,
                INT128,
                DATE,
                TIMESTAMP,
                TIMESTAMP_SEC,
                TIMESTAMP_MS,
                TIMESTAMP_NS,
                TIMESTAMP_TZ,
                INTERVAL,
                INTERNAL_ID,
                UINT128,
                STRING,
                BLOB,
                LIST,
                ARRAY,
                STRUCT,
                MAP,
                UNION,
                POINTER,
                UUID,
                JSON ->
                UNDEFINED;
          };
      case UINT32 ->
          switch (target) {
            case SERIAL, INT64, INT128, UINT64, FLOAT, DOUBLE, DECIMAL -> targetCost(target);
            case ANY,
                NODE,
                REL,
                RECURSIVE_REL,
                BOOL,
                INT32,
                INT16,
                INT8,
                UINT32,
                UINT16,
                UINT8,
                DATE,
                TIMESTAMP,
                TIMESTAMP_SEC,
                TIMESTAMP_MS,
                TIMESTAMP_NS,
                TIMESTAMP_TZ,
                INTERVAL,
                INTERNAL_ID,
                UINT128,
                STRING,
                BLOB,
                LIST,
                ARRAY,
                STRUCT,
                MAP,
                UNION,
                POINTER,
                UUID,
                JSON ->
                UNDEFINED;
          };
      case UINT16 ->
          switch (target) {
            case INT32, SERIAL, INT64, INT128, UINT32, UINT64, FLOAT, DOUBLE, DECIMAL ->
                targetCost(target);
            case ANY,
                NODE,
                REL,
                RECURSIVE_REL,
                BOOL,
                INT16,
                INT8,
                UINT16,
                UINT8,
                DATE,
                TIMESTAMP,
                TIMESTAMP_SEC,
                TIMESTAMP_MS,
                TIMESTAMP_NS,
                TIMESTAMP_TZ,
                INTERVAL,
                INTERNAL_ID,
                UINT128,
                STRING,
                BLOB,
                LIST,
                ARRAY,
                STRUCT,
                MAP,
                UNION,
                POINTER,
                UUID,
                JSON ->
                UNDEFINED;
          };
      case UINT8 ->
          switch (target) {
            case INT16,
                INT32,
                SERIAL,
                INT64,
                INT128,
                UINT16,
                UINT32,
                UINT64,
                FLOAT,
                DOUBLE,
                DECIMAL ->
                targetCost(target);
            case ANY,
                NODE,
                REL,
                RECURSIVE_REL,
                BOOL,
                INT8,
                UINT8,
                DATE,
                TIMESTAMP,
                TIMESTAMP_SEC,
                TIMESTAMP_MS,
                TIMESTAMP_NS,
                TIMESTAMP_TZ,
                INTERVAL,
                INTERNAL_ID,
                UINT128,
                STRING,
                BLOB,
                LIST,
                ARRAY,
                STRUCT,
                MAP,
                UNION,
                POINTER,
                UUID,
                JSON ->
                UNDEFINED;
          };
      case FLOAT -> target == DOUBLE ? targetCost(target) : UNDEFINED;
      case DECIMAL -> target == FLOAT || target == DOUBLE ? targetCost(target) : UNDEFINED;
      case DATE, TIMESTAMP_SEC, TIMESTAMP_MS, TIMESTAMP_NS, TIMESTAMP_TZ ->
          target == TIMESTAMP ? targetCost(target) : UNDEFINED;
      case SERIAL -> target == INT64 ? 0 : UNDEFINED;
      case LIST -> target == ARRAY ? targetCost(target) : UNDEFINED;
      case ARRAY -> target == LIST ? targetCost(target) : UNDEFINED;
      case JSON -> castFromString(target);
      case ANY,
          NODE,
          REL,
          RECURSIVE_REL,
          BOOL,
          DOUBLE,
          TIMESTAMP,
          INTERVAL,
          INTERNAL_ID,
          UINT128,
          STRING,
          BLOB,
          STRUCT,
          MAP,
          UNION,
          POINTER,
          UUID ->
          UNDEFINED;
    };
  }

  private static int castFromString(LogicalTypeId input) {
    return switch (input) {
      case BLOB, INTERNAL_ID, NODE, REL, RECURSIVE_REL -> UNDEFINED;
      case ANY,
          SERIAL,
          BOOL,
          INT64,
          INT32,
          INT16,
          INT8,
          UINT64,
          UINT32,
          UINT16,
          UINT8,
          INT128,
          DOUBLE,
          FLOAT,
          DATE,
          TIMESTAMP,
          TIMESTAMP_SEC,
          TIMESTAMP_MS,
          TIMESTAMP_NS,
          TIMESTAMP_TZ,
          INTERVAL,
          DECIMAL,
          UINT128,
          STRING,
          LIST,
          ARRAY,
          STRUCT,
          MAP,
          UNION,
          POINTER,
          UUID,
          JSON ->
          targetCost(STRING);
    };
  }

  /** Native {@code getTargetTypeCost}. */
  private static int targetCost(LogicalTypeId target) {
    return switch (target) {
      case SERIAL, INT16 -> 100;
      case INT64 -> 101;
      case INT32 -> 102;
      case INT128 -> 103;
      case DECIMAL -> 104;
      case DOUBLE -> 105;
      case TIMESTAMP -> 120;
      case STRING -> 149;
      case JSON, STRUCT, MAP, ARRAY, LIST, UNION -> 160;
      case ANY,
          NODE,
          REL,
          RECURSIVE_REL,
          BOOL,
          INT8,
          UINT64,
          UINT32,
          UINT16,
          UINT8,
          FLOAT,
          DATE,
          TIMESTAMP_SEC,
          TIMESTAMP_MS,
          TIMESTAMP_NS,
          TIMESTAMP_TZ,
          INTERVAL,
          INTERNAL_ID,
          UINT128,
          BLOB,
          POINTER,
          UUID ->
          110;
    };
  }

  /**
   * Native {@code LogicalTypeUtils::tryGetMaxLogicalType} for two types without extra type
   * information: the type both sides combine to, or {@code null} when they cannot combine.
   */
  /**
   * Native {@code LogicalTypeUtils::tryGetMaxLogicalType} over complete types, or {@code null} when
   * the types have no common type: types equal under native type equality ({@link
   * #nativeTypeEquals}, which ignores struct field names) combine to the right type; a list
   * combines its child types, an array of equal size its child types, an array with an array of
   * another size or with a list combines to a list of the combined child type; a struct combines
   * field by field when both have the same field names in order; a map combines its key and value
   * types; scalars combine by type ID, keeping a complete operand type when the result is its ID;
   * and decimals combine by native's digit rules ({@link #combineDecimals}, {@link
   * #combineDecimalWithNumeric}).
   *
   * @throws FunctionValueException with native's {@code Union casting is not supported} when two
   *     unions differ, as native throws its {@code ConversionException} at bind
   */
  public static LogicalType tryGetMaxLogicalType(LogicalType left, LogicalType right) {
    LogicalTypeId leftId = left.id();
    LogicalTypeId rightId = right.id();
    if (canAlwaysCast(leftId) && canAlwaysCast(rightId)) {
      return alwaysCastOrder(leftId) > alwaysCastOrder(rightId) ? left : right;
    }
    if (nativeTypeEquals(left, right) || canAlwaysCast(leftId)) {
      return right;
    }
    if (canAlwaysCast(rightId)) {
      return left;
    }
    if (leftId == DECIMAL && rightId == DECIMAL) {
      return combineDecimals(left, right);
    }
    if (leftId == DECIMAL && LogicalTypeUtils.isNumerical(rightId)) {
      return combineDecimalWithNumeric(left, rightId);
    }
    if (rightId == DECIMAL && LogicalTypeUtils.isNumerical(leftId)) {
      return combineDecimalWithNumeric(right, leftId);
    }
    boolean leftList = left.extraTypeInfo() instanceof LogicalType.ListTypeInfo;
    boolean rightList = right.extraTypeInfo() instanceof LogicalType.ListTypeInfo;
    boolean leftArray = left.extraTypeInfo() instanceof LogicalType.ArrayTypeInfo;
    boolean rightArray = right.extraTypeInfo() instanceof LogicalType.ArrayTypeInfo;
    if ((leftList && leftId == LIST || leftArray) && (rightList && rightId == LIST || rightArray)) {
      LogicalType child = tryGetMaxLogicalType(elementType(left), elementType(right));
      if (child == null) {
        return null;
      }
      if (leftArray && rightArray) {
        long size = ((LogicalType.ArrayTypeInfo) left.extraTypeInfo()).numElements();
        if (size == ((LogicalType.ArrayTypeInfo) right.extraTypeInfo()).numElements()) {
          return LogicalType.array(child, size);
        }
      }
      return LogicalType.list(child);
    }
    if (leftId != rightId) {
      return left.extraTypeInfo() != LogicalType.None.NONE
              || right.extraTypeInfo() != LogicalType.None.NONE
          ? null
          : scalarMax(left, right);
    }
    if (leftId == STRUCT) {
      return combineStructs(left, right);
    }
    if (leftId == MAP) {
      LogicalType key = tryGetMaxLogicalType(mapKeyType(left), mapKeyType(right));
      LogicalType value = tryGetMaxLogicalType(mapValueType(left), mapValueType(right));
      return key == null || value == null ? null : LogicalType.map(key, value);
    }
    if (leftId == UNION) {
      throw new FunctionValueException("Union casting is not supported");
    }
    if (left.extraTypeInfo() != LogicalType.None.NONE
        || right.extraTypeInfo() != LogicalType.None.NONE) {
      return null;
    }
    return scalarMax(left, right);
  }

  /**
   * Native {@code tryCombineDecimalTypes}: scale {@code max(s1, s2)} and the larger integer digit
   * count, or {@code DOUBLE} above precision 38.
   */
  private static LogicalType combineDecimals(LogicalType left, LogicalType right) {
    LogicalType.DecimalTypeInfo l = (LogicalType.DecimalTypeInfo) left.extraTypeInfo();
    LogicalType.DecimalTypeInfo r = (LogicalType.DecimalTypeInfo) right.extraTypeInfo();
    int scale = Math.max(l.scale(), r.scale());
    int precision = Math.max(l.precision() - l.scale(), r.precision() - r.scale()) + scale;
    return precision > LogicalType.MAX_DECIMAL_PRECISION
        ? LogicalType.of(DOUBLE)
        : LogicalType.decimal(precision, scale);
  }

  /**
   * Native {@code tryCombineDecimalWithNumeric}: the integer's digit count ({@code maxNumDigits})
   * before the decimal's scale, or {@code DOUBLE} when that exceeds precision 38, as it does for
   * {@code INT128}, {@code UINT128}, {@code SERIAL} and the floating types.
   */
  private static LogicalType combineDecimalWithNumeric(LogicalType decimal, LogicalTypeId other) {
    LogicalType.DecimalTypeInfo info = (LogicalType.DecimalTypeInfo) decimal.extraTypeInfo();
    int digits =
        switch (other) {
          case INT8, UINT8 -> 3;
          case INT16, UINT16 -> 5;
          case INT32, UINT32 -> 10;
          case INT64 -> 19;
          case UINT64 -> 20;
          case INT128, UINT128 -> 39;
          case ANY,
              NODE,
              REL,
              RECURSIVE_REL,
              SERIAL,
              BOOL,
              DATE,
              TIMESTAMP,
              TIMESTAMP_SEC,
              TIMESTAMP_MS,
              TIMESTAMP_NS,
              TIMESTAMP_TZ,
              INTERVAL,
              DECIMAL,
              INTERNAL_ID,
              STRING,
              BLOB,
              LIST,
              ARRAY,
              STRUCT,
              MAP,
              UNION,
              POINTER,
              UUID,
              JSON,
              DOUBLE,
              FLOAT ->
              LogicalType.MAX_DECIMAL_PRECISION + 1;
        };
    if (digits + info.scale() > LogicalType.MAX_DECIMAL_PRECISION) {
      return LogicalType.of(DOUBLE);
    }
    return LogicalType.decimal(Math.max(digits + info.scale(), info.precision()), info.scale());
  }

  private static LogicalType scalarMax(LogicalType left, LogicalType right) {
    LogicalTypeId result = tryGetMaxLogicalType(left.id(), right.id());
    if (result == null) {
      return null;
    }
    return result == left.id() ? left : result == right.id() ? right : LogicalType.of(result);
  }

  /**
   * Native {@code tryCombineStructTypes}: equal field counts and names in order, each field type
   * combined; the result keeps the left names.
   */
  private static LogicalType combineStructs(LogicalType left, LogicalType right) {
    List<LogicalType.StructField> leftFields = fields(left);
    List<LogicalType.StructField> rightFields = fields(right);
    if (leftFields.size() != rightFields.size()) {
      return null;
    }
    List<LogicalType.StructField> combined = new ArrayList<>(leftFields.size());
    for (int i = 0; i < leftFields.size(); i++) {
      LogicalType.StructField l = leftFields.get(i);
      LogicalType.StructField r = rightFields.get(i);
      if (!l.name().equals(r.name())) {
        return null;
      }
      LogicalType type = tryGetMaxLogicalType(l.type(), r.type());
      if (type == null) {
        return null;
      }
      combined.add(new LogicalType.StructField(l.name(), type));
    }
    return LogicalType.struct(combined);
  }

  /**
   * Native {@code LogicalType::operator==}: the same ID and extra information, where struct, union,
   * and map entry fields compare by type only, so {@code STRUCT(a INT64)} equals {@code STRUCT(b
   * INT64)}. Ladybug4j's {@link LogicalType#equals} also compares field names.
   */
  public static boolean nativeTypeEquals(LogicalType left, LogicalType right) {
    if (left.id() != right.id()) {
      return false;
    }
    return switch (left.extraTypeInfo()) {
      case LogicalType.ListTypeInfo list ->
          right.extraTypeInfo() instanceof LogicalType.ListTypeInfo other
              && nativeTypeEquals(list.child(), other.child());
      case LogicalType.ArrayTypeInfo array ->
          right.extraTypeInfo() instanceof LogicalType.ArrayTypeInfo other
              && array.numElements() == other.numElements()
              && nativeTypeEquals(array.child(), other.child());
      case LogicalType.StructTypeInfo struct -> {
        if (!(right.extraTypeInfo() instanceof LogicalType.StructTypeInfo other)
            || struct.fields().size() != other.fields().size()) {
          yield false;
        }
        for (int i = 0; i < struct.fields().size(); i++) {
          if (!nativeTypeEquals(struct.fields().get(i).type(), other.fields().get(i).type())) {
            yield false;
          }
        }
        yield true;
      }
      case LogicalType.DecimalTypeInfo decimal -> decimal.equals(right.extraTypeInfo());
      case LogicalType.None none -> right.extraTypeInfo() == LogicalType.None.NONE;
    };
  }

  /** The fields of a complete {@code STRUCT} or {@code UNION} type, a union's tag included. */
  public static List<LogicalType.StructField> fields(LogicalType type) {
    if (!(type.extraTypeInfo() instanceof LogicalType.StructTypeInfo struct)) {
      throw new IllegalArgumentException(type + " has no fields");
    }
    return struct.fields();
  }

  /** The key type of a complete {@code MAP} type. */
  public static LogicalType mapKeyType(LogicalType map) {
    return fields(elementType(map)).get(0).type();
  }

  /** The value type of a complete {@code MAP} type. */
  public static LogicalType mapValueType(LogicalType map) {
    return fields(elementType(map)).get(1).type();
  }

  /** The child type of a complete list, array, or map type; a map's is its entry struct. */
  public static LogicalType elementType(LogicalType type) {
    return switch (type.extraTypeInfo()) {
      case LogicalType.ListTypeInfo list -> list.child();
      case LogicalType.ArrayTypeInfo array -> array.child();
      case LogicalType.None none ->
          throw new IllegalArgumentException(type + " has no element type");
      case LogicalType.DecimalTypeInfo decimal ->
          throw new IllegalArgumentException(type + " has no element type");
      case LogicalType.StructTypeInfo struct ->
          throw new IllegalArgumentException(type + " has no element type");
    };
  }

  public static LogicalTypeId tryGetMaxLogicalType(LogicalTypeId left, LogicalTypeId right) {
    if (canAlwaysCast(left) && canAlwaysCast(right)) {
      return alwaysCastOrder(left) > alwaysCastOrder(right) ? left : right;
    }
    if (left == right || canAlwaysCast(left)) {
      return right;
    }
    if (canAlwaysCast(right)) {
      return left;
    }
    if (left == DECIMAL
        || right == DECIMAL
        || LogicalTypeUtils.isNested(left)
        || LogicalTypeUtils.isNested(right)) {
      return null;
    }
    int leftToRight = castCost(left, right);
    int rightToLeft = castCost(right, left);
    if (leftToRight != UNDEFINED || rightToLeft != UNDEFINED) {
      return unsignedLess(leftToRight, rightToLeft) ? right : left;
    }
    if (isIntegral(left) && isIntegral(right)) {
      if (isUnsigned(left) && !isUnsigned(right)) {
        return joinDifferentSignIntegrals(right, left);
      } else if (isUnsigned(right) && !isUnsigned(left)) {
        return joinDifferentSignIntegrals(left, right);
      }
    }
    int leftOrder = internalTimeOrder(left);
    int rightOrder = internalTimeOrder(right);
    if (leftOrder != 0 && rightOrder != 0) {
      return leftOrder > rightOrder ? left : right;
    }
    return null;
  }

  /** Native {@code CastFunction::hasImplicitCast} for types without extra type information. */
  /**
   * Native {@code CastFunction::hasImplicitCast} over complete types: a list or array casts to a
   * list, or to an array of the same size, when its child type casts; scalars, decimals included,
   * by type ID. Struct, map, and union casts are outside the supported types and report no cast.
   */
  public static boolean hasImplicitCast(LogicalType source, LogicalType target) {
    boolean sourceList =
        source.extraTypeInfo() instanceof LogicalType.ListTypeInfo && source.id() == LIST;
    boolean targetList =
        target.extraTypeInfo() instanceof LogicalType.ListTypeInfo && target.id() == LIST;
    boolean sourceArray = source.extraTypeInfo() instanceof LogicalType.ArrayTypeInfo;
    boolean targetArray = target.extraTypeInfo() instanceof LogicalType.ArrayTypeInfo;
    if ((sourceList || sourceArray) && (targetList || targetArray)) {
      if (sourceArray
          && targetArray
          && ((LogicalType.ArrayTypeInfo) source.extraTypeInfo()).numElements()
              != ((LogicalType.ArrayTypeInfo) target.extraTypeInfo()).numElements()) {
        return false;
      }
      return hasImplicitCast(elementType(source), elementType(target));
    }
    // A decimal's precision and scale do not affect whether it casts: native allows every cast
    // between numerical types.
    if (!scalarInfo(source) || !scalarInfo(target)) {
      return false;
    }
    return hasImplicitCast(source.id(), target.id());
  }

  private static boolean scalarInfo(LogicalType type) {
    return type.extraTypeInfo() == LogicalType.None.NONE
        || type.extraTypeInfo() instanceof LogicalType.DecimalTypeInfo;
  }

  public static boolean hasImplicitCast(LogicalTypeId source, LogicalTypeId target) {
    if (LogicalTypeUtils.isNested(source) || LogicalTypeUtils.isNested(target)) {
      return false;
    }
    if (castCost(source, target) != UNDEFINED) {
      return true;
    }
    return LogicalTypeUtils.isNumerical(source) && LogicalTypeUtils.isNumerical(target);
  }

  /**
   * Native compares costs as {@code uint32_t}, where {@code UNDEFINED_CAST_COST} is the maximum.
   */
  private static boolean unsignedLess(int left, int right) {
    return Integer.compareUnsigned(left, right) < 0;
  }

  private static boolean canAlwaysCast(LogicalTypeId id) {
    return id == ANY || id == STRING;
  }

  private static int alwaysCastOrder(LogicalTypeId id) {
    return switch (id) {
      case ANY -> 0;
      case STRING -> 2;
      case NODE,
          REL,
          RECURSIVE_REL,
          SERIAL,
          BOOL,
          INT64,
          INT32,
          INT16,
          INT8,
          UINT64,
          UINT32,
          UINT16,
          UINT8,
          INT128,
          DOUBLE,
          FLOAT,
          DATE,
          TIMESTAMP,
          TIMESTAMP_SEC,
          TIMESTAMP_MS,
          TIMESTAMP_NS,
          TIMESTAMP_TZ,
          INTERVAL,
          DECIMAL,
          INTERNAL_ID,
          UINT128,
          BLOB,
          LIST,
          ARRAY,
          STRUCT,
          MAP,
          UNION,
          POINTER,
          UUID,
          JSON ->
          -1;
    };
  }

  private static boolean isIntegral(LogicalTypeId id) {
    return switch (id) {
      case INT64, INT32, INT16, INT8, UINT64, UINT32, UINT16, UINT8, INT128, UINT128, SERIAL ->
          true;
      case ANY,
          NODE,
          REL,
          RECURSIVE_REL,
          BOOL,
          DOUBLE,
          FLOAT,
          DATE,
          TIMESTAMP,
          TIMESTAMP_SEC,
          TIMESTAMP_MS,
          TIMESTAMP_NS,
          TIMESTAMP_TZ,
          INTERVAL,
          DECIMAL,
          INTERNAL_ID,
          STRING,
          BLOB,
          LIST,
          ARRAY,
          STRUCT,
          MAP,
          UNION,
          POINTER,
          UUID,
          JSON ->
          false;
    };
  }

  private static boolean isUnsigned(LogicalTypeId id) {
    return switch (id) {
      case UINT64, UINT32, UINT16, UINT8, UINT128 -> true;
      case ANY,
          NODE,
          REL,
          RECURSIVE_REL,
          SERIAL,
          BOOL,
          INT64,
          INT32,
          INT16,
          INT8,
          INT128,
          DOUBLE,
          FLOAT,
          DATE,
          TIMESTAMP,
          TIMESTAMP_SEC,
          TIMESTAMP_MS,
          TIMESTAMP_NS,
          TIMESTAMP_TZ,
          INTERVAL,
          DECIMAL,
          INTERNAL_ID,
          STRING,
          BLOB,
          LIST,
          ARRAY,
          STRUCT,
          MAP,
          UNION,
          POINTER,
          UUID,
          JSON ->
          false;
    };
  }

  private static LogicalTypeId joinDifferentSignIntegrals(
      LogicalTypeId signedType, LogicalTypeId unsignedType) {
    LogicalTypeId unsignedToSigned =
        switch (unsignedType) {
          case UINT8 -> INT16;
          case UINT16 -> INT32;
          case UINT32 -> INT64;
          case UINT64 -> INT128;
          case ANY,
              NODE,
              REL,
              RECURSIVE_REL,
              SERIAL,
              BOOL,
              INT64,
              INT32,
              INT16,
              INT8,
              INT128,
              DOUBLE,
              FLOAT,
              DATE,
              TIMESTAMP,
              TIMESTAMP_SEC,
              TIMESTAMP_MS,
              TIMESTAMP_NS,
              TIMESTAMP_TZ,
              INTERVAL,
              DECIMAL,
              INTERNAL_ID,
              UINT128,
              STRING,
              BLOB,
              LIST,
              ARRAY,
              STRUCT,
              MAP,
              UNION,
              POINTER,
              UUID,
              JSON ->
              null;
        };
    if (unsignedToSigned == null) {
      return DOUBLE;
    }
    return signedType.physicalType().width() > unsignedToSigned.physicalType().width()
        ? signedType
        : unsignedToSigned;
  }

  private static int internalTimeOrder(LogicalTypeId id) {
    return switch (id) {
      case DATE -> 50;
      case TIMESTAMP_SEC -> 51;
      case TIMESTAMP_MS -> 52;
      case TIMESTAMP -> 53;
      case TIMESTAMP_TZ -> 54;
      case TIMESTAMP_NS -> 55;
      case ANY,
          NODE,
          REL,
          RECURSIVE_REL,
          SERIAL,
          BOOL,
          INT64,
          INT32,
          INT16,
          INT8,
          UINT64,
          UINT32,
          UINT16,
          UINT8,
          INT128,
          DOUBLE,
          FLOAT,
          INTERVAL,
          DECIMAL,
          INTERNAL_ID,
          UINT128,
          STRING,
          BLOB,
          LIST,
          ARRAY,
          STRUCT,
          MAP,
          UNION,
          POINTER,
          UUID,
          JSON ->
          0;
    };
  }
}
