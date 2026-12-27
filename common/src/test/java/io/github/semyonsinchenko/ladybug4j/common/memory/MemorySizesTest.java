package io.github.semyonsinchenko.ladybug4j.common.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.common.memory.accounting.MemorySizes;
import org.junit.jupiter.api.Test;

/** Checked allocation-size arithmetic. */
class MemorySizesTest {

  @Test
  void addsAndMultipliesWithCheckedOverflow() {
    assertEquals(7, MemorySizes.checkedAdd(3, 4));
    assertEquals(12, MemorySizes.checkedMultiply(3, 4));
    assertThrows(ArithmeticException.class, () -> MemorySizes.checkedAdd(Long.MAX_VALUE, 1));
    assertThrows(ArithmeticException.class, () -> MemorySizes.checkedMultiply(Long.MAX_VALUE, 2));
    assertThrows(ArithmeticException.class, () -> MemorySizes.checkedMultiply(1L << 40, 1L << 40));
  }

  @Test
  void alignsSizesUpToPowerOfTwoBoundaries() {
    assertEquals(0, MemorySizes.alignedSize(0, 8));
    assertEquals(8, MemorySizes.alignedSize(1, 8));
    assertEquals(8, MemorySizes.alignedSize(8, 8));
    assertEquals(16, MemorySizes.alignedSize(9, 8));
    assertEquals(64, MemorySizes.alignedSize(33, 64));
    assertEquals(1, MemorySizes.alignedSize(1, 1));
  }

  @Test
  void rejectsBadAlignmentAndOverflow() {
    assertThrows(IllegalArgumentException.class, () -> MemorySizes.alignedSize(8, 0));
    assertThrows(IllegalArgumentException.class, () -> MemorySizes.alignedSize(8, 12));
    assertThrows(IllegalArgumentException.class, () -> MemorySizes.alignedSize(8, -8));
    assertThrows(IllegalArgumentException.class, () -> MemorySizes.alignedSize(-1, 8));
    assertThrows(ArithmeticException.class, () -> MemorySizes.alignedSize(Long.MAX_VALUE - 2, 8));
  }
}
