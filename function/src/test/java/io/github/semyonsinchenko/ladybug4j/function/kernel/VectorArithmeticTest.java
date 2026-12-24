package io.github.semyonsinchenko.ladybug4j.function.kernel;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.SplittableRandom;
import jdk.incubator.vector.LongVector;
import org.junit.jupiter.api.Test;

/**
 * The vector words agree with the scalar definitions lane by lane: values, and for {@code INT64}
 * exactly the lanes whose definition records a failure, at byte offsets that are not multiples of
 * the species width (whatever the host's species, the words run here directly).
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
