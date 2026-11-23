package io.github.semyonsinchenko.ladybug4j.function.kernel;

/**
 * The per-value normalization of an ORDER BY key: the sign flip that makes a signed integer compare
 * as unsigned bytes, and the descending inversion. Unsigned widths already compare as unsigned
 * bytes and are only inverted. The byte movement around it — the null byte, the null pattern, the
 * big-endian stores, and the string prefix — stays with the value-form owners.
 *
 * <p>Shape rule: see {@link ComparisonDefinitions}; every method is a definition.
 */
public final class OrderKeyDefinitions {

  private OrderKeyDefinitions() {}

  /** A signed 64-bit value, its sign bit flipped, then inverted by {@code mask} (0 or all ones). */
  public static long normalizeInt64(long value, long mask) {
    return (value ^ Long.MIN_VALUE) ^ mask;
  }

  /** A signed 32-bit value, its sign bit flipped, then inverted by {@code mask} (0 or all ones). */
  public static int normalizeInt32(int value, int mask) {
    return (value ^ Integer.MIN_VALUE) ^ mask;
  }

  /**
   * The 16-bit pattern of a Boolean order key: {@code 0x0001} or {@code 0x0000}, inverted by {@code
   * mask} ({@code 0xFFFF} when descending).
   */
  public static short normalizeBool(boolean value, int mask) {
    return (short) ((value ? 0x0001 : 0) ^ mask);
  }

  /** A 16-bit value, its sign bit flipped, then inverted by {@code mask} (0 or all ones). */
  public static short normalizeInt16(short value, int mask) {
    return (short) ((value ^ 0x8000) ^ mask);
  }

  /** An 8-bit value, its sign bit flipped, then inverted by {@code mask} (0 or all ones). */
  public static byte normalizeInt8(byte value, int mask) {
    return (byte) ((value ^ 0x80) ^ mask);
  }

  /** An unsigned 64-bit value, inverted by {@code mask} (0 or all ones). */
  public static long normalizeUInt64(long value, long mask) {
    return value ^ mask;
  }

  /** An unsigned 32-bit value, inverted by {@code mask} (0 or all ones). */
  public static int normalizeUInt32(int value, int mask) {
    return value ^ mask;
  }

  /** An unsigned 16-bit value, inverted by {@code mask} (0 or all ones). */
  public static short normalizeUInt16(short value, int mask) {
    return (short) (value ^ mask);
  }

  /** An unsigned 8-bit value, inverted by {@code mask} (0 or all ones). */
  public static byte normalizeUInt8(byte value, int mask) {
    return (byte) (value ^ mask);
  }

  /**
   * The bits of a {@code DOUBLE} order key in the total order of {@link Double#compare} (change
   * 135.17 D3, {@code beyond-native}): every NaN, of any sign and payload, is first replaced by the
   * canonical NaN; then all bits are inverted when the sign bit is set, otherwise only the sign bit
   * is flipped; then all are inverted by {@code mask}. So the keys order numerically, -0.0 before
   * 0.0, and every NaN after {@code +inf} and equal to every other NaN. Native's encoder inverts by
   * {@code value < 0} instead, which puts -0.0 first and a NaN with the sign bit set among the
   * negative values.
   */
  public static long normalizeDouble(double value, long mask) {
    long bits = Double.doubleToRawLongBits(value);
    // Branch-free (change 135.13: random signs mispredicted the branch on every other row).
    // nan is all ones exactly when the magnitude exceeds +inf.
    long nan = (0x7FF0000000000000L - (bits & Long.MAX_VALUE)) >> 63;
    long canonical = (bits & ~nan) | (0x7FF8000000000000L & nan);
    return (canonical ^ ((canonical >> 63) | Long.MIN_VALUE)) ^ mask;
  }

  /**
   * The bits of a {@code FLOAT} order key, in the order of {@link Float#compare}; see {@link
   * #normalizeDouble}.
   */
  public static int normalizeFloat(float value, int mask) {
    int bits = Float.floatToRawIntBits(value);
    int nan = (0x7F800000 - (bits & Integer.MAX_VALUE)) >> 31;
    int canonical = (bits & ~nan) | (0x7FC00000 & nan);
    return (canonical ^ ((canonical >> 31) | Integer.MIN_VALUE)) ^ mask;
  }

  /**
   * The high word of an {@code INT128} order key: the sign flipped, as {@link #normalizeInt64}. The
   * low word follows unsigned, through {@link #normalizeInt128Low}.
   */
  public static long normalizeInt128High(long high, long mask) {
    return (high ^ Long.MIN_VALUE) ^ mask;
  }

  /** The low word of an {@code INT128} order key, which already compares unsigned. */
  public static long normalizeInt128Low(long low, long mask) {
    return low ^ mask;
  }

  /** The high word of a {@code UINT128} order key. */
  public static long normalizeUInt128High(long high, long mask) {
    return high ^ mask;
  }

  /** The low word of a {@code UINT128} order key. */
  public static long normalizeUInt128Low(long low, long mask) {
    return low ^ mask;
  }
}
