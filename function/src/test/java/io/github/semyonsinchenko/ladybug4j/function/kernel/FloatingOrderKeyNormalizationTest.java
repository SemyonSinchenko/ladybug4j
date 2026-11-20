package io.github.semyonsinchenko.ladybug4j.function.kernel;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.SplittableRandom;
import org.junit.jupiter.api.Test;

/**
 * The branch-free floating order-key normalization (change 135.13) equals native's rule, written
 * with the branch: all bits inverted when the value is {@code < 0}, otherwise the sign bit flipped.
 * Checked over every special value and random bit patterns of both signs, NaN payloads included, in
 * both directions.
 */
class FloatingOrderKeyNormalizationTest {

  private static long reference(double value, long mask) {
    long bits = Double.doubleToRawLongBits(value);
    return (value < 0 ? ~bits : bits ^ Long.MIN_VALUE) ^ mask;
  }

  private static int reference(float value, int mask) {
    int bits = Float.floatToRawIntBits(value);
    return (value < 0 ? ~bits : bits ^ Integer.MIN_VALUE) ^ mask;
  }

  @Test
  void doublesMatchTheBranchingRule() {
    long[] special = {
      0L,
      Long.MIN_VALUE,
      1L,
      Long.MIN_VALUE | 1L,
      0x7FF0000000000000L,
      0xFFF0000000000000L,
      0x7FF0000000000001L,
      0xFFF0000000000001L,
      0x7FF8000000000000L,
      0xFFF8000000000000L,
      0x7FFFFFFFFFFFFFFFL,
      0xFFFFFFFFFFFFFFFFL,
      0x7FEFFFFFFFFFFFFFL,
      0xFFEFFFFFFFFFFFFFL
    };
    SplittableRandom random = new SplittableRandom(13513);
    for (long mask : new long[] {0L, -1L}) {
      for (long bits : special) {
        double value = Double.longBitsToDouble(bits);
        assertEquals(reference(value, mask), OrderKeyDefinitions.normalizeDouble(value, mask));
      }
      for (int i = 0; i < 200_000; i++) {
        double value = Double.longBitsToDouble(random.nextLong());
        assertEquals(reference(value, mask), OrderKeyDefinitions.normalizeDouble(value, mask));
      }
    }
  }

  @Test
  void floatsMatchTheBranchingRule() {
    int[] special = {
      0,
      Integer.MIN_VALUE,
      1,
      Integer.MIN_VALUE | 1,
      0x7F800000,
      0xFF800000,
      0x7F800001,
      0xFF800001,
      0x7FC00000,
      0xFFC00000,
      0x7FFFFFFF,
      0xFFFFFFFF,
      0x7F7FFFFF,
      0xFF7FFFFF
    };
    SplittableRandom random = new SplittableRandom(13514);
    for (int mask : new int[] {0, -1}) {
      for (int bits : special) {
        float value = Float.intBitsToFloat(bits);
        assertEquals(reference(value, mask), OrderKeyDefinitions.normalizeFloat(value, mask));
      }
      for (int i = 0; i < 200_000; i++) {
        float value = Float.intBitsToFloat(random.nextInt());
        assertEquals(reference(value, mask), OrderKeyDefinitions.normalizeFloat(value, mask));
      }
    }
  }
}
