package io.github.semyonsinchenko.ladybug4j.function.string;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.util.Random;
import org.junit.jupiter.api.Test;

class StringKernelsTest {
  @Test
  void scalarEqualityContainsAndInvalidBytesUseExactByteSemantics() {
    assertTrue(equalsBytes(new byte[] {}, new byte[] {}));
    assertTrue(
        equalsBytes("漢字".getBytes(StandardCharsets.UTF_8), "漢字".getBytes(StandardCharsets.UTF_8)));
    assertFalse(equalsBytes(new byte[] {(byte) 0xff}, new byte[] {(byte) 0xfe}));
    assertFalse(contains("".getBytes(StandardCharsets.UTF_8), new byte[] {}));
    assertFalse(contains("abc".getBytes(StandardCharsets.UTF_8), new byte[] {}));
    assertFalse(contains(new byte[] {}, new byte[] {'a'}));
    assertFalse(contains(new byte[] {'a'}, new byte[] {'a', 'b'}));
    assertTrue(
        contains(
            "xxcaféyy".getBytes(StandardCharsets.UTF_8), "café".getBytes(StandardCharsets.UTF_8)));
    assertTrue(contains(new byte[] {1, (byte) 0xff, 2}, new byte[] {(byte) 0xff, 2}));
  }

  @Test
  void nativeHashMatchesOracleForEveryBlockAndTailLength() {
    String[] expected = {
      "0000000000000000", "644e1443522bb8d4", "bd66757f61aaf365", "b63ba14e19eb1105",
      "9666749aca90eca6", "88a089ce8d205271", "e5db1a429580008a", "54b8c876571addef",
      "9beb04e19eb1c566", "ec39f9874dfa885e", "7de2c19711c9a248", "c7478899bf7298ef",
      "e10cff7e60d602fa", "3a83cff9afac750a", "482bb3766d04dc8e", "86a313bb0b4e5911",
      "e46cab6d85cf19a5", "7f277299a17ba0a3", "1106d8f7ce0097d1", "eaca7d00a0536697",
      "7605b083b3212c36", "c0a6079239bffb06", "463103e03b70548b", "5a4085bdb57b1c29",
      "53a3580faee9c433", "c802e0d3e29d9f46"
    };
    byte[] alphabet = "abcdefghijklmnopqrstuvwxyz".getBytes(StandardCharsets.UTF_8);
    for (int length = 0; length <= 25; length++) {
      byte[] bytes = java.util.Arrays.copyOf(alphabet, length);
      assertEquals(Long.parseUnsignedLong(expected[length], 16), hash(bytes), "length=" + length);
    }
    assertEquals(0x73d06351edd60aacL, hash("🙂".getBytes(StandardCharsets.UTF_8)));
    assertEquals(StringKernels.NULL_HASH, StringKernels.hash(true, null));
  }

  @Test
  void vectorEqualityAndContainsDifferentialRandomizedSeededSlicesAndTails() {
    long seed = 0x08_2026_10_21L;
    Random random = new Random(seed);
    for (int trial = 0; trial < 2000; trial++) {
      int hlen = random.nextInt(160);
      int nlen = random.nextInt(40);
      byte[] hBacking = new byte[hlen + 5];
      byte[] nBacking = new byte[nlen + 7];
      for (int i = 0; i < hlen; i++) hBacking[i + 3] = (byte) ('a' + random.nextInt(4));
      for (int i = 0; i < nlen; i++) nBacking[i + 2] = (byte) ('a' + random.nextInt(4));
      MemorySegment h = MemorySegment.ofArray(hBacking);
      MemorySegment n = MemorySegment.ofArray(nBacking);
      boolean scalarEq = StringKernels.equals(h, 3, hlen, n, 2, nlen, null);
      boolean vectorEq = AsciiVectorKernels.equals(h, 3, hlen, n, 2, nlen, null);
      boolean scalarContains = StringKernels.contains(h, 3, hlen, n, 2, nlen, null);
      boolean vectorContains = AsciiVectorKernels.contains(h, 3, hlen, n, 2, nlen, null);
      assertEquals(scalarEq, vectorEq, "equals seed=" + seed + " trial=" + trial);
      assertEquals(scalarContains, vectorContains, "contains seed=" + seed + " trial=" + trial);
    }
  }

  @Test
  void adversarialRepeatedPrefixAndFinalPartialBlockMatch() {
    byte[] haystack = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaab".getBytes(StandardCharsets.UTF_8);
    byte[] needle = "aaaaab".getBytes(StandardCharsets.UTF_8);
    assertEquals(contains(haystack, needle), vectorContains(haystack, needle));
    byte[] finalNeedle = "ab".getBytes(StandardCharsets.UTF_8);
    assertTrue(vectorContains(haystack, finalNeedle));
  }

  private static boolean equalsBytes(byte[] a, byte[] b) {
    return StringKernels.equals(
        MemorySegment.ofArray(a), 0, a.length, MemorySegment.ofArray(b), 0, b.length, null);
  }

  private static boolean contains(byte[] h, byte[] n) {
    return StringKernels.contains(
        MemorySegment.ofArray(h), 0, h.length, MemorySegment.ofArray(n), 0, n.length, null);
  }

  private static boolean vectorContains(byte[] h, byte[] n) {
    return AsciiVectorKernels.contains(
        MemorySegment.ofArray(h), 0, h.length, MemorySegment.ofArray(n), 0, n.length, null);
  }

  private static long hash(byte[] bytes) {
    return StringKernels.hash(MemorySegment.ofArray(bytes), 0, bytes.length, null);
  }
}
