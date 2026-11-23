package io.github.semyonsinchenko.ladybug4j.function.kernel;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.SplittableRandom;
import org.junit.jupiter.api.Test;

/**
 * The branch-free floating order-key normalization (change 135.13) equals its rule written with
 * branches (change 135.17 D3): every NaN as the canonical NaN, then all bits inverted when the sign
 * bit is set, otherwise the sign bit flipped. Its unsigned order equals {@link Double#compare} and
 * {@link Float#compare}, reversed by the descending mask. Checked over every special value and
 * random bit patterns of both signs, NaN payloads included, in both directions.
 */
class FloatingOrderKeyNormalizationTest {

  private static long reference(double value, long mask) {
    long bits = Double.doubleToLongBits(value);
    return (bits < 0 ? ~bits : bits ^ Long.MIN_VALUE) ^ mask;
  }

  private static int reference(float value, int mask) {
    int bits = Float.floatToIntBits(value);
    return (bits < 0 ? ~bits : bits ^ Integer.MIN_VALUE) ^ mask;
  }

  private static void assertDoubleOrder(double left, double right) {
    String what = Double.doubleToRawLongBits(left) + " vs " + Double.doubleToRawLongBits(right);
    int expected = Integer.signum(Double.compare(left, right));
    assertEquals(
        expected,
        Integer.signum(
            Long.compareUnsigned(
                OrderKeyDefinitions.normalizeDouble(left, 0L),
                OrderKeyDefinitions.normalizeDouble(right, 0L))),
        what);
    assertEquals(
        -expected,
        Integer.signum(
            Long.compareUnsigned(
                OrderKeyDefinitions.normalizeDouble(left, -1L),
                OrderKeyDefinitions.normalizeDouble(right, -1L))),
        what);
  }

  private static void assertFloatOrder(float left, float right) {
    String what = Float.floatToRawIntBits(left) + " vs " + Float.floatToRawIntBits(right);
    int expected = Integer.signum(Float.compare(left, right));
    assertEquals(
        expected,
        Integer.signum(
            Integer.compareUnsigned(
                OrderKeyDefinitions.normalizeFloat(left, 0),
                OrderKeyDefinitions.normalizeFloat(right, 0))),
        what);
    assertEquals(
        -expected,
        Integer.signum(
            Integer.compareUnsigned(
                OrderKeyDefinitions.normalizeFloat(left, -1),
                OrderKeyDefinitions.normalizeFloat(right, -1))),
        what);
  }

  @Test
  void doublesMatchTheBranchingRuleAndDoubleCompare() {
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
    for (long left : special) {
      for (long right : special) {
        assertDoubleOrder(Double.longBitsToDouble(left), Double.longBitsToDouble(right));
      }
    }
    for (int i = 0; i < 200_000; i++) {
      assertDoubleOrder(
          Double.longBitsToDouble(random.nextLong()), Double.longBitsToDouble(random.nextLong()));
    }
  }

  @Test
  void floatsMatchTheBranchingRuleAndFloatCompare() {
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
    for (int left : special) {
      for (int right : special) {
        assertFloatOrder(Float.intBitsToFloat(left), Float.intBitsToFloat(right));
      }
    }
    for (int i = 0; i < 200_000; i++) {
      assertFloatOrder(
          Float.intBitsToFloat(random.nextInt()), Float.intBitsToFloat(random.nextInt()));
    }
  }
}
