package io.github.semyonsinchenko.ladybug4j.common.compat.ser;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.ByteBuffer;
import org.junit.jupiter.api.Test;

class NativeUuidTest {

  private static final long DB_ID_LOW = 0x8dc694365d4c0a01L;
  private static final long DB_ID_HIGH = 0xce791bef4e1844abL;

  @Test
  void rendersTheFixtureDatabaseIdInNativeForm() {
    NativeUuid id = new NativeUuid(new Int128(DB_ID_LOW, DB_ID_HIGH));
    assertEquals("4e791bef-4e18-44ab-8dc6-94365d4c0a01", id.toStandardString());
  }

  @Test
  void zeroUuidKeepsTheOrderFlipVisible() {
    // v0.21.1 flips the top bit so 'order by uuid' matches varchar ordering; the zero uuid
    // therefore renders with a leading 8 in the first group.
    NativeUuid zero = new NativeUuid(new Int128(0, 0));
    assertEquals("80000000-0000-0000-0000-000000000000", zero.toStandardString());
  }

  @Test
  void nativeBytesRoundTrip() {
    NativeUuid id = new NativeUuid(new Int128(DB_ID_LOW, DB_ID_HIGH));
    byte[] bytes = id.toNativeBytes();
    assertEquals(NativeUuid.NATIVE_BYTE_WIDTH, bytes.length);
    byte[] expected = new FormatWriter().writeInt128(id.value()).toBytes();
    assertEquals(
        NativeUuid.class.getName(),
        NativeUuid.fromNativeBytes(ByteBuffer.wrap(expected)).getClass().getName());
    assertEquals(id, NativeUuid.fromNativeBytes(ByteBuffer.wrap(bytes)));
  }
}
