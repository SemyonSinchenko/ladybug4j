package io.github.semyonsinchenko.ladybug4j.spike.exec;

/**
 * The per-value kernel definitions: static methods on primitives, the form change 105 would build
 * on. A checked operation is a value method plus an overflow predicate over the same operands, so
 * the caller decides what an error does (the interpreter and the fused loops record it; neither
 * throws per value). Every backend calls these methods in the {@link KernelForm#CALL} form; the
 * {@link KernelForm#INLINE} form of {@link JavaEmitter} spells the same bodies out, which is the
 * hand-inlined control of kill criterion K6. Signed 128-bit values are {@code (high, low)} pairs.
 */
public final class Kernels {
  private Kernels() {}

  static final long[] POWERS_OF_TEN = {
    1L,
    10L,
    100L,
    1_000L,
    10_000L,
    100_000L,
    1_000_000L,
    10_000_000L,
    100_000_000L,
    1_000_000_000L,
    10_000_000_000L,
    100_000_000_000L,
    1_000_000_000_000L,
    10_000_000_000_000L,
    100_000_000_000_000L,
    1_000_000_000_000_000L,
    10_000_000_000_000_000L,
    100_000_000_000_000_000L,
    1_000_000_000_000_000_000L
  };

  public static long add(long left, long right) {
    return left + right;
  }

  public static boolean addOverflows(long left, long right, long result) {
    return ((left ^ result) & (right ^ result)) < 0;
  }

  public static long sub(long left, long right) {
    return left - right;
  }

  public static boolean subOverflows(long left, long right, long result) {
    return ((left ^ right) & (left ^ result)) < 0;
  }

  public static long mul(long left, long right) {
    return left * right;
  }

  public static boolean mulOverflows(long left, long right, long result) {
    return Math.multiplyHigh(left, right) != (result >> 63);
  }

  /** {@code value} rescaled down by {@code divisor} (a power of ten), rounding half away from 0. */
  public static long rescaleDown(long value, long divisor) {
    long quotient = value / divisor;
    long remainder = value - quotient * divisor;
    long twice = remainder < 0 ? -remainder * 2 : remainder * 2;
    if (twice >= divisor) {
      quotient += value < 0 ? -1 : 1;
    }
    return quotient;
  }

  public static double addDouble(double left, double right) {
    return left + right;
  }

  public static double subDouble(double left, double right) {
    return left - right;
  }

  public static double mulDouble(double left, double right) {
    return left * right;
  }

  public static long add128Low(long leftLow, long rightLow) {
    return leftLow + rightLow;
  }

  public static long add128High(long leftHigh, long leftLow, long rightHigh, long rightLow) {
    long carry = Long.compareUnsigned(leftLow + rightLow, leftLow) < 0 ? 1L : 0L;
    return leftHigh + rightHigh + carry;
  }

  /** Overflow of a 128-bit sum with the given high words and the computed high word. */
  public static boolean add128Overflows(long leftHigh, long rightHigh, long resultHigh) {
    return ((leftHigh ^ resultHigh) & (rightHigh ^ resultHigh)) < 0;
  }

  public static long sub128Low(long leftLow, long rightLow) {
    return leftLow - rightLow;
  }

  public static long sub128High(long leftHigh, long leftLow, long rightHigh, long rightLow) {
    long borrow = Long.compareUnsigned(leftLow, rightLow) < 0 ? 1L : 0L;
    return leftHigh - rightHigh - borrow;
  }

  public static boolean sub128Overflows(long leftHigh, long rightHigh, long resultHigh) {
    return ((leftHigh ^ rightHigh) & (leftHigh ^ resultHigh)) < 0;
  }

  /** Signed three-way comparison of two 128-bit values. */
  public static int compare128(long leftHigh, long leftLow, long rightHigh, long rightLow) {
    return leftHigh != rightHigh
        ? Long.compare(leftHigh, rightHigh)
        : Long.compareUnsigned(leftLow, rightLow);
  }

  /** The probe hash of an {@code INT64} key; the caller masks it to the table capacity. */
  public static long hash(long key) {
    long h = key * 0x9E3779B97F4A7C15L;
    return h ^ (h >>> 32);
  }
}
