package io.github.semyonsinchenko.ladybug4j.function;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import java.math.BigInteger;

/**
 * The value ranges of the integer types, {@code INT128} and {@code UINT128} included, by their
 * physical width and signedness. A {@code SERIAL} value has the {@code INT64} range.
 */
public final class IntegerRanges {

  private IntegerRanges() {}

  /** Whether {@code type} is an unsigned integer type. */
  public static boolean unsigned(LogicalTypeId type) {
    return switch (type.physicalType()) {
      case UINT128, UINT64, UINT32, UINT16, UINT8 -> true;
      case ANY,
          BOOL,
          INT64,
          INT32,
          INT16,
          INT8,
          INT128,
          DOUBLE,
          FLOAT,
          INTERVAL,
          INTERNAL_ID,
          ALP_EXCEPTION_FLOAT,
          ALP_EXCEPTION_DOUBLE,
          STRING,
          JSON,
          LIST,
          ARRAY,
          STRUCT,
          POINTER ->
          false;
    };
  }

  /** The smallest value of the integer type. */
  public static BigInteger min(LogicalTypeId type) {
    return unsigned(type) ? BigInteger.ZERO : BigInteger.ONE.shiftLeft(bits(type) - 1).negate();
  }

  /** The largest value of the integer type. */
  public static BigInteger max(LogicalTypeId type) {
    int bits = bits(type);
    return (unsigned(type) ? BigInteger.ONE.shiftLeft(bits) : BigInteger.ONE.shiftLeft(bits - 1))
        .subtract(BigInteger.ONE);
  }

  /** Whether every value of {@code inner} is a value of {@code outer}. */
  public static boolean contains(LogicalTypeId outer, LogicalTypeId inner) {
    return min(outer).compareTo(min(inner)) <= 0 && max(outer).compareTo(max(inner)) >= 0;
  }

  /** Whether {@code value} is a value of the integer type. */
  public static boolean contains(LogicalTypeId type, BigInteger value) {
    return min(type).compareTo(value) <= 0 && max(type).compareTo(value) >= 0;
  }

  private static int bits(LogicalTypeId type) {
    PhysicalTypeId physical = type.physicalType();
    if (physical == null || physical.width() <= 0) {
      throw new IllegalArgumentException(type + " has no fixed integer width");
    }
    return physical.width() * 8;
  }
}
