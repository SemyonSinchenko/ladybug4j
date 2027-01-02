package io.github.semyonsinchenko.ladybug4j.function.kernel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import io.github.semyonsinchenko.ladybug4j.common.types.internal.Int128Math;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import org.junit.jupiter.api.Test;

/**
 * The {@code ByMagic} divisions and remainders agree with their plain overloads, value and failure,
 * for every signed width over edge and random operands, and the divisors without a reciprocal fall
 * back to the plain overload.
 */
class DivisorMagicTest {

  private static final long SEED = 0x5EED_0057L;

  private static List<Long> divisors(long min, long max) {
    List<Long> divisors = new ArrayList<>();
    for (long d : new long[] {0, 1, -1, 2, -2, 3, -3, 5, 7, -7, 10, 11, 13, 97, 100, 127, 1000}) {
      divisors.add(d);
    }
    for (long d : new long[] {1_000_003, 1_000_000_007, -1_000_000_007, 6_700_417}) {
      divisors.add(d);
    }
    for (int k = 1; k < 64; k++) {
      divisors.add(1L << k);
      divisors.add(-(1L << k));
      divisors.add((1L << k) - 1);
      divisors.add((1L << k) + 1);
    }
    divisors.add(Long.MAX_VALUE);
    divisors.add(Long.MIN_VALUE);
    divisors.add(Long.MIN_VALUE + 1);
    SplittableRandom random = new SplittableRandom(SEED);
    for (int i = 0; i < 400; i++) {
      divisors.add(random.nextLong() >> random.nextInt(64));
    }
    divisors.add(min);
    divisors.add(max);
    divisors.add(min + 1);
    divisors.removeIf(d -> d < min || d > max);
    return divisors;
  }

  private static List<Long> dividends(long min, long max) {
    List<Long> dividends = new ArrayList<>(List.of(0L, 1L, -1L, 2L, -2L, 7L, -7L, 99L, -99L));
    dividends.addAll(List.of(min, max, min + 1, max - 1));
    SplittableRandom random = new SplittableRandom(SEED + 1);
    for (int i = 0; i < 600; i++) {
      long value = random.nextLong() >> random.nextInt(64);
      if (value >= min && value <= max) {
        dividends.add(value);
      }
    }
    return dividends;
  }

  @Test
  void int64AgreesWithThePlainOverloads() {
    for (long d : divisors(Long.MIN_VALUE, Long.MAX_VALUE)) {
      long magic = DivisorMagic.magic(d);
      int shift = DivisorMagic.shift(d);
      for (long x : dividends(Long.MIN_VALUE, Long.MAX_VALUE)) {
        String what = x + " by " + d;
        ErrorSink plain = new ErrorSink();
        ErrorSink reduced = new ErrorSink();
        assertEquals(
            ArithmeticDefinitions.divide(x, d, plain),
            ArithmeticDefinitions.divideByMagic(x, d, magic, shift, reduced),
            what);
        assertEquals(plain.takeFailure(), reduced.takeFailure(), what);
        assertEquals(
            ArithmeticDefinitions.modulo(x, d, plain),
            ArithmeticDefinitions.moduloByMagic(x, d, magic, shift, reduced),
            what);
        assertEquals(plain.takeFailure(), reduced.takeFailure(), what);
      }
    }
  }

  @Test
  void int32AgreesWithThePlainOverloads() {
    for (long divisor : divisors(Integer.MIN_VALUE, Integer.MAX_VALUE)) {
      int d = (int) divisor;
      long magic = DivisorMagic.magic(d);
      int shift = DivisorMagic.shift(d);
      for (long dividend : dividends(Integer.MIN_VALUE, Integer.MAX_VALUE)) {
        int x = (int) dividend;
        String what = x + " by " + d;
        ErrorSink plain = new ErrorSink();
        ErrorSink reduced = new ErrorSink();
        assertEquals(
            ArithmeticDefinitions.divideInt32(x, d, plain),
            ArithmeticDefinitions.divideInt32ByMagic(x, d, magic, shift, reduced),
            what);
        assertEquals(plain.takeFailure(), reduced.takeFailure(), what);
        assertEquals(
            ArithmeticDefinitions.moduloInt32(x, d, plain),
            ArithmeticDefinitions.moduloInt32ByMagic(x, d, magic, shift, reduced),
            what);
        assertEquals(plain.takeFailure(), reduced.takeFailure(), what);
      }
    }
  }

  @Test
  void int16AndInt8AgreeWithThePlainOverloadsOnEveryOperand() {
    for (int d = Short.MIN_VALUE; d <= Short.MAX_VALUE; d += 37) {
      checkInt16((short) d);
    }
    for (short d : new short[] {Short.MIN_VALUE, -1, 0, 1, 2, 3, 7, 10, Short.MAX_VALUE}) {
      checkInt16(d);
    }
    for (int d = Byte.MIN_VALUE; d <= Byte.MAX_VALUE; d++) {
      long magic = DivisorMagic.magic(d);
      int shift = DivisorMagic.shift(d);
      for (int x = Byte.MIN_VALUE; x <= Byte.MAX_VALUE; x++) {
        String what = x + " by " + d;
        ErrorSink plain = new ErrorSink();
        ErrorSink reduced = new ErrorSink();
        assertEquals(
            ArithmeticDefinitions.divideInt8((byte) x, (byte) d, plain),
            ArithmeticDefinitions.divideInt8ByMagic((byte) x, (byte) d, magic, shift, reduced),
            what);
        assertEquals(plain.takeFailure(), reduced.takeFailure(), what);
        assertEquals(
            ArithmeticDefinitions.moduloInt8((byte) x, (byte) d, plain),
            ArithmeticDefinitions.moduloInt8ByMagic((byte) x, (byte) d, magic, shift, reduced),
            what);
        assertEquals(plain.takeFailure(), reduced.takeFailure(), what);
      }
    }
  }

  private static void checkInt16(short d) {
    long magic = DivisorMagic.magic(d);
    int shift = DivisorMagic.shift(d);
    for (int x = Short.MIN_VALUE; x <= Short.MAX_VALUE; x += 7) {
      String what = x + " by " + d;
      ErrorSink plain = new ErrorSink();
      ErrorSink reduced = new ErrorSink();
      assertEquals(
          ArithmeticDefinitions.divideInt16((short) x, d, plain),
          ArithmeticDefinitions.divideInt16ByMagic((short) x, d, magic, shift, reduced),
          what);
      assertEquals(plain.takeFailure(), reduced.takeFailure(), what);
      assertEquals(
          ArithmeticDefinitions.moduloInt16((short) x, d, plain),
          ArithmeticDefinitions.moduloInt16ByMagic((short) x, d, magic, shift, reduced),
          what);
      assertEquals(plain.takeFailure(), reduced.takeFailure(), what);
    }
  }

  @Test
  void onlyDivisorsWithoutAReciprocalHaveMagicZero() {
    for (long d : new long[] {0, 1, -1, Long.MIN_VALUE}) {
      assertEquals(0, DivisorMagic.magic(d), "divisor " + d);
    }
    for (long d : divisors(Long.MIN_VALUE, Long.MAX_VALUE)) {
      if (d != 0 && d != 1 && d != -1 && d != Long.MIN_VALUE) {
        assertNotEquals(0, DivisorMagic.magic(d), "divisor " + d);
      }
    }
  }

  /**
   * The factor divisions of the decimal definitions: every power of ten a one-word computation
   * divides by (10^0 .. 10^18) through its magic number, and every one a two-word computation
   * divides by (10^0 .. 10^38) through its {@code int128Reciprocal}, equal the plain division over
   * edge and random dividends, remainder test included. Only the factor 1, and the two-word factors
   * of 2^63 or more (10^19 and up), have no reciprocal and divide.
   */
  @Test
  void factorDivisionsAgreeWithPlainDivisionForEveryPowerOfTen() {
    List<Long> dividends = dividends(Long.MIN_VALUE, Long.MAX_VALUE);
    for (int k = 0; k <= 18; k++) {
      long factor = Int128Math.pow10Low(k);
      long magic = DivisorMagic.magic(factor);
      long shift = DivisorMagic.shift(factor);
      assertEquals(k == 0, magic == 0, "10^" + k);
      for (long x : dividends) {
        for (long value : new long[] {x, x / 1000, x % 1_000_000_007L, x / factor * factor}) {
          assertEquals(
              value / factor,
              DivisorMagic.divideByFactor(value, factor, magic, shift),
              value + " / 10^" + k);
        }
      }
    }
    for (int k = 0; k <= 38; k++) {
      long factorLow = Int128Math.pow10Low(k);
      long factorHigh = Int128Math.pow10High(k);
      long reciprocal = DivisorMagic.int128Reciprocal(factorLow, factorHigh);
      long shift = DivisorMagic.int128Shift(factorLow, factorHigh);
      assertEquals(k == 0 || k >= 19, reciprocal == 0, "10^" + k);
      for (long[] x : int128Dividends()) {
        String what = "(" + x[0] + ", " + x[1] + ") / 10^" + k;
        long low = Int128Math.divideLow(x[0], x[1], factorLow, factorHigh);
        assertEquals(
            low,
            DivisorMagic.divideByFactorLow(x[0], x[1], factorLow, factorHigh, reciprocal, shift),
            what);
        assertEquals(
            Int128Math.divideHigh(x[0], x[1], factorLow, factorHigh),
            DivisorMagic.divideByFactorHigh(x[0], x[1], factorLow, factorHigh, reciprocal, shift),
            what);
        assertEquals(
            Int128Math.hasRemainder(x[0], x[1], factorLow, factorHigh),
            DivisorMagic.hasRemainderByFactor(x[0], x[1], low, factorLow, factorHigh, reciprocal),
            what);
      }
    }
  }

  /** INT128 divisors: every 64-bit divisor of the shared list, plus wide and edge divisors. */
  private static List<long[]> int128Divisors() {
    List<long[]> divisors = new ArrayList<>();
    for (long d : divisors(Long.MIN_VALUE, Long.MAX_VALUE)) {
      divisors.add(new long[] {d, d >> 63});
    }
    // Positive 2^63 .. 2^64 - 1 (high word 0, low word negative) and wider magnitudes.
    divisors.add(new long[] {Long.MIN_VALUE, 0});
    divisors.add(new long[] {-1L, 0});
    divisors.add(new long[] {-7L, 0});
    divisors.add(new long[] {0, 1});
    divisors.add(new long[] {5, 1});
    divisors.add(new long[] {0, Long.MIN_VALUE});
    divisors.add(new long[] {-1L, Long.MAX_VALUE});
    divisors.add(new long[] {1, -2});
    SplittableRandom random = new SplittableRandom(SEED + 2);
    for (int i = 0; i < 40; i++) {
      divisors.add(new long[] {random.nextLong(), random.nextLong() >> random.nextInt(64)});
    }
    return divisors;
  }

  private static List<long[]> int128Dividends() {
    List<long[]> dividends = new ArrayList<>();
    for (long x : dividends(Long.MIN_VALUE, Long.MAX_VALUE)) {
      dividends.add(new long[] {x, x >> 63});
    }
    long[][] edges = {
      {0, Long.MIN_VALUE}, // INT128_MIN
      {1, Long.MIN_VALUE},
      {-1L, Long.MAX_VALUE}, // INT128_MAX
      {-2L, Long.MAX_VALUE},
      {0, 1},
      {0, -1L},
      {Long.MIN_VALUE, 0},
      {Long.MIN_VALUE, -1L},
      {-1L, 0},
      {1, -1L},
      {0, 1L << 62},
      {0, -(1L << 62)},
    };
    for (long[] edge : edges) {
      dividends.add(edge);
    }
    for (int k = 0; k < 127; k += 3) {
      long low = k < 64 ? 1L << k : 0;
      long high = k < 64 ? 0 : 1L << (k - 64);
      dividends.add(new long[] {low, high});
      dividends.add(new long[] {-low, low == 0 ? -high : ~high});
    }
    SplittableRandom random = new SplittableRandom(SEED + 3);
    for (int i = 0; i < 400; i++) {
      dividends.add(new long[] {random.nextLong(), random.nextLong() >> random.nextInt(64)});
    }
    return dividends;
  }

  @Test
  void int128AgreesWithThePlainOverloads() {
    for (long[] d : int128Divisors()) {
      long magic = DivisorMagic.int128Reciprocal(d[0], d[1]);
      int shift = DivisorMagic.int128Shift(d[0], d[1]);
      for (long[] x : int128Dividends()) {
        String what = "(" + x[0] + ", " + x[1] + ") by (" + d[0] + ", " + d[1] + ")";
        ErrorSink plain = new ErrorSink();
        ErrorSink reduced = new ErrorSink();
        assertEquals(
            Int128Definitions.divideInt128Wide(x[0], x[1], d[0], d[1], plain),
            Int128Definitions.divideInt128ByMagicWide(
                x[0], x[1], d[0], d[1], magic, shift, reduced),
            what);
        assertEquals(plain.carriedLow(), reduced.carriedLow(), what);
        boolean failed = plain.takeFailure();
        assertEquals(failed, reduced.takeFailure(), what);
        if (failed) {
          assertEquals(
              Int128Definitions.divideInt128WideFailure(x[0], x[1], d[0], d[1]).getMessage(),
              Int128Definitions.divideInt128ByMagicWideFailure(x[0], x[1], d[0], d[1], magic, shift)
                  .getMessage(),
              what);
        }
        assertEquals(
            Int128Definitions.moduloInt128Wide(x[0], x[1], d[0], d[1], plain),
            Int128Definitions.moduloInt128ByMagicWide(
                x[0], x[1], d[0], d[1], magic, shift, reduced),
            what);
        assertEquals(plain.carriedLow(), reduced.carriedLow(), what);
        failed = plain.takeFailure();
        assertEquals(failed, reduced.takeFailure(), what);
        if (failed) {
          assertEquals(
              Int128Definitions.moduloInt128WideFailure(x[0], x[1], d[0], d[1]).getMessage(),
              Int128Definitions.moduloInt128ByMagicWideFailure(x[0], x[1], d[0], d[1], magic, shift)
                  .getMessage(),
              what);
        }
      }
    }
  }

  /**
   * The carrying quotient and remainder equal the per-word ones of {@code Int128Math} and the
   * reciprocal per-word ones, on the same edge and random operands.
   */
  @Test
  void int128CarryingResultsEqualThePerWordResults() {
    for (long[] d : int128Divisors()) {
      if ((d[0] | d[1]) == 0) {
        continue;
      }
      long magic = DivisorMagic.int128Reciprocal(d[0], d[1]);
      int shift = DivisorMagic.int128Shift(d[0], d[1]);
      for (long[] x : int128Dividends()) {
        String what = "(" + x[0] + ", " + x[1] + ") by (" + d[0] + ", " + d[1] + ")";
        ErrorSink sink = new ErrorSink();
        long high = Int128Math.divide(x[0], x[1], d[0], d[1], sink);
        assertEquals(Int128Math.divideHigh(x[0], x[1], d[0], d[1]), high, what);
        assertEquals(Int128Math.divideLow(x[0], x[1], d[0], d[1]), sink.carriedLow(), what);
        high = Int128Math.remainder(x[0], x[1], d[0], d[1], sink);
        assertEquals(Int128Math.remainderHigh(x[0], x[1], d[0], d[1]), high, what);
        assertEquals(Int128Math.remainderLow(x[0], x[1], d[0], d[1]), sink.carriedLow(), what);
        if (magic != 0) {
          high = DivisorMagic.int128Quotient(x[0], x[1], d[0], magic, shift, sink);
          assertEquals(DivisorMagic.int128QuotientHigh(x[0], x[1], d[0], magic, shift), high, what);
          assertEquals(
              DivisorMagic.int128QuotientLow(x[0], x[1], d[0], magic, shift),
              sink.carriedLow(),
              what);
        }
      }
    }
  }

  @Test
  void onlyInt128DivisorsBelow2To63HaveAReciprocal() {
    long[][] none = {
      {0, 0},
      {1, 0},
      {-1L, -1L},
      {Long.MIN_VALUE, -1L},
      {Long.MIN_VALUE, 0},
      {-1L, 0},
      {0, 1},
      {2, 1},
      {0, Long.MIN_VALUE},
      {5, -1L},
      {-5L, 0}
    };
    for (long[] d : none) {
      assertEquals(0, DivisorMagic.int128Reciprocal(d[0], d[1]), d[0] + ", " + d[1]);
    }
    for (long d :
        new long[] {2, -2, 3, 1_000_003, -1_000_000_007, Long.MAX_VALUE, -Long.MAX_VALUE}) {
      assertNotEquals(0, DivisorMagic.int128Reciprocal(d, d >> 63), "divisor " + d);
    }
  }
}
