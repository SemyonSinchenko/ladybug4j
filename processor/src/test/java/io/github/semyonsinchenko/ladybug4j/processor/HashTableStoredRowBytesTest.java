package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.processor.result.RowBuffer;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The stored bytes of a hash-table row are pinned (hash-table scenario "Stored row bytes are
 * pinned"): one row with a value of every value form and one null row, stored in a hash-table row
 * buffer, with exact validity, value, offset and string bytes. The hash-table chunk borrows the
 * same {@code forHashTable} geometry, so the bytes are the chunk's bytes.
 */
class HashTableStoredRowBytesTest {

  @Test
  void oneRowOfEveryFormAndOneNullRowAreStoredWithPinnedBytes() {
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("stored-row-bytes", ScopeRole.QUERY)) {
      DataChunkState state = DataChunkState.create(4, governor, scope);
      List<VectorLayout> layouts =
          List.of(
              VectorLayout.fixedWidth(1, true),
              VectorLayout.fixedWidth(2, true),
              VectorLayout.fixedWidth(4, true),
              VectorLayout.fixedWidth(8, true),
              VectorLayout.fixedWidth(16, true),
              VectorLayout.booleanLayout(true),
              VectorLayout.utf8(true),
              VectorLayout.internalId(true));
      ValueVector[] sources = new ValueVector[layouts.size()];
      try {
        for (int c = 0; c < layouts.size(); c++) {
          sources[c] = ValueVector.allocate(layouts.get(c), 4, state, governor, scope);
          fill(sources[c], layouts.get(c));
        }
        try (RowBuffer buffer = RowBuffer.forHashTable(layouts, governor, scope, 4)) {
          VectorView[] views = new VectorView[sources.length];
          for (int c = 0; c < sources.length; c++) {
            views[c] = sources[c].view();
          }
          int[] chunkOf = {0, 0, 0, 0, 0, 0, 0, 0};
          int[][] positions = {{0, 1}, {0, 1}, {0, 1}, {0, 1}, {0, 1}, {0, 1}, {0, 1}, {0, 1}};
          buffer.append(views, chunkOf, positions, 2);
          assertEquals(2, buffer.rows());

          // Arrow-polarity validity: row 0 valid, row 1 null, zero tail.
          for (int c = 0; c < layouts.size(); c++) {
            assertArrayEquals(
                bytes(new byte[] {1}, 8), bytes(buffer.validity(c)), "validity column " + c);
            assertTrue(isValid(buffer.validity(c), 0));
            assertFalse(isValid(buffer.validity(c), 1));
          }

          // Little-endian fixed widths at row * width; a null row stores zeros.
          assertArrayEquals(
              bytes(new byte[] {(byte) 0xFB, 0}, 2), head(buffer.values(0), 2), "INT8");
          assertArrayEquals(
              littleEndian(new byte[] {(byte) 0x18, (byte) 0xFC}, 2, 2),
              head(buffer.values(1), 4),
              "INT16");
          assertArrayEquals(
              littleEndian(new byte[] {(byte) 0xC0, 0x1D, (byte) 0xFE, (byte) 0xFF}, 4, 2),
              head(buffer.values(2), 8),
              "INT32");
          assertArrayEquals(
              littleEndian(
                  ByteBuffer.allocate(8)
                      .order(ByteOrder.LITTLE_ENDIAN)
                      .putLong(-1_234_567_890_123L)
                      .array(),
                  8,
                  2),
              head(buffer.values(3), 16),
              "INT64");
          assertArrayEquals(
              littleEndian(
                  ByteBuffer.allocate(16)
                      .order(ByteOrder.LITTLE_ENDIAN)
                      .putLong(0x0123_4567_89AB_CDEFL)
                      .putLong(0x0FED_CBA9_8765_4321L)
                      .array(),
                  16,
                  2),
              head(buffer.values(4), 32),
              "INT128 low word then high word");

          // Bit-packed Booleans: bit 0 of row 0 set, row 1 null leaves it clear.
          assertArrayEquals(bytes(new byte[] {1}, 8), bytes(buffer.values(5)), "BOOLEAN packed");

          // int64 end offsets [0, 3, 3] and the out-of-line bytes.
          MemorySegment ends = buffer.offsets(6);
          assertEquals(0, ends.get(ValueLayout.JAVA_LONG_UNALIGNED, 0));
          assertEquals(3, ends.get(ValueLayout.JAVA_LONG_UNALIGNED, 8));
          assertEquals(3, ends.get(ValueLayout.JAVA_LONG_UNALIGNED, 16));
          assertArrayEquals(
              "abc".getBytes(StandardCharsets.UTF_8), head(buffer.bytes(6), 3), "UTF-8 bytes");
          assertEquals(3, buffer.stringBytes(6));

          // Two int64[rows] arrays: table IDs then node offsets, a null row stores zeros.
          assertArrayEquals(
              littleEndian(
                  ByteBuffer.allocate(16)
                      .order(ByteOrder.LITTLE_ENDIAN)
                      .putLong(7)
                      .putLong(0)
                      .array(),
                  8,
                  2),
              head(buffer.values(7), 16),
              "internal-ID table IDs");
          assertArrayEquals(
              littleEndian(
                  ByteBuffer.allocate(16)
                      .order(ByteOrder.LITTLE_ENDIAN)
                      .putLong(42)
                      .putLong(0)
                      .array(),
                  8,
                  2),
              head(buffer.offsets(7), 16),
              "internal-ID offsets");
        }
      } finally {
        for (ValueVector source : sources) {
          if (source != null) {
            source.close();
          }
        }
        state.close();
      }
    }
    assertEquals(0, governor.outstandingBytes());
  }

  private static void fill(ValueVector vector, VectorLayout layout) {
    switch (layout.form()) {
      case BOOLEAN -> {
        vector.setBoolean(0, true);
        vector.setNull(1);
      }
      case UTF8 -> {
        vector.appendUtf8(0, "abc".getBytes(StandardCharsets.UTF_8));
        vector.setNull(1);
      }
      case INTERNAL_ID -> {
        vector.setId(0, new io.github.semyonsinchenko.ladybug4j.common.compat.InternalId(7, 42));
        vector.setNull(1);
      }
      case FIXED_WIDTH -> {
        int width = layout.byteWidth();
        long low;
        long high = 0;
        switch (width) {
          case 1 -> low = -5;
          case 2 -> low = -1000;
          case 4 -> low = -123456;
          case 8 -> low = -1_234_567_890_123L;
          case 16 -> {
            low = 0x0123_4567_89AB_CDEFL;
            high = 0x0FED_CBA9_8765_4321L;
          }
          default -> throw new AssertionError("width " + width);
        }
        switch (width) {
          case 1 -> vector.setByte(0, (byte) low);
          case 2 -> vector.setShort(0, (short) low);
          case 4 -> vector.setInt(0, (int) low);
          case 8 -> vector.setLong(0, low);
          default -> vector.setInt128(0, low, high);
        }
        vector.setNull(1);
      }
      case UNSUPPORTED -> throw new AssertionError(layout);
    }
    vector.setBaseAndCount(0, 2);
  }

  private static boolean isValid(MemorySegment validity, long row) {
    return ((validity.get(ValueLayout.JAVA_BYTE, row >>> 3) >>> (row & 7)) & 1) != 0;
  }

  private static byte[] bytes(MemorySegment segment) {
    return segment.toArray(ValueLayout.JAVA_BYTE);
  }

  private static byte[] head(MemorySegment segment, int length) {
    return segment.asSlice(0, length).toArray(ValueLayout.JAVA_BYTE);
  }

  /** A value followed by zero padding to {@code total} bytes. */
  private static byte[] bytes(byte[] first, int total) {
    byte[] out = new byte[total];
    System.arraycopy(first, 0, out, 0, first.length);
    return out;
  }

  /** {@code value}, zero-padded to {@code width * rows} bytes. */
  private static byte[] littleEndian(byte[] value, int width, int rows) {
    byte[] out = new byte[width * rows];
    System.arraycopy(value, 0, out, 0, value.length);
    return out;
  }
}
