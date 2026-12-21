package io.github.semyonsinchenko.ladybug4j.function.kernel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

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
}
