package io.github.semyonsinchenko.ladybug4j.common.vector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryOwner;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPurpose;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.NativeAllocator;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.Validity;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.List;
import java.util.Random;
import org.apache.arrow.vector.BigIntVector;
import org.junit.jupiter.api.Test;

/**
 * Readable padding past the last bitmap word: every bitmap the engine allocates carries {@link
 * Validity#PADDING_BYTES} zero bytes past its last bit, so kernels load its words without an
 * end-of-buffer path; foreign bitmaps keep the checked path, and exports keep their lengths.
 */
class BitmapPaddingTest {

  private static final int ROWS = 100;

  @Test
  void paddedWordAccessMatchesTheCheckedPathAtEveryShift() {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment bitmap = arena.allocate(Validity.paddedBytes(200));
      Random random = new Random(12411);
      for (long i = 0; i < (200 + 7) / 8; i++) {
        bitmap.set(ValueLayout.JAVA_BYTE, i, (byte) random.nextInt());
      }
      for (long bit = 0; bit < 200; bit++) {
        assertTrue(Validity.wordsReadable(bitmap, bit + 1), "bit " + bit);
        assertEquals(Validity.loadWord(bitmap, bit), Validity.loadPaddedWord(bitmap, bit));
      }
      MemorySegment copy = arena.allocate(bitmap.byteSize());
      copy.copyFrom(bitmap);
      for (int word = 0; word < (200 + 63) / 64; word++) {
        long mask = random.nextLong();
        long bits = random.nextLong();
        Validity.storeWord(bitmap, word, mask, bits);
        Validity.storePaddedWord(copy, word, mask, bits);
      }
      assertEquals(-1L, bitmap.mismatch(copy), "padded and checked stores agree");
    }
  }

  @Test
  void aWordLoadNeedsItsWordAndOneMoreByte() {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment bitmap = arena.allocate(17);
      assertTrue(Validity.wordsReadable(bitmap, 0), "an empty range reads nothing");
      assertTrue(Validity.wordsReadable(bitmap, 72), "last bit 71 is in byte 8; 8 + 9 = 17");
      assertFalse(Validity.wordsReadable(bitmap, 73), "last bit 72 is in byte 9; 9 + 9 > 17");
      assertEquals(9, Validity.paddedBytes(1));
      assertEquals(21, Validity.paddedBytes(100));
    }
  }

  @Test
  void ownedValidityAndBooleanValuesArePaddedWithZeroBytes() {
    try (MemoryScope scope = MemoryScope.create("padding", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunkState state = DataChunkState.create(ROWS, governor, scope);
      ValueVector longs =
          ValueVector.allocate(VectorLayout.fixedWidth(8, true), ROWS, state, governor, scope);
      ValueVector bools =
          ValueVector.allocate(VectorLayout.booleanLayout(true), ROWS, state, governor, scope);
      for (int i = 0; i < ROWS; i++) {
        bools.setBoolean(i, true);
      }
      for (MemorySegment bitmap :
          List.of(longs.validitySegment(), bools.validitySegment(), bools.dataSnapshot())) {
        assertTrue(bitmap.byteSize() >= Validity.paddedBytes(ROWS), bitmap.toString());
        assertTrue(Validity.wordsReadable(bitmap, ROWS));
        for (long i = (ROWS + 7) / 8; i < bitmap.byteSize(); i++) {
          assertEquals(0, bitmap.get(ValueLayout.JAVA_BYTE, i), "padding byte " + i);
        }
        // The word at the last row holds that row's bit and zero bits past it.
        assertEquals(1L, Validity.loadPaddedWord(bitmap, ROWS - 1));
      }
      longs.close();
      bools.close();
    }
  }

  @Test
  void aSlicedWindowOfAnOwnedVectorStaysReadable() {
    try (MemoryScope scope = MemoryScope.create("padding", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunkState state = DataChunkState.create(ROWS, governor, scope);
      ValueVector vector =
          ValueVector.allocate(VectorLayout.fixedWidth(8, true), ROWS, state, governor, scope);
      vector.setNull(ROWS - 1);
      vector.setBaseAndCount(37, ROWS - 37);
      VectorView view = vector.view();
      assertTrue(Validity.wordsReadable(view.validity(), (long) view.base() + view.count()));
      assertEquals(
          Validity.loadWord(view.validity(), view.base() + 60L),
          Validity.loadPaddedWord(view.validity(), view.base() + 60L));
      vector.close();
    }
  }

  @Test
  void aForeignBitmapKeepsTheCheckedPath() {
    try (NativeAllocator allocator = new NativeAllocator();
        MemoryScope scope = MemoryScope.create("foreign", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunkState state = DataChunkState.create(ROWS, governor, scope);
      MemoryOwner data =
          MemoryOwner.allocate(allocator, 8L * ROWS, MemoryPurpose.DATA, governor, scope);
      MemoryOwner validity =
          MemoryOwner.allocate(allocator, (ROWS + 7) / 8, MemoryPurpose.VALIDITY, governor, scope);
      try (var lease = validity.lease()) {
        // The owner may round its allocation up; only the bitmap's own bytes are set.
        lease.segment().fill((byte) 0);
        lease.segment().asSlice(0, ROWS / 8).fill((byte) 0xFF);
        lease.segment().set(ValueLayout.JAVA_BYTE, ROWS / 8, (byte) 0x0B);
      }
      ValueVector vector =
          ValueVector.adoptBuffers(
              VectorLayout.fixedWidth(8, true),
              ROWS,
              state,
              List.of(data, validity),
              governor,
              scope);
      MemorySegment bitmap = vector.view().validity();
      assertFalse(Validity.wordsReadable(bitmap, ROWS), "an adopted bitmap has no padding");
      // Bits 96..99 are 1, 1, 0, 1; the checked load reads zero past the end.
      assertEquals(0b1011L, Validity.loadWord(bitmap, 96));
      vector.close();
      data.close();
      validity.close();
    }
  }

  @Test
  void bitmaskSelectionsArePadded() {
    try (MemoryScope scope = MemoryScope.create("selection", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      SelectionVector selection =
          SelectionVector.bitmask(new long[] {0b101L, 1L << 35}, 3, ROWS, governor, scope);
      MemorySegment words = selection.bitmaskWords();
      assertTrue(words.byteSize() >= 2 * 8 + Validity.PADDING_BYTES, words.toString());
      assertTrue(Validity.wordsReadable(words, ROWS));
      assertEquals(0L, words.get(ValueLayout.JAVA_LONG_UNALIGNED, 16), "the padding is zero");
      selection.close();
    }
  }

  @Test
  void anExportedValidityBufferKeepsItsUnpaddedLength() {
    try (MemoryScope scope = MemoryScope.create("export", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      DataChunkState state = DataChunkState.create(ROWS, governor, scope);
      ValueVector vector =
          ValueVector.allocate(VectorLayout.fixedWidth(8, true), ROWS, state, governor, scope);
      for (int i = 0; i < ROWS; i++) {
        vector.setLong(i, i);
      }
      vector.setNull(ROWS - 1);
      vector.setBaseAndCount(0, ROWS);
      try (ArrowVectorView view = ArrowVectorView.retain(vector, governor.metrics())) {
        BigIntVector exported = (BigIntVector) view.arrowVector();
        assertEquals((ROWS + 7) / 8, exported.getValidityBuffer().capacity());
        assertTrue(exported.isNull(ROWS - 1));
      }
      vector.close();
    }
  }
}
