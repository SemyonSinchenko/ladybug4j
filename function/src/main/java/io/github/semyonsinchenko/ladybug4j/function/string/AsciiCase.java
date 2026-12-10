package io.github.semyonsinchenko.ladybug4j.function.string;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;

/**
 * Native's case mapping of ASCII bytes, as the C locale's {@code tolower}/{@code toupper} map them:
 * one byte at a time, and eight at a time over a run known to be ASCII (change 156.4).
 */
public final class AsciiCase {

  private static final VarHandle WORDS =
      MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
  private static final long ONES = 0x0101010101010101L;
  private static final long HIGH_BITS = 0x8080808080808080L;

  private AsciiCase() {}

  /** The ASCII byte {@code value} lower- or upper-cased. */
  public static int map(int value, boolean upper) {
    if (upper) {
      return value >= 'a' && value <= 'z' ? value - 32 : value;
    }
    return value >= 'A' && value <= 'Z' ? value + 32 : value;
  }

  /**
   * Maps bytes {@code [from, to)} of {@code bytes} in place; every byte must be ASCII. Each word
   * finds its letters by two byte-wise additions: a byte below {@code 0x80} plus a bias below
   * {@code 0x80} never carries into the next byte, so the high bit of each sum compares one byte.
   */
  public static void mapInPlace(byte[] bytes, int from, int to, boolean upper) {
    long atLeast = (0x80 - (upper ? 'a' : 'A')) * ONES;
    long above = (0x7F - (upper ? 'z' : 'Z')) * ONES;
    int i = from;
    for (; i + Long.BYTES <= to; i += Long.BYTES) {
      long word = (long) WORDS.get(bytes, i);
      long letters = (word + atLeast) & ~(word + above) & HIGH_BITS;
      WORDS.set(bytes, i, word ^ (letters >>> 2));
    }
    for (; i < to; i++) {
      bytes[i] = (byte) map(bytes[i], upper);
    }
  }
}
