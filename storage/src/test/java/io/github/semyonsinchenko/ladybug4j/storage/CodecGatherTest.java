package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.CompressionType;
import io.github.semyonsinchenko.ladybug4j.storage.model.PageRange;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * {@link Codec#gather} decodes scattered in-page positions exactly like {@link Codec#decodeOne}, in
 * any order and up to the last value of a page, and bounds the group against the page before
 * writing anything.
 */
class CodecGatherTest {

  private static final int PAGE = NativeFormat.PAGE_SIZE;
  private static final long SENTINEL = 0x5A5A5A5A5A5A5A5AL;

  private static Codec open(CompressionType type, int width, boolean signed, long min, long max) {
    StorageMetadata.ColumnChunkMetadata metadata =
        new StorageMetadata.ColumnChunkMetadata(
            new PageRange(1, 1),
            1,
            new StorageMetadata.CompressionMetadata(
                new Int128(min, min < 0 ? -1 : 0),
                new Int128(max, max < 0 ? -1 : 0),
                type.nativeCode(),
                null,
                List.of(),
                "gather test"),
            "gather test");
    return Codecs.open(type.nativeCode(), width, signed, metadata, "gather test");
  }

  private static MemorySegment randomPage(Arena arena, long seed) {
    MemorySegment page = arena.allocate(PAGE);
    Random random = new Random(seed);
    for (long at = 0; at < PAGE; at += 8) {
      page.set(NativeLayouts.LE_LONG, at, random.nextLong());
    }
    return page;
  }

  /** Every position of the page, shuffled, so the last eight values land anywhere in the group. */
  private static long[] shuffledPositions(int valuesPerPage, long seed) {
    long[] positions = new long[valuesPerPage];
    for (int i = 0; i < valuesPerPage; i++) {
      positions[i] = i;
    }
    Random random = new Random(seed);
    for (int i = valuesPerPage - 1; i > 0; i--) {
      int j = random.nextInt(i + 1);
      long swap = positions[i];
      positions[i] = positions[j];
      positions[j] = swap;
    }
    return positions;
  }

  private static void assertGatherEqualsDecodeOne(Arena arena, Codec codec, long seed) {
    MemorySegment page = randomPage(arena, seed);
    int valuesPerPage = (int) codec.numValuesPerPage(PAGE);
    long[] order = shuffledPositions(valuesPerPage, seed);
    // A leading slot offsets the group, so from and dstByteOffset are exercised too.
    MemorySegment positions = arena.allocate((long) (valuesPerPage + 1) * 8);
    for (int i = 0; i < valuesPerPage; i++) {
      positions.set(NativeLayouts.LE_LONG, (long) (i + 1) * 8, order[i]);
    }
    MemorySegment dst = arena.allocate((long) valuesPerPage * 8);
    codec.gather(page, positions, 1, valuesPerPage, dst, 0);
    for (int i = 0; i < valuesPerPage; i++) {
      assertEquals(
          codec.decodeOne(page, (int) order[i]),
          dst.get(NativeLayouts.LE_LONG, (long) i * 8),
          "position " + order[i]);
    }
    // In place: each slot's position becomes its value.
    codec.gather(page, positions, 1, valuesPerPage, positions, 8);
    for (int i = 0; i < valuesPerPage; i++) {
      assertEquals(
          dst.get(NativeLayouts.LE_LONG, (long) i * 8),
          positions.get(NativeLayouts.LE_LONG, (long) (i + 1) * 8));
    }
  }

  @Test
  void bitpackedGatherEqualsDecodeOneAtEveryPosition() {
    try (Arena arena = Arena.ofConfined()) {
      for (int bits = 1; bits <= 63; bits++) {
        long max = (1L << bits) - 1;
        assertGatherEqualsDecodeOne(
            arena, open(CompressionType.INTEGER_BITPACKING, 8, false, 0, max), bits);
      }
      // Frame of reference, sign handling, and narrow stored widths.
      assertGatherEqualsDecodeOne(
          arena, open(CompressionType.INTEGER_BITPACKING, 8, false, 1000, 70000), 101);
      assertGatherEqualsDecodeOne(
          arena, open(CompressionType.INTEGER_BITPACKING, 8, true, -5000, 3000), 102);
      assertGatherEqualsDecodeOne(
          arena, open(CompressionType.INTEGER_BITPACKING, 4, false, 0, 1L << 30), 103);
      assertGatherEqualsDecodeOne(
          arena, open(CompressionType.INTEGER_BITPACKING, 2, true, -300, 300), 104);
    }
  }

  @Test
  void uncompressedGatherEqualsDecodeOneAtEveryPosition() {
    try (Arena arena = Arena.ofConfined()) {
      for (int width : new int[] {1, 2, 4, 8}) {
        assertGatherEqualsDecodeOne(
            arena, open(CompressionType.UNCOMPRESSED, width, false, 0, 0), 200 + width);
      }
    }
  }

  @Test
  void constantGatherFillsTheValueWithoutAPage() {
    try (Arena arena = Arena.ofConfined()) {
      Codec codec = open(CompressionType.CONSTANT, 8, false, 77, 77);
      MemorySegment positions = arena.allocate(3 * 8);
      positions.set(NativeLayouts.LE_LONG, 0, 5);
      positions.set(NativeLayouts.LE_LONG, 8, 1_000_000);
      positions.set(NativeLayouts.LE_LONG, 16, 0);
      MemorySegment dst = arena.allocate(3 * 8);
      codec.gather(null, positions, 0, 3, dst, 0);
      for (int i = 0; i < 3; i++) {
        assertEquals(77, dst.get(NativeLayouts.LE_LONG, (long) i * 8));
      }
    }
  }

  @Test
  void aPositionOutsideThePageFailsBeforeAnyWrite() {
    try (Arena arena = Arena.ofConfined()) {
      for (Codec codec :
          List.of(
              open(CompressionType.INTEGER_BITPACKING, 8, false, 0, (1L << 13) - 1),
              open(CompressionType.UNCOMPRESSED, 8, false, 0, 0))) {
        MemorySegment page = randomPage(arena, 7);
        int valuesPerPage = (int) codec.numValuesPerPage(PAGE);
        for (long outside : new long[] {valuesPerPage, -1, Integer.MAX_VALUE + 1L}) {
          // The bad position comes last, after positions that would decode fine.
          MemorySegment positions = arena.allocate(3 * 8);
          positions.set(NativeLayouts.LE_LONG, 0, 0);
          positions.set(NativeLayouts.LE_LONG, 8, valuesPerPage - 1);
          positions.set(NativeLayouts.LE_LONG, 16, outside);
          MemorySegment dst = arena.allocate(3 * 8);
          dst.fill((byte) 0x5A);
          assertThrows(FormatException.class, () -> codec.gather(page, positions, 0, 3, dst, 0));
          for (int i = 0; i < 3; i++) {
            assertEquals(SENTINEL, dst.get(NativeLayouts.LE_LONG, (long) i * 8));
          }
        }
      }
    }
  }

  @Test
  void booleanBitpackingRefusesToGather() {
    try (Arena arena = Arena.ofConfined()) {
      Codec codec = open(CompressionType.BOOLEAN_BITPACKING, 1, false, 0, 1);
      MemorySegment positions = arena.allocate(8);
      MemorySegment dst = arena.allocate(8);
      FormatException failure =
          assertThrows(
              FormatException.class,
              () -> codec.gather(randomPage(arena, 9), positions, 0, 1, dst, 0));
      assertEquals(
          "gather test: boolean bit-packed body cannot hold gathered integer values",
          failure.getMessage());
    }
  }
}
