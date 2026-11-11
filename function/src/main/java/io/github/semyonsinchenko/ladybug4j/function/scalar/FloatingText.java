package io.github.semyonsinchenko.ladybug4j.function.scalar;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * Native's text of a floating value: C++ {@code std::to_string(double)}, that is {@code %f} (
 * {@code src/include/common/type_utils.h} at {@code v0.22.1}), used by value text, literal names,
 * and cast failure messages. A {@code FLOAT} is widened to {@code double} first, exactly, as native
 * promotes it.
 *
 * <p>The digits are the exact binary value rounded half-even to six places, the sign kept for
 * values that round to zero and for {@code -0.0}, and {@code inf}, {@code -inf}, {@code nan} or
 * {@code -nan} (sign bit set) for non-finite values. {@code String.format("%f")} differs: it rounds
 * the shortest decimal representation half-up, so it prints {@code 5e-7} as {@code 0.000001} and
 * {@code 1e23} as {@code 100000000000000000000000.000000}.
 */
public final class FloatingText {

  private FloatingText() {}

  /** The native {@code %f} text of {@code value}. */
  public static String fixed(double value) {
    StringBuilder out = new StringBuilder();
    appendFixed(out, value);
    return out.toString();
  }

  /** Appends the native {@code %f} text of {@code value}. */
  public static void appendFixed(StringBuilder out, double value) {
    boolean negative = (Double.doubleToRawLongBits(value) & Long.MIN_VALUE) != 0;
    if (negative) {
      out.append('-');
    }
    if (Double.isNaN(value)) {
      out.append("nan");
    } else if (Double.isInfinite(value)) {
      out.append("inf");
    } else {
      out.append(
          new BigDecimal(Math.abs(value)).setScale(6, RoundingMode.HALF_EVEN).toPlainString());
    }
  }
}
