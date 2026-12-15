package io.github.semyonsinchenko.ladybug4j.function.string;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.lang.foreign.MemorySegment;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * The word-at-a-time candidate scan of {@code contains} agrees with a naive search on haystacks
 * where the needle's first byte recurs, sits next to bytes that the zero-byte test flags falsely,
 * and starts at unaligned offsets.
 */
class StringContainsTest {

  private static boolean reference(byte[] haystack, byte[] needle) {
    outer:
    for (int start = 0; start + needle.length <= haystack.length; start++) {
      for (int i = 0; i < needle.length; i++) {
        if (haystack[start + i] != needle[i]) {
          continue outer;
        }
      }
      return true;
    }
    return false;
  }

  @Test
  void matchesANaiveSearch() {
    Random random = new Random(1215);
    for (int round = 0; round < 50_000; round++) {
      // A small alphabet, including the bytes just above and below the first needle byte.
      byte[] alphabet = {0x00, 0x01, 0x02, (byte) 0x80, (byte) 0xFF, 'a', 'b'};
      byte[] haystack = new byte[random.nextInt(40)];
      for (int i = 0; i < haystack.length; i++) {
        haystack[i] = alphabet[random.nextInt(alphabet.length)];
      }
      byte[] needle = new byte[1 + random.nextInt(round % 3 == 0 ? 2 : 9)];
      for (int i = 0; i < needle.length; i++) {
        needle[i] = alphabet[random.nextInt(alphabet.length)];
      }
      int pad = random.nextInt(9);
      byte[] padded = new byte[pad + haystack.length];
      System.arraycopy(haystack, 0, padded, pad, haystack.length);
      boolean actual =
          StringKernels.contains(
              MemorySegment.ofArray(padded),
              pad,
              haystack.length,
              MemorySegment.ofArray(needle),
              0,
              needle.length,
              null);
      assertEquals(reference(haystack, needle), actual, "round " + round);
    }
  }
}
