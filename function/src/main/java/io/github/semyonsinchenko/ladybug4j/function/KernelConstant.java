package io.github.semyonsinchenko.ladybug4j.function;

/**
 * One trailing {@code long} argument of a decimal definition, derived once from the bound types of
 * the expression: the kernel passes it per batch and a fused stage inlines it as a literal. A
 * 128-bit constant is two arguments, low word first.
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
  /** The source decimal's scale, read by the failure message of a cast between decimals. */
  SOURCE_SCALE
}
