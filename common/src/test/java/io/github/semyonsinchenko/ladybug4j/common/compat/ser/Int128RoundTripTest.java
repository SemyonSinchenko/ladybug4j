package io.github.semyonsinchenko.ladybug4j.common.compat.ser;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class Int128RoundTripTest {

  @Test
  void halvesEncodeLowThenHighLittleEndian() {
    byte[] bytes = new Int128(0x0102030405060708L, 0xF1F2F3F4F5F6F7F8L).toNativeBytes();
    // low half first, little-endian; then high half, little-endian.
    assertArrayEquals(
        new byte[] {8, 7, 6, 5, 4, 3, 2, 1, -8, -9, -10, -11, -12, -13, -14, -15}, bytes);
  }

  @Test
  void decodesNativeBytes() {
    Int128 value = new Int128(0x8dc694365d4c0a01L, 0xce791bef4e1844abL);
    Int128 decoded = Int128.fromNativeBytes(java.nio.ByteBuffer.wrap(value.toNativeBytes()));
    assertEquals(value, decoded);
  }

  @Test
  void widthMatchesTheLedger() {
    assertEquals(16, Int128.NATIVE_BYTE_WIDTH);
  }
}
