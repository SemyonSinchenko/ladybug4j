package io.github.semyonsinchenko.ladybug4j.common.types;

import io.github.semyonsinchenko.ladybug4j.common.compat.StableCode;
import java.util.List;

/**
 * Native {@code common::LogicalTypeID} of Ladybug {@code v0.21.1} with its {@code uint8} codes and
 * {@code LogicalTypeUtils::toString} names. The whole native enumeration is listed because native
 * diagnostics render every registered overload (for example the {@code COUNT} argument-mismatch
 * message); which identities Ladybug4j can type expressions with is decided by {@link LogicalType}
 * and the binder, not by this vocabulary.
 */
public enum LogicalTypeId implements StableCode {
  ANY(0, PhysicalTypeId.ANY),
  NODE(10, PhysicalTypeId.STRUCT),
  REL(11, PhysicalTypeId.STRUCT),
  RECURSIVE_REL(12, PhysicalTypeId.STRUCT),
  SERIAL(13, PhysicalTypeId.INT64),
  BOOL(22, PhysicalTypeId.BOOL),
  INT64(23, PhysicalTypeId.INT64),
  INT32(24, PhysicalTypeId.INT32),
  INT16(25, PhysicalTypeId.INT16),
  INT8(26, PhysicalTypeId.INT8),
  UINT64(27, PhysicalTypeId.UINT64),
  UINT32(28, PhysicalTypeId.UINT32),
  UINT16(29, PhysicalTypeId.UINT16),
  UINT8(30, PhysicalTypeId.UINT8),
  INT128(31, PhysicalTypeId.INT128),
  DOUBLE(32, PhysicalTypeId.DOUBLE),
  FLOAT(33, PhysicalTypeId.FLOAT),
  DATE(34, PhysicalTypeId.INT32),
  TIMESTAMP(35, PhysicalTypeId.INT64),
  TIMESTAMP_SEC(36, PhysicalTypeId.INT64),
  TIMESTAMP_MS(37, PhysicalTypeId.INT64),
  TIMESTAMP_NS(38, PhysicalTypeId.INT64),
  TIMESTAMP_TZ(39, PhysicalTypeId.INT64),
  INTERVAL(40, PhysicalTypeId.INTERVAL),
  /** Physical width depends on the precision in its extra type info, so it has no fixed form. */
  DECIMAL(41, null),
  INTERNAL_ID(42, PhysicalTypeId.INTERNAL_ID),
  UINT128(43, PhysicalTypeId.UINT128),
  STRING(50, PhysicalTypeId.STRING),
  BLOB(51, PhysicalTypeId.STRING),
  LIST(52, PhysicalTypeId.LIST),
  ARRAY(53, PhysicalTypeId.ARRAY),
  STRUCT(54, PhysicalTypeId.STRUCT),
  MAP(55, PhysicalTypeId.LIST),
  UNION(56, PhysicalTypeId.STRUCT),
  POINTER(58, PhysicalTypeId.POINTER),
  UUID(59, PhysicalTypeId.INT128),
  JSON(60, PhysicalTypeId.JSON);

  /**
   * Native {@code LogicalTypeUtils::getAllValidLogicTypeIDs} order (overload registration order).
   */
  public static final List<LogicalTypeId> ALL_VALID =
      List.of(
          INTERNAL_ID,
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
          UINT128,
          DOUBLE,
          STRING,
          BLOB,
          UUID,
          JSON,
          DATE,
          TIMESTAMP,
          TIMESTAMP_NS,
          TIMESTAMP_MS,
          TIMESTAMP_SEC,
          TIMESTAMP_TZ,
          INTERVAL,
          LIST,
          ARRAY,
          MAP,
          FLOAT,
          SERIAL,
          NODE,
          REL,
          RECURSIVE_REL,
          STRUCT,
          UNION);

  private final int nativeCode;
  private final PhysicalTypeId physicalType;

  LogicalTypeId(int nativeCode, PhysicalTypeId physicalType) {
    this.nativeCode = nativeCode;
    this.physicalType = physicalType;
  }

  @Override
  public int stableCode() {
    return nativeCode;
  }

  @Override
  public String stableName() {
    return name();
  }

  /** Native {@code LogicalType::getPhysicalType}, or {@code null} for {@link #DECIMAL}. */
  public PhysicalTypeId physicalType() {
    return physicalType;
  }

  /** Whether native treats the type as nested ({@code LogicalTypeUtils::isNested}). */
  public boolean isNested() {
    return switch (this) {
      case STRUCT, LIST, ARRAY, UNION, MAP, NODE, REL, RECURSIVE_REL -> true;
      default -> false;
    };
  }

  /**
   * Whether the type is one of native's numerical types ({@code LogicalTypeUtils::isNumerical}).
   */
  public boolean isNumerical() {
    return switch (this) {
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
      default -> false;
    };
  }
}
