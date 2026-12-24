package io.github.semyonsinchenko.ladybug4j.function.kernel;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.SplittableRandom;
import jdk.incubator.vector.LongVector;
import org.junit.jupiter.api.Test;

/**
 * The vector words agree with the scalar definitions lane by lane: values (for {@code DOUBLE} raw
 * bits, NaN payloads included), and for {@code INT64} exactly the lanes whose definition records a
 * failure, at byte offsets that are not multiples of the species width (whatever the host's
 * species, the words run here directly).
 */
class VectorArithmeticTest {

  private static final long SEED = 81;

  @Test
  void theFlavorIsOnOnlyForTheMeasuredSpeciesUnlessForced() {
    boolean forced = Boolean.getBoolean(VectorArithmetic.FORCE_PROPERTY);
    assertEquals(
        forced || LongVector.SPECIES_PREFERRED.vectorBitSize() >= 512, VectorArithmetic.ENABLED);
  }

  @Test
  void int64WordsAgreeWithTheDefinitions() {
    SplittableRandom random = new SplittableRandom(SEED);
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment left = arena.allocate(80 * 8);
      MemorySegment right = arena.allocate(80 * 8);
      MemorySegment out = arena.allocate(80 * 8);
      for (int round = 0; round < 2_000; round++) {
        for (int i = 0; i < 80; i++) {
          left.setAtIndex(NativeLayouts.LE_LONG, i, value(random));
          right.setAtIndex(NativeLayouts.LE_LONG, i, value(random));
        }
        long leftAt = 8L * random.nextInt(9);
        long rightAt = 8L * random.nextInt(9) + (round % 2);
        long outAt = 8L * random.nextInt(9) + 3;
        for (int op = VectorArithmetic.ADD; op <= VectorArithmetic.MULTIPLY; op++) {
          long flags = VectorArithmetic.int64Word(left, leftAt, right, rightAt, out, outAt, op);
          ErrorSink errors = new ErrorSink();
          for (int lane = 0; lane < 64; lane++) {
            long a = left.get(NativeLayouts.LE_LONG, leftAt + 8L * lane);
            long b = right.get(NativeLayouts.LE_LONG, rightAt + 8L * lane);
            long expected =
                switch (op) {
                  case VectorArithmetic.ADD -> ArithmeticDefinitions.add(a, b, errors);
                  case VectorArithmetic.SUBTRACT -> ArithmeticDefinitions.subtract(a, b, errors);
                  default -> ArithmeticDefinitions.multiply(a, b, errors);
                };
            boolean failed = errors.takeFailure();
            String where = "op " + op + " lane " + lane + ": " + a + ", " + b;
            assertEquals(expected, out.get(NativeLayouts.LE_LONG, outAt + 8L * lane), where);
            assertEquals(failed, (flags >>> lane & 1) != 0, where);
          }
        }
      }
    }
  }

  @Test
  void doubleWordsAgreeWithTheDefinitionsBitForBit() {
    SplittableRandom random = new SplittableRandom(SEED);
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment left = arena.allocate(80 * 8);
      MemorySegment right = arena.allocate(80 * 8);
      MemorySegment out = arena.allocate(80 * 8);
      for (int round = 0; round < 2_000; round++) {
        for (int i = 0; i < 80; i++) {
          left.setAtIndex(NativeLayouts.LE_LONG, i, doubleBits(random));
          right.setAtIndex(NativeLayouts.LE_LONG, i, doubleBits(random));
        }
        long leftAt = 8L * random.nextInt(9) + (round % 3);
        long rightAt = 8L * random.nextInt(9) + (round % 2);
        long outAt = 8L * random.nextInt(9) + 5;
        for (int op = VectorArithmetic.ADD; op <= VectorArithmetic.MULTIPLY; op++) {
          switch (op) {
            case VectorArithmetic.ADD ->
                VectorArithmetic.addDoubleWord(left, leftAt, right, rightAt, out, outAt);
            case VectorArithmetic.SUBTRACT ->
                VectorArithmetic.subtractDoubleWord(left, leftAt, right, rightAt, out, outAt);
            default ->
                VectorArithmetic.multiplyDoubleWord(left, leftAt, right, rightAt, out, outAt);
          }
          for (int lane = 0; lane < 64; lane++) {
            double a = Double.longBitsToDouble(left.get(NativeLayouts.LE_LONG, leftAt + 8L * lane));
            double b =
                Double.longBitsToDouble(right.get(NativeLayouts.LE_LONG, rightAt + 8L * lane));
            double expected =
                switch (op) {
                  case VectorArithmetic.ADD -> ArithmeticDefinitions.addDouble(a, b);
                  case VectorArithmetic.SUBTRACT -> ArithmeticDefinitions.subtractDouble(a, b);
                  default -> ArithmeticDefinitions.multiplyDouble(a, b);
                };
            assertEquals(
                Double.doubleToRawLongBits(expected),
                out.get(NativeLayouts.LE_LONG, outAt + 8L * lane),
                "op " + op + " lane " + lane + ": " + a + ", " + b);
          }
        }
      }
    }
  }

  /** Raw bits of finite values, zeros, infinities, and quiet and signalling NaNs of both signs. */
  private static long doubleBits(SplittableRandom random) {
    return switch (random.nextInt(8)) {
      case 0 -> 0x7ff8_0000_0000_0000L | random.nextLong(1L << 51); // quiet NaN, payload
      case 1 -> 0xfff0_0000_0000_0001L + random.nextLong(1L << 50); // negative signalling NaN
      case 2 -> 0x7ff0_0000_0000_0001L + random.nextLong(1L << 50); // signalling NaN
      case 3 -> Double.doubleToRawLongBits(random.nextBoolean() ? -0.0 : 0.0);
      case 4 ->
          Double.doubleToRawLongBits(
              random.nextBoolean() ? Double.POSITIVE_INFINITY : Double.NEGATIVE_INFINITY);
      case 5 -> Double.doubleToRawLongBits(random.nextBoolean() ? Double.MAX_VALUE : 4.9e-324);
      default -> Double.doubleToRawLongBits((random.nextDouble() - 0.5) * 1e6);
    };
  }

  private static long value(SplittableRandom random) {
    return switch (random.nextInt(6)) {
      case 0 -> random.nextLong(-100_000, 100_000);
      case 1 -> (1L << 31) + random.nextLong(-3, 3);
      case 2 -> -(1L << 31) + random.nextLong(-3, 3);
      case 3 -> random.nextBoolean() ? Long.MIN_VALUE : Long.MAX_VALUE - random.nextInt(3);
      case 4 -> random.nextLong() >> random.nextInt(64);
      default -> (1L << 32) + random.nextLong(1L << 30);
    };
  }
}
