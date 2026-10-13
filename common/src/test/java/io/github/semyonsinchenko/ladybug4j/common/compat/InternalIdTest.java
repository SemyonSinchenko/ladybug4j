package io.github.semyonsinchenko.ladybug4j.common.compat;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Test;

class InternalIdTest {

  // Recorded v0.21.1 representation: AoS struct { uint64 offset; uint64 tableID; }, little-endian.
  private static final byte[] RECORDED = {
    (byte) 0x88,
    0x77,
    0x66,
    0x55,
    0x44,
    0x33,
    0x22,
    0x11, // offset = 0x1122334455667788L
    0x03,
    0x00,
    0x00,
    0x00,
    0x00,
    0x00,
    0x00,
    0x00 // tableId = 3
  };

  @Test
  void roundTripMatchesRecordedNativeBytes() {
    InternalId id = InternalId.fromNativeAos(RECORDED);
    assertEquals(new InternalId(3, 0x1122334455667788L), id);
    assertArrayEquals(RECORDED, id.toNativeAos());
  }

  @Test
  void logicalOrderIsTableIdThenOffsetButBytesAreOffsetFirst() {
    InternalId id = new InternalId(3, 1);
    byte[] bytes = id.toNativeAos();
    ByteBuffer view = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
    assertEquals(1L, view.getLong());
    assertEquals(3L, view.getLong());
  }

  @Test
  void invalidConstantsMatchNativeSentinels() {
    InternalId invalid = InternalId.invalid();
    assertArrayEquals(new InternalId(-1L, -1L).toNativeAos(), invalid.toNativeAos());
    ByteBuffer allOnes = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
    for (int i = 0; i < 16; i++) {
      allOnes.put((byte) 0xFF);
    }
    allOnes.flip();
    assertEquals(InternalId.invalid(), InternalId.fromNativeAos(allOnes));
  }

  @Test
  void byteBufferOverloadReadsSixteenBytesWithoutMovingPosition() {
    ByteBuffer buffer = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN);
    buffer.put(RECORDED);
    buffer.flip();
    InternalId id = InternalId.fromNativeAos(buffer);
    assertEquals(new InternalId(3, 0x1122334455667788L), id);
    assertEquals(0, buffer.position());
  }

  @Test
  void rejectsWrongLength() {
    assertThrows(IllegalArgumentException.class, () -> InternalId.fromNativeAos(new byte[8]));
  }
}
