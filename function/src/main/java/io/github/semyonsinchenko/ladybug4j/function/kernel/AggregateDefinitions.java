package io.github.semyonsinchenko.ladybug4j.function.kernel;

import io.github.semyonsinchenko.ladybug4j.common.types.internal.Int128Math;

/**
 * The per-value state steps of {@code COUNT_STAR}, {@code COUNT}, {@code SUM} and {@code AVG}: the
 * interpreted update loops of {@code AggregateFunction} and the generated aggregate stages call
 * these methods, so neither adds into a count or sum state by itself.
 *
 * <p>A sum state is a 128-bit word pair, signed over the signed argument types and unsigned over
 * the unsigned ones; a step is split into its low and high word, as the 128-bit arithmetic
 * definitions are. An integer argument is passed widened to 64 bits by the caller (a signed value
 * sign-extended, an unsigned one zero-extended), because the physical type decides. The
 * multiplicity is never negative. A floating sum is a Neumaier-compensated {@code double} pair
 * (sum, compensation) whose value is {@code sum + compensation}; a value of multiplicity {@code m}
 * is one term {@code value * m}, rounded once, where native adds it {@code m} times in row order.
 *
 * <p>Each step has an overflow test, a definition of its own, which the caller evaluates before the
 * step and which raises on its failure path only: a sum with native's {@code Int128_t::Add} or
 * {@code UInt128_t::Add} message, a count with Ladybug4j's own message, which native's wrapping
 * {@code uint64} counts lack. A hot loop thus carries one predictable branch per value and no
 * error-sink state, as the loops did before the steps were definitions.
 *
 * <p>Shape rule: as {@link HashDefinitions}.
 */
public final class AggregateDefinitions {

  private AggregateDefinitions() {}

  /** A count plus {@code amount} rows. */
  public static long addCount(long count, long amount) {
    return count + amount;
  }

  /** Whether {@link #addCount} leaves the signed 64-bit range; {@code amount} is never negative. */
  public static boolean addCountOverflows(long count, long amount) {
    return count + amount < count;
  }

  /** {@code valid} rows counted {@code multiplicity} times each. */
  public static long multiplyCount(long valid, long multiplicity) {
    return valid * multiplicity;
  }

  /** Whether {@link #multiplyCount} leaves the signed 64-bit range. */
  public static boolean multiplyCountOverflows(long valid, long multiplicity) {
    return Math.multiplyHigh(valid, multiplicity) != 0 || valid * multiplicity < 0;
  }

  /** The low word of a signed sum plus the signed {@code value} times {@code multiplicity}. */
  public static long sumSignedLow(long sumLow, long sumHigh, long value, long multiplicity) {
    return Int128Math.addLow(sumLow, value * multiplicity);
  }

  /** The high word of {@link #sumSignedLow}. */
  public static long sumSignedHigh(long sumLow, long sumHigh, long value, long multiplicity) {
    return Int128Math.addHigh(
        sumLow, sumHigh, value * multiplicity, Math.multiplyHigh(value, multiplicity));
  }

  /** Whether the signed step leaves {@code INT128}. */
  public static boolean sumSignedOverflows(
      long sumLow, long sumHigh, long value, long multiplicity) {
    return Int128Math.addOverflows(
        sumLow, sumHigh, value * multiplicity, Math.multiplyHigh(value, multiplicity));
  }

  /** The low word of an unsigned sum plus the unsigned {@code value} times {@code multiplicity}. */
  public static long sumUnsignedLow(long sumLow, long sumHigh, long value, long multiplicity) {
    return Int128Math.addLow(sumLow, value * multiplicity);
  }

  /** The high word of {@link #sumUnsignedLow}. */
  public static long sumUnsignedHigh(long sumLow, long sumHigh, long value, long multiplicity) {
    return Int128Math.addHigh(
        sumLow, sumHigh, value * multiplicity, Math.unsignedMultiplyHigh(value, multiplicity));
  }

  /** Whether the unsigned step passes {@code 2^128 - 1}. */
  public static boolean sumUnsignedOverflows(
      long sumLow, long sumHigh, long value, long multiplicity) {
    return Int128Math.unsignedAddOverflows(
        sumLow, sumHigh, value * multiplicity, Math.unsignedMultiplyHigh(value, multiplicity));
  }

  /**
   * The low word of a signed sum plus the {@code INT128} {@code (low, high)} times multiplicity.
   */
  public static long sumInt128Low(
      long sumLow, long sumHigh, long low, long high, long multiplicity) {
    return Int128Math.addLow(sumLow, low * multiplicity);
  }

  /** The high word of {@link #sumInt128Low}. */
  public static long sumInt128High(
      long sumLow, long sumHigh, long low, long high, long multiplicity) {
    return Int128Math.addHigh(
        sumLow, sumHigh, low * multiplicity, Int128Math.multiplyHigh(low, high, multiplicity, 0L));
  }

  /** Whether the {@code INT128} step's product or sum leaves {@code INT128}. */
  public static boolean sumInt128Overflows(
      long sumLow, long sumHigh, long low, long high, long multiplicity) {
    return Int128Math.multiplyOverflows(low, high, multiplicity, 0L)
        || Int128Math.addOverflows(
            sumLow,
            sumHigh,
            low * multiplicity,
            Int128Math.multiplyHigh(low, high, multiplicity, 0L));
  }

  /** The low word of an unsigned sum plus the {@code UINT128} {@code (low, high)} times m. */
  public static long sumUInt128Low(
      long sumLow, long sumHigh, long low, long high, long multiplicity) {
    return Int128Math.addLow(sumLow, Int128Math.multiplyLow(low, multiplicity));
  }

  /** The high word of {@link #sumUInt128Low}. */
  public static long sumUInt128High(
      long sumLow, long sumHigh, long low, long high, long multiplicity) {
    return Int128Math.addHigh(
        sumLow,
        sumHigh,
        Int128Math.multiplyLow(low, multiplicity),
        Int128Math.multiplyHigh(low, high, multiplicity, 0L));
  }

  /** Whether the {@code UINT128} step's product or sum passes {@code 2^128 - 1}. */
  public static boolean sumUInt128Overflows(
      long sumLow, long sumHigh, long low, long high, long multiplicity) {
    return Int128Math.unsignedMultiplyOverflows(low, high, multiplicity, 0L)
        || Int128Math.unsignedAddOverflows(
            sumLow,
            sumHigh,
            Int128Math.multiplyLow(low, multiplicity),
            Int128Math.multiplyHigh(low, high, multiplicity, 0L));
  }

  /**
   * The sum word of a compensated {@code double} sum plus {@code term}; {@link
   * #compensatedCompensation} gives the compensation word of the same step, computed from the words
   * before it. A NaN sum stays that NaN, quieted, whatever the term, as native's {@code sum +=
   * term} keeps its left NaN on x86-64; Java's order of the addition depends on the JIT tier.
   */
  public static double compensatedSum(double sum, double compensation, double term) {
    return sum != sum ? sum + sum : sum + term;
  }

  /**
   * The compensation word of a compensated {@code double} sum plus {@code term} (Neumaier). Once
   * the sum is infinite or NaN the compensation stops changing, so the value stays the plain sum's.
   */
  public static double compensatedCompensation(double sum, double compensation, double term) {
    double next = sum + term;
    double lost = Math.abs(sum) >= Math.abs(term) ? (sum - next) + term : (term - next) + sum;
    return Double.isFinite(next) ? compensation + lost : compensation;
  }

  /** The value of a compensated {@code double} sum. */
  public static double compensatedValue(double sum, double compensation) {
    return Double.isFinite(sum) ? sum + compensation : sum;
  }
}
