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
   * The bits of a {@code DOUBLE} order key (order_by_key_encoder.cpp): all inverted when the value
   * is {@code < 0}, otherwise the sign bit flipped, then inverted by {@code mask}. So {@code -0.0}
   * sorts first, a NaN with the sign bit clear after {@code +inf}, and one with the sign bit set
   * among the negative values, as native's.
   */
  public static long normalizeDouble(double value, long mask) {
    long bits = Double.doubleToRawLongBits(value);
    // Branch-free (change 135.13: random signs mispredicted the branch on every other row).
    // value < 0 exactly when the sign bit is set and 0 < magnitude <= +inf: not -0.0, not a NaN.
    long magnitude = bits & Long.MAX_VALUE;
    long negative = (bits >> 63) & (-magnitude >> 63) & ((magnitude - 0x7FF0000000000001L) >> 63);
    return (bits ^ (negative | Long.MIN_VALUE)) ^ mask;
  }

  /** The bits of a {@code FLOAT} order key; see {@link #normalizeDouble}. */
  public static int normalizeFloat(float value, int mask) {
    int bits = Float.floatToRawIntBits(value);
    int magnitude = bits & Integer.MAX_VALUE;
    int negative = (bits >> 31) & (-magnitude >> 31) & ((magnitude - 0x7F800001) >> 31);
    return (bits ^ (negative | Integer.MIN_VALUE)) ^ mask;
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
