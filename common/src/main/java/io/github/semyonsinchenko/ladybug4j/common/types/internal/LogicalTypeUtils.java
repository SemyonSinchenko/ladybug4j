package io.github.semyonsinchenko.ladybug4j.common.types.internal;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import java.util.List;

/**
 * Behavior over the contract type tables, named after native {@code LogicalTypeUtils}: by-code
 * lookups of the native {@code uint8} codes, diagnostic names, and the native type predicates.
 */
public final class LogicalTypeUtils {

  /**
   * Native {@code LogicalTypeUtils::getAllValidLogicTypeIDs} order (overload registration order).
   */
  public static final List<LogicalTypeId> ALL_VALID =
      List.of(
          LogicalTypeId.INTERNAL_ID,
          LogicalTypeId.BOOL,
          LogicalTypeId.INT64,
          LogicalTypeId.INT32,
          LogicalTypeId.INT16,
          LogicalTypeId.INT8,
          LogicalTypeId.UINT64,
          LogicalTypeId.UINT32,
          LogicalTypeId.UINT16,
          LogicalTypeId.UINT8,
          LogicalTypeId.INT128,
          LogicalTypeId.UINT128,
          LogicalTypeId.DOUBLE,
          LogicalTypeId.STRING,
          LogicalTypeId.BLOB,
          LogicalTypeId.UUID,
          LogicalTypeId.JSON,
          LogicalTypeId.DATE,
          LogicalTypeId.TIMESTAMP,
          LogicalTypeId.TIMESTAMP_NS,
          LogicalTypeId.TIMESTAMP_MS,
          LogicalTypeId.TIMESTAMP_SEC,
          LogicalTypeId.TIMESTAMP_TZ,
          LogicalTypeId.INTERVAL,
          LogicalTypeId.LIST,
          LogicalTypeId.ARRAY,
          LogicalTypeId.MAP,
          LogicalTypeId.FLOAT,
          LogicalTypeId.SERIAL,
          LogicalTypeId.NODE,
          LogicalTypeId.REL,
          LogicalTypeId.RECURSIVE_REL,
          LogicalTypeId.STRUCT,
          LogicalTypeId.UNION);

  /** Native codes are {@code uint8}, so one slot per possible byte value. */
  private static final int CODE_SPACE = 256;

  private static final LogicalTypeId[] LOGICAL_BY_CODE = new LogicalTypeId[CODE_SPACE];
  private static final PhysicalTypeId[] PHYSICAL_BY_CODE = new PhysicalTypeId[CODE_SPACE];

  static {
    for (LogicalTypeId id : LogicalTypeId.values()) {
      LOGICAL_BY_CODE[id.nativeCode()] = id;
    }
    for (PhysicalTypeId id : PhysicalTypeId.values()) {
      PHYSICAL_BY_CODE[id.nativeCode()] = id;
    }
  }

  private LogicalTypeUtils() {}

  /** The logical type with native code {@code code}, or {@code null} when no row declares it. */
  public static LogicalTypeId logicalOrNull(int code) {
    return code >= 0 && code < CODE_SPACE ? LOGICAL_BY_CODE[code] : null;
  }

  /** The physical type with native code {@code code}, or {@code null} when no row declares it. */
  public static PhysicalTypeId physicalOrNull(int code) {
    return code >= 0 && code < CODE_SPACE ? PHYSICAL_BY_CODE[code] : null;
  }

  /** The logical type with native code {@code code}; an unknown code is a format error. */
  public static LogicalTypeId logicalByCode(int code) {
    LogicalTypeId id = logicalOrNull(code);
    if (id == null) {
      throw new FormatException("unknown logical type code " + code);
    }
    return id;
  }

  /** The physical type with native code {@code code}; an unknown code is a format error. */
  public static PhysicalTypeId physicalByCode(int code) {
    PhysicalTypeId id = physicalOrNull(code);
    if (id == null) {
      throw new FormatException("unknown physical type code " + code);
    }
    return id;
  }

  /** The native name of a logical code, or {@code LOGICAL<code>} when unknown. */
  public static String nameOrUnknown(int logicalCode) {
    LogicalTypeId id = logicalOrNull(logicalCode);
    return id == null ? "LOGICAL<" + logicalCode + ">" : id.name();
  }

  /** The native name of a physical code, or {@code PHYSICAL<code>} when unknown. */
  public static String physicalNameOrUnknown(int physicalCode) {
    PhysicalTypeId id = physicalOrNull(physicalCode);
    return id == null ? "PHYSICAL<" + physicalCode + ">" : id.name();
  }

  /** Whether native treats the type as nested ({@code LogicalTypeUtils::isNested}). */
  public static boolean isNested(LogicalTypeId id) {
    return switch (id) {
      case STRUCT, LIST, ARRAY, UNION, MAP, NODE, REL, RECURSIVE_REL -> true;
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
          INTERNAL_ID,
          UINT128,
          STRING,
          BLOB,
          POINTER,
          UUID,
          JSON ->
          false;
    };
  }

  /**
   * Whether the type is one of native's numerical types ({@code LogicalTypeUtils::isNumerical}).
   */
  public static boolean isNumerical(LogicalTypeId id) {
    return switch (id) {
      case INT64,
          INT32,
          INT16,
          INT8,
          UINT64,
          UINT32,
          UINT16,
          UINT8,
          INT128,
          UINT128,
          DOUBLE,
          FLOAT,
          SERIAL,
          DECIMAL ->
          true;
      case ANY,
          NODE,
          REL,
          RECURSIVE_REL,
          BOOL,
          DATE,
          TIMESTAMP,
          TIMESTAMP_SEC,
          TIMESTAMP_MS,
          TIMESTAMP_NS,
          TIMESTAMP_TZ,
          INTERVAL,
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
}
