package io.github.semyonsinchenko.ladybug4j.function.scalar;

import io.github.semyonsinchenko.ladybug4j.common.types.internal.Int128Math;

/**
 * Native's name of a decimal type, read back from the precision bound {@code 10^p} and the scale
 * factor {@code 10^s} a decimal definition receives. Only failure messages call it.
 */
public final class DecimalText {

  private DecimalText() {}

  /** {@code DECIMAL(p, s)}, as native's {@code LogicalType::toString} prints it. */
  public static String typeName(long boundLow, long boundHigh, long factorLow, long factorHigh) {
    return "DECIMAL("
        + Int128Math.powerOfTenExponent(boundLow, boundHigh)
        + ", "
        + Int128Math.powerOfTenExponent(factorLow, factorHigh)
        + ")";
  }
}
