package io.github.semyonsinchenko.ladybug4j.function.kernel;

/**
 * The per-value normalization of an ORDER BY key: the sign flip that makes a signed integer compare
 * as unsigned bytes, and the descending inversion. The byte movement around it — the null byte, the
 * null pattern, the big-endian stores, and the string prefix — stays with the value-form owners.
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
}
