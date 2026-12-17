package io.github.semyonsinchenko.ladybug4j.function.scalar;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.lang.foreign.MemorySegment;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * The word-at-a-time string order and equality agree with a byte-by-byte unsigned reference on
 * strings that share prefixes of every length, differ in high bytes, and sit at unaligned offsets.
 */
class CompareBytesTest {

  private static int reference(byte[] left, byte[] right) {
    int shared = Math.min(left.length, right.length);
    for (int i = 0; i < shared; i++) {
      int order = Integer.compare(Byte.toUnsignedInt(left[i]), Byte.toUnsignedInt(right[i]));
      if (order != 0) {
        return order;
      }
    }
    return Integer.compare(left.length, right.length);
  }

  @Test
  void matchesTheByteByByteOrder() {
    Random random = new Random(20261215L);
    for (int round = 0; round < 20_000; round++) {
      int prefix = random.nextInt(30);
      byte[] common = new byte[prefix];
      random.nextBytes(common);
      byte[] left = withTail(common, random);
      byte[] right = round % 5 == 0 ? left.clone() : withTail(common, random);
      int leftPad = random.nextInt(9);
      int rightPad = random.nextInt(9);
      MemorySegment leftSegment = MemorySegment.ofArray(padded(left, leftPad));
      MemorySegment rightSegment = MemorySegment.ofArray(padded(right, rightPad));
      int actual =
          ScalarFunctions.compareBytes(
              leftSegment, leftPad, left.length, rightSegment, rightPad, right.length);
      assertEquals(
          Integer.signum(reference(left, right)), Integer.signum(actual), "round " + round);
      assertEquals(
          reference(left, right) == 0,
          ScalarFunctions.equalBytes(
              leftSegment, leftPad, left.length, rightSegment, rightPad, right.length),
          "equality, round " + round);
    }
  }

  private static byte[] withTail(byte[] prefix, Random random) {
    byte[] tail = new byte[random.nextInt(20)];
    random.nextBytes(tail);
    byte[] value = new byte[prefix.length + tail.length];
    System.arraycopy(prefix, 0, value, 0, prefix.length);
    System.arraycopy(tail, 0, value, prefix.length, tail.length);
    return value;
  }

  private static byte[] padded(byte[] value, int pad) {
    byte[] out = new byte[pad + value.length];
    System.arraycopy(value, 0, out, pad, value.length);
    return out;
  }
}
