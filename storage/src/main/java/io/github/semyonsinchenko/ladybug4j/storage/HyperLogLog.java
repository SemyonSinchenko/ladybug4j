package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;

/**
 * Port of the native {@code storage::HyperLogLog::count} of Ladybug {@code v0.21.1} (taken there
 * from DuckDB): the distinct-value estimate of one persisted column from its register array.
 * Precision {@code P = 6} gives {@code M = 64} one-byte registers; a register holds the trailing
 * zero count plus one of a {@code Q = 58}-bit hash suffix, so valid values are {@code 0..Q + 1}.
 */
public final class HyperLogLog {

  /** Native {@code HyperLogLog::M}: the register count. */
  public static final int REGISTER_COUNT = 64;

  /** Native {@code HyperLogLog::Q}: the hash bits counted by a register. */
  static final int Q = 58;

  private static final double ALPHA = 0.721347520444481703680;

  private HyperLogLog() {}

  /**
   * The native distinct-value estimate of {@code registers}.
   *
   * @throws FormatException naming {@code tableName} and {@code columnName} when the array is not
   *     {@link #REGISTER_COUNT} bytes or a register exceeds {@code Q + 1}
   */
  public static long estimate(byte[] registers, String tableName, String columnName) {
    if (registers == null || registers.length != REGISTER_COUNT) {
      throw new FormatException(
          tableName
              + "."
              + columnName
              + ": HyperLogLog statistics hold "
              + (registers == null ? "no" : registers.length)
              + " registers, expected "
              + REGISTER_COUNT);
    }
    // Native extractCounts: c[k] counts the registers holding k.
    int[] counts = new int[Q + 2];
    for (int i = 0; i < REGISTER_COUNT; i++) {
      int value = registers[i] & 0xFF;
      if (value > Q + 1) {
        throw new FormatException(
            tableName
                + "."
                + columnName
                + ": HyperLogLog register "
                + i
                + " holds "
                + value
                + ", outside 0.."
                + (Q + 1));
      }
      counts[value]++;
    }
    double m = REGISTER_COUNT;
    // Native reads c[Q] here, not the c[Q + 1] of the Redis original; the port keeps it.
    double z = m * tau((m - counts[Q]) / m);
    for (int k = Q; k >= 1; k--) {
      z += counts[k];
      z *= 0.5;
    }
    z += m * sigma(counts[0] / m);
    return roundHalfAwayFromZero(ALPHA * m * m / z);
  }

  /** Native {@code HLLSigma}, from the Redis implementation. */
  private static double sigma(double x) {
    if (x == 1.0) {
      return Double.POSITIVE_INFINITY;
    }
    double zPrime;
    double y = 1;
    double z = x;
    do {
      x *= x;
      zPrime = z;
      z += x * y;
      y += y;
    } while (zPrime != z);
    return z;
  }

  /**
   * Native {@code HLLTau}, from the Redis implementation. Native {@code pow(1 - x, 2)} is computed
   * as a product, the correctly rounded square; glibc {@code pow} is not guaranteed correctly
   * rounded but returns the same value in practice, and the fixture's native estimates agree.
   */
  private static double tau(double x) {
    if (x == 0.0 || x == 1.0) {
      return 0.0;
    }
    double zPrime;
    double y = 1.0;
    double z = 1 - x;
    do {
      x = Math.sqrt(x);
      zPrime = z;
      y *= 0.5;
      double complement = 1 - x;
      z -= complement * complement * y;
    } while (zPrime != z);
    return z / 3;
  }

  /**
   * Native {@code llroundl} of a non-negative estimate; an infinite sigma yields 0. An estimate at
   * or beyond {@code 2^63} (every register saturated) is undefined behaviour natively and saturates
   * here.
   */
  private static long roundHalfAwayFromZero(double value) {
    if (!(value < 0x1p63)) {
      return Long.MAX_VALUE;
    }
    long truncated = (long) value;
    return value - truncated >= 0.5 ? truncated + 1 : truncated;
  }
}
