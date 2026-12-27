package io.github.semyonsinchenko.ladybug4j.common.vector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.vector.internal.Validity;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * Arrow-polarity (bit 1 = valid), LSB-first validity bitmaps: single-bit access, unaligned range
 * fill/copy, the single native-null inversion, and publication-tail clearing.
 */
class ValidityTest {

  private static MemorySegment bits(Arena arena, int bytes) {
    MemorySegment segment = arena.allocate(bytes);
    for (int i = 0; i < bytes; i++) {
      segment.set(ValueLayout.JAVA_BYTE, i, (byte) 0);
    }
    return segment;
  }

  private static int byteAt(MemorySegment segment, int index) {
    return segment.get(ValueLayout.JAVA_BYTE, index) & 0xFF;
  }

  @Test
  void singleBitAccessUsesArrowPolarity() {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment validity = bits(arena, 3);
      assertFalse(Validity.isValid(validity, 0));
      Validity.setValid(validity, 0);
      Validity.setValid(validity, 7);
      Validity.setValid(validity, 8);
      Validity.setValid(validity, 15);
      assertTrue(Validity.isValid(validity, 0));
      assertTrue(Validity.isValid(validity, 7));
      assertTrue(Validity.isValid(validity, 8));
      assertTrue(Validity.isValid(validity, 15));
      assertFalse(Validity.isValid(validity, 1));
      assertEquals(0x81, byteAt(validity, 0));
      assertEquals(0x81, byteAt(validity, 1));
      Validity.setNull(validity, 7);
      Validity.setNull(validity, 8);
      assertFalse(Validity.isValid(validity, 7));
      assertFalse(Validity.isValid(validity, 8));
      assertTrue(Validity.isValid(validity, 0));
      assertEquals(0x01, byteAt(validity, 0));
      assertEquals(0x80, byteAt(validity, 1));
    }
  }

  @Test
  void storeWordWritesOnlyMaskedBitsIncludingAPartialLastWord() {
    Random random = new Random(124_9);
    try (Arena arena = Arena.ofConfined()) {
      // 13 bytes: one whole word and a 5-byte last word.
      MemorySegment bitmap = arena.allocate(13);
      for (int round = 0; round < 200; round++) {
        byte[] before = new byte[13];
        random.nextBytes(before);
        MemorySegment.copy(before, 0, bitmap, ValueLayout.JAVA_BYTE, 0, 13);
        int word = random.nextInt(2);
        long mask = random.nextLong();
        if (word == 1) {
          mask &= (1L << 40) - 1;
        }
        long bits = random.nextLong();
        Validity.storeWord(bitmap, word, mask, bits);
        for (int bit = 0; bit < 13 * 8; bit++) {
          boolean expected =
              bit >>> 6 == word && ((mask >>> (bit & 63)) & 1) != 0
                  ? ((bits >>> (bit & 63)) & 1) != 0
                  : ((before[bit >>> 3] >>> (bit & 7)) & 1) != 0;
          assertEquals(expected, Validity.isValid(bitmap, bit), "round " + round + " bit " + bit);
        }
      }
    }
  }

  @Test
  void fillRangeMatchesABitByBitReferenceAndTouchesNoOtherByte() {
    Random random = new Random(1215);
    try (Arena arena = Arena.ofConfined()) {
      for (int round = 0; round < 2_000; round++) {
        int bytes = 1 + random.nextInt(40);
        // An exact-size segment: a fill must not read or write past the range's bytes.
        MemorySegment validity = arena.allocate(bytes);
        byte[] before = new byte[bytes];
        random.nextBytes(before);
        MemorySegment.copy(before, 0, validity, ValueLayout.JAVA_BYTE, 0, bytes);
        long from = random.nextInt(bytes * 8 + 1);
        long to = from + random.nextInt((int) (bytes * 8 - from) + 1);
        boolean valid = random.nextBoolean();
        Validity.fillRange(validity, from, to, valid);
        for (long bit = 0; bit < bytes * 8L; bit++) {
          boolean original = ((before[(int) (bit >>> 3)] >>> (bit & 7)) & 1) != 0;
          boolean expected = bit >= from && bit < to ? valid : original;
          assertEquals(
              expected, Validity.isValid(validity, bit), "[" + from + ", " + to + ") bit " + bit);
        }
      }
    }
  }

  @Test
  void fillRangeCoversEmptyAllValidAllNullAndMixedMasks() {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment validity = bits(arena, 2);
      Validity.fillRange(validity, 0, 0, true);
      assertEquals(0, byteAt(validity, 0));
      Validity.fillRange(validity, 0, 9, true);
      assertEquals(0xFF, byteAt(validity, 0));
      assertEquals(0x01, byteAt(validity, 1));
      // A count not divisible by 8 clears exactly the requested bits.
      Validity.fillRange(validity, 7, 9, false);
      assertEquals(0x7F, byteAt(validity, 0));
      assertEquals(0x00, byteAt(validity, 1));
      Validity.fillRange(validity, 0, 16, false);
      assertEquals(0, byteAt(validity, 0));
      assertEquals(0, byteAt(validity, 1));
      assertThrows(IllegalArgumentException.class, () -> Validity.fillRange(validity, -1, 4, true));
      assertThrows(IllegalArgumentException.class, () -> Validity.fillRange(validity, 5, 4, true));
    }
  }

  @Test
  void copyRangeHandlesUnalignedSourceAndDestinationAndPreservesAdjacentBits() {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment src = bits(arena, 3);
      MemorySegment dst = bits(arena, 3);
      // Pattern on bits 0..15: every third bit valid starting at 1.
      for (int i = 0; i < 16; i++) {
        if (i % 3 == 1) {
          Validity.setValid(src, i);
        }
      }
      Validity.setValid(dst, 2);
      Validity.setValid(dst, 20);
      Validity.setValid(dst, 23);
      // Unaligned source (bit 3) and unaligned destination (bit 5), 11 bits: destination bits
      // 5..15 are written, bits 0..4 and 16..23 must survive.
      Validity.copyRange(src, 3, dst, 5, 11);
      for (int i = 0; i < 11; i++) {
        assertEquals(Validity.isValid(src, 3 + i), Validity.isValid(dst, 5 + i), "bit " + i);
      }
      // Adjacent destination bits survive.
      assertTrue(Validity.isValid(dst, 2));
      assertTrue(Validity.isValid(dst, 20));
      assertTrue(Validity.isValid(dst, 23));
      assertThrows(IllegalArgumentException.class, () -> Validity.copyRange(src, 0, dst, 0, -1));
    }
  }

  @Test
  void nativeNullMaskInvertsExactlyOnceAndPreservesAdjacentBits() {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment nativeNulls = bits(arena, 2);
      MemorySegment validity = bits(arena, 2);
      // Ladybug null masks carry bit 1 = null: rows 0 and 2 are null, rows 1 and 3..8 non-null,
      // row 9 (bit 9) null.
      nativeNulls.set(ValueLayout.JAVA_BYTE, 0, (byte) 0x05);
      nativeNulls.set(ValueLayout.JAVA_BYTE, 1, (byte) 0x02);
      Validity.setValid(validity, 15);
      Validity.invertNativeNullMask(nativeNulls, 0, validity, 4, 9);
      // Native 1 (null) becomes validity 0, native 0 (non-null) becomes validity 1, in bits 4..12.
      assertFalse(Validity.isValid(validity, 4));
      assertTrue(Validity.isValid(validity, 5));
      assertFalse(Validity.isValid(validity, 6));
      assertTrue(Validity.isValid(validity, 7));
      for (int i = 8; i <= 12; i++) {
        assertTrue(Validity.isValid(validity, i), "bit " + i);
      }
      // Adjacent destination bits (0..3 and 13..14) stay null, bit 15 stays valid.
      assertEquals(0xA0, byteAt(validity, 0));
      assertEquals(0x9F, byteAt(validity, 1));
    }
  }

  @Test
  void doubleInversionRestoresTheNativePattern() {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment nativeNulls = bits(arena, 2);
      MemorySegment once = bits(arena, 2);
      MemorySegment twice = bits(arena, 2);
      nativeNulls.set(ValueLayout.JAVA_BYTE, 0, (byte) 0b10100111);
      nativeNulls.set(ValueLayout.JAVA_BYTE, 1, (byte) 0b00000011);
      Validity.invertNativeNullMask(nativeNulls, 0, once, 0, 16);
      Validity.invertNativeNullMask(once, 0, twice, 0, 16);
      for (int i = 0; i < 16; i++) {
        // The second inversion turns validity back into the native non-null bits.
        assertEquals(Validity.isValid(nativeNulls, i), Validity.isValid(twice, i), "bit " + i);
      }
    }
  }

  @Test
  void publicationTailIsClearedBeyondTheExposedCount() {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment validity = bits(arena, 2);
      Validity.fillRange(validity, 0, 16, true);
      Validity.clearPublicationTail(validity, 5, 16);
      assertEquals(0x1F, byteAt(validity, 0));
      assertEquals(0x00, byteAt(validity, 1));
      Validity.fillRange(validity, 0, 16, true);
      // A count not divisible by 8 clears only the exact tail range.
      Validity.clearPublicationTail(validity, 9, 16);
      assertEquals(0xFF, byteAt(validity, 0));
      assertEquals(0x01, byteAt(validity, 1));
      assertThrows(
          IllegalArgumentException.class, () -> Validity.clearPublicationTail(validity, -1, 16));
      assertThrows(
          IllegalArgumentException.class, () -> Validity.clearPublicationTail(validity, 17, 16));
    }
  }

  @Test
  void wordAtATimeInversionMatchesBitwiseReferenceAtEveryOffsetAndTail() {
    Random random = new Random(42);
    // Odd segment sizes exercise the partial-word paths at both segment ends.
    int sourceBytes = 37;
    int targetBytes = 45;
    for (int trial = 0; trial < 2_000; trial++) {
      byte[] source = new byte[sourceBytes];
      byte[] target = new byte[targetBytes];
      random.nextBytes(source);
      random.nextBytes(target);
      if (trial % 4 == 0) {
        java.util.Arrays.fill(source, (byte) 0);
      }
      long srcBit = random.nextInt(sourceBytes * 8);
      long dstBit = random.nextInt(targetBytes * 8);
      long maxBits = Math.min(sourceBytes * 8L - srcBit, targetBytes * 8L - dstBit);
      long bits = trial % 7 == 0 ? maxBits : random.nextInt((int) maxBits + 1);
      byte[] expected = target.clone();
      MemorySegment expectedSegment = MemorySegment.ofArray(expected);
      MemorySegment sourceSegment = MemorySegment.ofArray(source);
      boolean expectedNull = false;
      for (long i = 0; i < bits; i++) {
        boolean isNull = Validity.isValid(sourceSegment, srcBit + i);
        expectedNull |= isNull;
        if (isNull) {
          Validity.setNull(expectedSegment, dstBit + i);
        } else {
          Validity.setValid(expectedSegment, dstBit + i);
        }
      }
      boolean anyNull =
          Validity.invertNativeNullMask(
              sourceSegment, srcBit, MemorySegment.ofArray(target), dstBit, bits);
      String context = "src " + srcBit + ", dst " + dstBit + ", bits " + bits;
      assertEquals(expectedNull, anyNull, context);
      for (int i = 0; i < targetBytes; i++) {
        assertEquals(expected[i], target[i], context + ", byte " + i);
      }
    }
  }

  @Test
  void inversionRejectsRangesPastEitherSegment() {
    MemorySegment source = MemorySegment.ofArray(new byte[3]);
    byte[] targetBytes = {1, 2, 3};
    MemorySegment target = MemorySegment.ofArray(targetBytes);
    assertThrows(
        IndexOutOfBoundsException.class,
        () -> Validity.invertNativeNullMask(source, 1, target, 0, 24));
    assertThrows(
        IndexOutOfBoundsException.class,
        () -> Validity.invertNativeNullMask(source, 0, target, 1, 24));
    assertEquals(1, targetBytes[0], "a rejected inversion writes nothing");
    assertEquals(2, targetBytes[1]);
    assertEquals(3, targetBytes[2]);
  }

  private static final int[] MATRIX_LENGTHS = matrixLengths();

  private static int[] matrixLengths() {
    int[] lengths = new int[71 + 12];
    for (int i = 0; i <= 70; i++) {
      lengths[i] = i;
    }
    int[] edges = {127, 128, 129, 191, 192, 193, 255, 256, 257, 299, 300, 64 * 4};
    System.arraycopy(edges, 0, lengths, 71, edges.length);
    return lengths;
  }

  /**
   * copyInverted over source offsets 0-127, destination offsets 0-127, and lengths 0-300 (every
   * length up to 70 plus word edges), on sliced segments at odd byte addresses, against a
   * bit-by-bit reference: copied bits invert, bits before the range survive, bits after it up to
   * the next 64-bit boundary are zero, later words survive, and the result names any null.
   */
  @Test
  void copyInvertedMatchesABitByBitReferenceOverTheOffsetMatrix() {
    Random random = new Random(31_161L);
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment srcBacking = arena.allocate(64 + 1);
      MemorySegment dstBacking = arena.allocate(80 + 3);
      // Odd byte offsets make both segments unaligned slices.
      MemorySegment src = srcBacking.asSlice(1, 64);
      MemorySegment dst = dstBacking.asSlice(3, 80);
      byte[] srcBytes = new byte[64];
      byte[] dstBytes = new byte[80];
      for (int srcBit = 0; srcBit < 128; srcBit++) {
        for (int dstBit = srcBit % 9; dstBit < 128; dstBit += 9) {
          for (int length : MATRIX_LENGTHS) {
            if (srcBit + length > 512 || dstBit + length > 640) {
              continue;
            }
            random.nextBytes(srcBytes);
            random.nextBytes(dstBytes);
            MemorySegment.copy(MemorySegment.ofArray(srcBytes), 0, src, 0, 64);
            MemorySegment.copy(MemorySegment.ofArray(dstBytes), 0, dst, 0, 80);
            boolean anyNull = Validity.copyInverted(src, srcBit, dst, dstBit, length);
            boolean expectedNull = false;
            long tailEnd = length == 0 ? dstBit : ((dstBit + length + 63L) >>> 6) << 6;
            for (int bit = 0; bit < 640; bit++) {
              boolean before = (dstBytes[bit >>> 3] >>> (bit & 7) & 1) != 0;
              boolean expected;
              if (bit >= dstBit && bit < dstBit + length) {
                boolean nativeNull =
                    (srcBytes[(srcBit + bit - dstBit) >>> 3] >>> ((srcBit + bit - dstBit) & 7) & 1)
                        != 0;
                expectedNull |= nativeNull;
                expected = !nativeNull;
              } else if (bit >= dstBit + length && bit < tailEnd) {
                expected = false;
              } else {
                expected = before;
              }
              assertEquals(
                  expected,
                  Validity.isValid(dst, bit),
                  "src " + srcBit + " dst " + dstBit + " length " + length + " bit " + bit);
            }
            assertEquals(expectedNull, anyNull);
          }
        }
      }
    }
  }

  @Test
  void copyRangeMatchesABitByBitReferenceAndPreservesEveryOtherBit() {
    Random random = new Random(42_042L);
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment src = arena.allocate(64 + 5).asSlice(5, 64);
      MemorySegment dst = arena.allocate(80 + 1).asSlice(1, 80);
      byte[] srcBytes = new byte[64];
      byte[] dstBytes = new byte[80];
      for (int trial = 0; trial < 4000; trial++) {
        int srcBit = random.nextInt(128);
        int dstBit = random.nextInt(128);
        int length = random.nextInt(301);
        random.nextBytes(srcBytes);
        random.nextBytes(dstBytes);
        MemorySegment.copy(MemorySegment.ofArray(srcBytes), 0, src, 0, 64);
        MemorySegment.copy(MemorySegment.ofArray(dstBytes), 0, dst, 0, 80);
        Validity.copyRange(src, srcBit, dst, dstBit, length);
        for (int bit = 0; bit < 640; bit++) {
          boolean expected =
              bit >= dstBit && bit < dstBit + length
                  ? (srcBytes[(srcBit + bit - dstBit) >>> 3] >>> ((srcBit + bit - dstBit) & 7) & 1)
                      != 0
                  : (dstBytes[bit >>> 3] >>> (bit & 7) & 1) != 0;
          assertEquals(expected, Validity.isValid(dst, bit), "trial " + trial + " bit " + bit);
        }
      }
    }
  }

  @Test
  void copyInvertedRejectsOutOfRangeCopiesBeforeWriting() {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment src = bits(arena, 2);
      MemorySegment dst = bits(arena, 2);
      dst.set(ValueLayout.JAVA_BYTE, 0, (byte) 0x5A);
      assertThrows(
          IndexOutOfBoundsException.class, () -> Validity.copyInverted(src, 10, dst, 0, 7));
      assertThrows(
          IndexOutOfBoundsException.class, () -> Validity.copyInverted(src, 0, dst, 10, 7));
      assertThrows(IllegalArgumentException.class, () -> Validity.copyInverted(src, 0, dst, 0, -1));
      assertEquals(0x5A, byteAt(dst, 0));
      // A two-byte bitmap has no whole word: the tail is zeroed only inside the bitmap.
      assertFalse(Validity.copyInverted(src, 0, dst, 3, 0));
      assertEquals(0x5A, byteAt(dst, 0), "an empty copy writes nothing");
      dst.set(ValueLayout.JAVA_BYTE, 1, (byte) 0xFF);
      Validity.setValid(src, 1);
      assertTrue(Validity.copyInverted(src, 0, dst, 3, 4));
      // Bits 0-2 survive (0x5A), bits 3-6 are the inverted native bits 1,0,1,1, and the rest of
      // the bitmap is zeroed: 0b0110_1010.
      assertEquals(0b0110_1010, byteAt(dst, 0));
      assertEquals(0, byteAt(dst, 1));
    }
  }
}
