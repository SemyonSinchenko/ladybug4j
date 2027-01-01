package io.github.semyonsinchenko.ladybug4j.function;

/**
 * One trailing {@code long} argument of a decimal or exact-comparison definition, derived once from
 * the bound types of the expression: the kernel passes it per batch and a fused stage inlines it as
 * a literal. A 128-bit constant is two arguments, low word first.
 *
 * <p>Lifetime: immutable registry metadata ({@code IMMUTABLE_PLAN}).
 */
public enum KernelConstant {
  /** {@code 10^p} of the decimal result's precision. */
  BOUND,
  BOUND_LOW,
  BOUND_HIGH,
  /**
   * {@code 10^k}: the target scale of a cast to a decimal, the source scale of a cast from one, and
   * the scale difference of a cast between decimals.
   */
  FACTOR,
  FACTOR_LOW,
  FACTOR_HIGH,
  /**
   * The {@code DivisorMagic} magic number and shift of a one-word {@code FACTOR} that a definition
   * divides by ({@code FLOOR}, {@code CEIL}, casts from a decimal to an integer, downscaling
   * casts): a multiply-high replaces the division per row; 0 for the factor 1, which divides.
   */
  FACTOR_MAGIC,
  FACTOR_SHIFT,
  /**
   * The {@code DivisorMagic.int128Reciprocal} and {@code int128Shift} of a two-word factor that a
   * 128-bit computation divides by; 0 for the factor 1 and for factors of 2^63 or more, which
   * divide.
   */
  FACTOR_RECIPROCAL,
  FACTOR_RECIPROCAL_SHIFT,
  /** The source decimal's scale, read by the failure message of a cast between decimals. */
  SOURCE_SCALE,
  /**
   * The power of ten a decimal quotient's dividend is scaled by, {@code s - s1 + s2} for operands
   * at scales {@code s1} and {@code s2} and a quotient at scale {@code s}: never negative, and
   * above 38 for some quotients, so it is an exponent rather than a factor.
   */
  EXPONENT,
  /**
   * {@code s2 - s1} of a decimal remainder's operands at scales {@code s1} and {@code s2}: a
   * positive difference scales the dividend by {@code 10^d}, a negative one the divisor by {@code
   * 10^-d}, bringing both to the larger scale.
   */
  SCALE_DIFFERENCE,
  /**
   * {@code 10^k} of an exact comparison between operands at different scales: the left operand's
   * factor is {@code 10^(s_right - s_left)} when the right scale is larger, else 1, and the right
   * operand's the converse, so one of them is 1. A non-decimal has scale 0.
   */
  LEFT_FACTOR_LOW,
  LEFT_FACTOR_HIGH,
  RIGHT_FACTOR_LOW,
  RIGHT_FACTOR_HIGH
}
