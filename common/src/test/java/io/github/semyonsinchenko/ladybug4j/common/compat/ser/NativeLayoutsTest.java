package io.github.semyonsinchenko.ladybug4j.common.compat.ser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.ByteOrderKind;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import java.util.List;
import org.junit.jupiter.api.Test;

class NativeLayoutsTest {

  private static final List<ValueLayout> LAYOUTS =
      List.of(
          NativeLayouts.LE_SHORT,
          NativeLayouts.LE_INT,
          NativeLayouts.LE_LONG,
          NativeLayouts.LE_FLOAT,
          NativeLayouts.LE_DOUBLE);

  @Test
  void everyLayoutIsLittleEndianAndUnaligned() {
    assertEquals(ByteOrder.LITTLE_ENDIAN, NativeLayouts.ORDER);
    for (ValueLayout layout : LAYOUTS) {
      assertEquals(ByteOrder.LITTLE_ENDIAN, layout.order(), layout.toString());
      assertEquals(1, layout.byteAlignment(), layout.toString());
    }
  }

  @Test
  void readsLittleEndianAtAnOddOffset() {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment segment = arena.allocate(16);
      for (int i = 0; i < 16; i++) {
        segment.set(ValueLayout.JAVA_BYTE, i, (byte) (i + 1));
      }
      assertEquals(0x0302, segment.get(NativeLayouts.LE_SHORT, 1));
      assertEquals(0x05040302, segment.get(NativeLayouts.LE_INT, 1));
      assertEquals(0x0908070605040302L, segment.get(NativeLayouts.LE_LONG, 1));
    }
  }

  @Test
  void aBigEndianContractFailsInsteadOfReadingWrongBytes() {
    assertEquals(ByteOrder.LITTLE_ENDIAN, NativeLayouts.byteOrder(ByteOrderKind.LITTLE_ENDIAN));
    IllegalStateException failure =
        assertThrows(
            IllegalStateException.class, () -> NativeLayouts.byteOrder(ByteOrderKind.BIG_ENDIAN));
    assertEquals(
        "NativeFormat.BYTE_ORDER is BIG_ENDIAN; the native layouts are little-endian only",
        failure.getMessage());
  }
}
