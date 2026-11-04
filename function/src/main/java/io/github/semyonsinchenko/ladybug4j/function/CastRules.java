package io.github.semyonsinchenko.ladybug4j.function;

import static io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId.*;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalTypeUtils;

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
   * the types have no common type: a list combines its child types, an array of equal size its
   * child types, an array with an array of another size or with a list combines to a list of the
   * combined child type, and scalars combine by type ID, keeping a complete operand type when the
   * result is its ID. Struct, map, union, and decimal combinations are outside the supported types
   * and have no common type here.
   */
  public static LogicalType tryGetMaxLogicalType(LogicalType left, LogicalType right) {
    LogicalTypeId leftId = left.id();
    LogicalTypeId rightId = right.id();
    if (canAlwaysCast(leftId) && canAlwaysCast(rightId)) {
      return alwaysCastOrder(leftId) > alwaysCastOrder(rightId) ? left : right;
    }
    if (left.equals(right) || canAlwaysCast(leftId)) {
      return right;
    }
    if (canAlwaysCast(rightId)) {
      return left;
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
    if (left.extraTypeInfo() != LogicalType.None.NONE
        || right.extraTypeInfo() != LogicalType.None.NONE) {
      return null;
    }
    LogicalTypeId result = tryGetMaxLogicalType(leftId, rightId);
    if (result == null) {
      return null;
    }
    return result == leftId ? left : result == rightId ? right : LogicalType.of(result);
  }

  /** The child type of a complete list or array type. */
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
   * list, or to an array of the same size, when its child type casts; scalars by type ID. Struct,
   * map, and union casts are outside the supported types and report no cast.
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
    if (source.extraTypeInfo() != LogicalType.None.NONE
        || target.extraTypeInfo() != LogicalType.None.NONE) {
      return false;
    }
    return hasImplicitCast(source.id(), target.id());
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
