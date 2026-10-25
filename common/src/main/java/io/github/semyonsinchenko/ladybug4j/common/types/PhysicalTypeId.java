package io.github.semyonsinchenko.ladybug4j.common.types;

import io.github.semyonsinchenko.ladybug4j.common.compat.StableCode;

/**
 * Native {@code common::PhysicalTypeID} of Ladybug {@code v0.21.1} with its {@code uint8} codes:
 * the in-memory representation a logical type executes as. The codes equal the {@code PHYSICAL_*}
 * constants of {@link io.github.semyonsinchenko.ladybug4j.common.compat.ser.SerializedLogicalType},
 * so there is one native physical vocabulary.
 */
public enum PhysicalTypeId implements StableCode {
  ANY(0),
  BOOL(1),
  INT64(2),
  INT32(3),
  INT16(4),
  INT8(5),
  UINT64(6),
  UINT32(7),
  UINT16(8),
  UINT8(9),
  INT128(10),
  DOUBLE(11),
  FLOAT(12),
  INTERVAL(13),
  INTERNAL_ID(14),
  ALP_EXCEPTION_FLOAT(15),
  ALP_EXCEPTION_DOUBLE(16),
  UINT128(17),
  STRING(20),
  JSON(21),
  LIST(22),
  ARRAY(23),
  STRUCT(24),
  POINTER(25);

  private final int nativeCode;

  PhysicalTypeId(int nativeCode) {
    this.nativeCode = nativeCode;
  }

  @Override
  public int stableCode() {
    return nativeCode;
  }

  @Override
  public String stableName() {
    return name();
  }
}
