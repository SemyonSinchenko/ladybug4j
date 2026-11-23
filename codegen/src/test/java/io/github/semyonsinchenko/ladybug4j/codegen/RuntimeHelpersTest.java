package io.github.semyonsinchenko.ladybug4j.codegen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.codegen.runtime.StageFrame;
import io.github.semyonsinchenko.ladybug4j.codegen.runtime.VectorOps;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The generated-stage runtime: the frame and the checked little-endian byte helpers. */
class RuntimeHelpersTest {

  @Tag("allocation")
  @Test
  void resettingTheFrameBetweenBatchesAllocatesNothing() {
    StageFrame frame = new StageFrame(4, 2, 32, 2, 2, 2, 4, 1, 3);
    long bytes =
        AllocationBudget.bytesPerIteration(
            2_000,
            1_000,
            () -> {
              frame.resetResults();
              long[] mask = frame.mask[0];
              for (int w = 0; w < mask.length; w++) {
                mask[w] = -1L;
              }
              frame.end[0] = 2048;
              frame.errorRow[0] = 3;
            });
    assertEquals(0, bytes);
  }

  @Test
  void resetErrorsClearsEveryDeferredFailure() {
    StageFrame frame = new StageFrame(4, 2, 32, 2, 2, 2, 4, 1, 3);
    frame.errorRow[0] = 7;
    frame.failedNode = 0;
    frame.errors.fail();
    frame.resetErrors();
    assertEquals(-1, frame.errorRow[0]);
    assertEquals(-1, frame.failedNode);
    assertFalse(frame.errors.takeFailure(), "reset clears a recorded sink failure");
  }

  @Test
  void utf8RangeReadsStartAndLengthOnce() {
    try (Arena arena = Arena.ofConfined()) {
      int rows = 4;
      MemorySegment data = arena.allocate(64);
      MemorySegment offsets = arena.allocate((rows + 1) * 4L);
      int[] offsetsAt = {0, 3, 5, 5, 9};
      for (int row = 0; row <= rows; row++) {
        offsets.set(
            ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN),
            (long) row * 4,
            offsetsAt[row]);
      }
      long second = VectorOps.utf8Range(data, offsets, 0, 1);
      assertEquals(3, VectorOps.utf8Start(second));
      assertEquals(2, VectorOps.utf8Length(second));
      long empty = VectorOps.utf8Range(data, offsets, 0, 2);
      assertEquals(5, VectorOps.utf8Start(empty));
      assertEquals(0, VectorOps.utf8Length(empty));
      // A base shifts the row: buffer row 3 through base 1 and row 2.
      long last = VectorOps.utf8Range(data, offsets, 1, 2);
      assertEquals(5, VectorOps.utf8Start(last));
      assertEquals(4, VectorOps.utf8Length(last));
    }
  }

  @Test
  void utf8RangeRejectsAnOutOfRangeEnd() {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment data = arena.allocate(4);
      MemorySegment offsets = arena.allocate(8);
      offsets.set(ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN), 0L, 0);
      offsets.set(ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN), 4L, 9);
      assertThrows(IllegalStateException.class, () -> VectorOps.utf8Range(data, offsets, 0, 0));
    }
  }

  @Test
  void bitAndWordAccessAreLittleEndianAndBoundsSafe() {
    MemorySegment bitmap = MemorySegment.ofArray(new byte[8]);
    VectorOps.setBit(bitmap, 0, true);
    VectorOps.setBit(bitmap, 9, true);
    assertTrue(VectorOps.bit(bitmap, 0));
    assertFalse(VectorOps.bit(bitmap, 1));
    assertTrue(VectorOps.bit(bitmap, 9));
    VectorOps.storeWord(bitmap, 0, -1L);
    assertEquals(-1L, VectorOps.wordAt(bitmap, 0));
  }
}
