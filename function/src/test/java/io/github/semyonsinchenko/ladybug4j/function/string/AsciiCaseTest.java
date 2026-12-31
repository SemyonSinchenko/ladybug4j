package io.github.semyonsinchenko.ladybug4j.function.string;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.lang.foreign.MemorySegment;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * The word-wise ASCII case mapping and ASCII run scan agree with the byte-wise rules for every
 * ASCII byte, every length and every offset of a word, and the run stops at the first non-ASCII
 * byte wherever it lies in a word.
 */
class AsciiCaseTest {

  @Test
  void everyAsciiByteMapsAsTheCLocale() {
    for (int b = 0; b < 0x80; b++) {
      assertEquals(Character.toLowerCase((char) b), AsciiCase.map(b, false), "lower " + b);
      assertEquals(Character.toUpperCase((char) b), AsciiCase.map(b, true), "upper " + b);
    }
  }

  @Test
  void wordWiseMappingEqualsByteWiseMapping() {
    Random random = new Random(156_4);
    for (int length = 0; length <= 40; length++) {
      for (int from = 0; from < 9; from++) {
        byte[] bytes = new byte[from + length + 3];
        for (int i = 0; i < bytes.length; i++) {
          bytes[i] = (byte) random.nextInt(0x80);
        }
        for (boolean upper : new boolean[] {false, true}) {
          byte[] expected = bytes.clone();
          for (int i = from; i < from + length; i++) {
            expected[i] = (byte) AsciiCase.map(expected[i], upper);
          }
          byte[] actual = bytes.clone();
          AsciiCase.mapInPlace(actual, from, from + length, upper);
          assertArrayEquals(expected, actual, "length " + length + " from " + from);
        }
      }
    }
  }

  @Test
  void asciiRunStopsAtTheFirstNonAsciiByte() {
    for (int length = 0; length <= 24; length++) {
      for (int stop = 0; stop <= length; stop++) {
        byte[] bytes = new byte[length + 5];
        java.util.Arrays.fill(bytes, (byte) 'a');
        if (stop < length) {
          bytes[2 + stop] = (byte) 0xC3;
        }
        // A non-ASCII byte just past the range must not shorten the run.
        bytes[2 + length] = (byte) 0xC3;
        assertEquals(
            stop,
            TextFunctions.asciiRun(MemorySegment.ofArray(bytes), 2, 2 + length),
            "length " + length + " stop " + stop);
      }
    }
  }

  /**
   * The word-wise run of single-byte clusters stops at the first CR or non-ASCII byte, whatever
   * bytes precede it (0x0C, 0x0E and 0x00 neighbour CR in the zero-byte test) or follow it.
   */
  @Test
  void byteClusterRunStopsAtTheFirstCarriageReturnOrNonAsciiByte() {
    byte[] fillers = {'a', 0x0C, 0x0E, 0x00, 0x0A, 0x7F};
    byte[] stops = {'\r', (byte) 0xC3, (byte) 0x8D, (byte) 0x80};
    for (byte filler : fillers) {
      for (byte stopByte : stops) {
        for (int length = 0; length <= 24; length++) {
          for (int stop = 0; stop <= length; stop++) {
            byte[] bytes = new byte[length + 5];
            java.util.Arrays.fill(bytes, filler);
            if (stop < length) {
              bytes[2 + stop] = stopByte;
              // Later stops and fillers must not move the first one.
              for (int later = stop + 1; later < length; later += 3) {
                bytes[2 + later] = later % 2 == 0 ? (byte) '\r' : (byte) 0x0C;
              }
            }
            // A stop byte just past the range must not shorten the run.
            bytes[2 + length] = '\r';
            assertEquals(
                stop,
                TextFunctions.byteClusterRun(MemorySegment.ofArray(bytes), 2, 2 + length),
                "filler "
                    + filler
                    + " stop byte "
                    + stopByte
                    + " length "
                    + length
                    + " stop "
                    + stop);
          }
        }
      }
    }
  }
}
