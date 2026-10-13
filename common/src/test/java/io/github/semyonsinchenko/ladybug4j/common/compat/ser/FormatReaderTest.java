package io.github.semyonsinchenko.ladybug4j.common.compat.ser;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class FormatReaderTest {

  private static byte[] bytes(int... values) {
    byte[] out = new byte[values.length];
    for (int i = 0; i < values.length; i++) {
      out[i] = (byte) values[i];
    }
    return out;
  }

  @Test
  void readsLittleEndianPrimitivesWithoutAlignment() {
    FormatReader reader =
        FormatReader.over(bytes(0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0A));
    assertEquals(0x01, reader.readU8());
    assertEquals(0x0302, reader.readU16());
    assertEquals(0x07060504, reader.readI32());
    assertEquals(0x0908L, reader.readU16());
    assertEquals(0x0A, reader.readU8());
    assertEquals(10, reader.position());
    assertFalse(reader.hasRemaining());
  }

  @Test
  void unalignedStartsAreAllowed() {
    byte[] region = bytes(0xFF, 0x11, 0x22, 0x33, 0x44);
    FormatReader reader = FormatReader.over(region, 1, 4);
    assertEquals(0x44332211, reader.readI32());
    assertEquals(4, reader.position());
    assertEquals(0, reader.remaining());
  }

  @Test
  void slicesAreBoundedSubRegions() {
    FormatReader outer = FormatReader.over(bytes(1, 2, 3, 4, 5, 6));
    FormatReader inner = outer.slice(3);
    assertEquals(0x0201, inner.readU16());
    assertEquals(0x03, inner.readU8());
    FormatException truncated = assertThrows(FormatException.class, () -> inner.readU8());
    assertTrue(truncated.getMessage().contains("truncated"));
    // The outer cursor never moved.
    assertEquals(0, outer.position());
    assertEquals(0x01, outer.readU8());
  }

  @Test
  void signedAndUnsignedCarryNativeValueRanges() {
    FormatReader reader =
        FormatReader.over(
            new FormatWriter()
                .writeI16(-32768)
                .writeI16(32767)
                .writeI32(Integer.MIN_VALUE)
                .writeI32(Integer.MAX_VALUE)
                .writeI64(Long.MIN_VALUE)
                .writeI64(Long.MAX_VALUE)
                .toBytes());
    assertEquals(-32768, reader.readI16());
    assertEquals(32767, reader.readI16());
    assertEquals(Integer.MIN_VALUE, reader.readI32());
    assertEquals(Integer.MAX_VALUE, reader.readI32());
    assertEquals(Long.MIN_VALUE, reader.readI64());
    assertEquals(Long.MAX_VALUE, reader.readI64());
  }

  @Test
  void unsignedValuesReachTheNativeMaxima() {
    FormatReader reader = FormatReader.over(new FormatWriter().writeI32(-1).writeI64(-1).toBytes());
    assertEquals(0xFFFFFFFFL, reader.readU32());
    assertEquals(-1L, reader.readU64());
  }

  @Test
  void floatBitsPreservePatternsIncludingNaNAndNegativeZero() {
    FormatWriter writer =
        new FormatWriter()
            .writeF32Bits(Float.NaN)
            .writeF32Bits(-0.0f)
            .writeF64Bits(-0.0d)
            .writeF64Bits(Double.longBitsToDouble(0x7FF8000000000001L));
    FormatReader reader = FormatReader.over(writer.toBytes());
    assertEquals(0x7FC00000, Float.floatToRawIntBits(reader.readF32Bits()));
    assertEquals(0x80000000, Float.floatToRawIntBits(reader.readF32Bits()));
    assertEquals(0x8000000000000000L, Double.doubleToRawLongBits(reader.readF64Bits()));
    assertEquals(0x7FF8000000000001L, Double.doubleToRawLongBits(reader.readF64Bits()));
  }

  @Test
  void boolDecodesStrictly() {
    assertEquals(false, FormatReader.over(bytes(0)).readBool());
    assertEquals(true, FormatReader.over(bytes(1)).readBool());
    FormatException invalid =
        assertThrows(FormatException.class, () -> FormatReader.over(bytes(2)).readBool());
    assertTrue(invalid.getMessage().contains("invalid bool byte 2"));
  }

  @Test
  void stringsCarryALengthPrefixAndRequireUtf8() {
    FormatReader reader =
        FormatReader.over(new FormatWriter().writeString("héllo").writeString("").toBytes());
    assertEquals("héllo", reader.readString(64));
    assertEquals("", reader.readString(64));
  }

  @Test
  void malformedUtf8FailsDeterministically() {
    byte[] malformed = new FormatWriter().writeI64(3).writeI64(0).toBytes();
    malformed[8] = (byte) 0xFF;
    malformed[9] = (byte) 0xFE;
    malformed[10] = (byte) 0xFD;
    FormatException failure =
        assertThrows(FormatException.class, () -> FormatReader.over(malformed).readString(64));
    assertTrue(failure.getMessage().contains("UTF-8"));
  }

  @Test
  void declaredStringLengthIsCheckedBeforeCopying() {
    byte[] huge = new FormatWriter().writeI64(1L << 40).writeI64(1).toBytes();
    FormatException failure =
        assertThrows(FormatException.class, () -> FormatReader.over(huge).readString(1 << 20));
    assertTrue(failure.getMessage().contains("maximum"));

    byte[] truncated = new FormatWriter().writeI64(100).writeI64(1).toBytes();
    failure =
        assertThrows(FormatException.class, () -> FormatReader.over(truncated).readString(1 << 20));
    assertTrue(failure.getMessage().contains("truncated"));
  }

  @Test
  void vectorCountsAreCheckedBeforeElementDecoding() {
    FormatReader reader =
        FormatReader.over(
            new FormatWriter().writeVectorCount(3).writeU8(1).writeU8(2).writeU8(3).toBytes());
    assertEquals(3, reader.readVectorCount(8, 1));

    FormatReader capped =
        FormatReader.over(new FormatWriter().writeVectorCount(9).writeI64(0).writeU8(0).toBytes());
    FormatException failure =
        assertThrows(FormatException.class, () -> capped.readVectorCount(8, 1));
    assertTrue(failure.getMessage().contains("maximum"));

    FormatReader truncated =
        FormatReader.over(new FormatWriter().writeVectorCount(3).writeU8(1).writeU8(2).toBytes());
    failure = assertThrows(FormatException.class, () -> truncated.readVectorCount(8, 1));
    assertTrue(failure.getMessage().contains("truncated"));

    FormatReader unsignedHigh =
        FormatReader.over(new FormatWriter().writeVectorCount(Long.MIN_VALUE).toBytes());
    failure = assertThrows(FormatException.class, () -> unsignedHigh.readVectorCount(8, 1));
    assertTrue(failure.getMessage().contains("9223372036854775808"));

    FormatReader overflow =
        FormatReader.over(new FormatWriter().writeVectorCount(Long.MAX_VALUE).toBytes());
    failure =
        assertThrows(
            FormatException.class,
            () -> overflow.readVectorCount(Long.MAX_VALUE, Integer.MAX_VALUE));
    assertTrue(failure.getMessage().contains("overflows"));
  }

  @Test
  void optionalFlagUsesNativeIsNullPolarity() {
    FormatReader absent =
        FormatReader.over(new FormatWriter().writeOptionalPresent(false).toBytes());
    assertFalse(absent.readOptionalPresent());
    FormatReader present =
        FormatReader.over(new FormatWriter().writeOptionalPresent(true).writeI64(42).toBytes());
    assertTrue(present.readOptionalPresent());
    assertEquals(42, present.readI64());
  }

  @Test
  void enumTagsValidateMembership() {
    FormatReader reader = FormatReader.over(bytes(23));
    assertEquals(23, reader.readEnumU8("LogicalTypeID", 23, 50));
    FormatException unknown =
        assertThrows(
            FormatException.class,
            () -> FormatReader.over(bytes(99)).readEnumU8("LogicalTypeID", 23, 50));
    assertTrue(unknown.getMessage().contains("unknown LogicalTypeID tag 99"));
  }

  @Test
  void everyTruncationPrefixOfACompositeValueFails() {
    byte[] complete =
        new FormatWriter()
            .writeU8(0x4C)
            .writeI64(47)
            .writeI32(17)
            .writeInt128(new Int128(1, 2))
            .writeString("tail")
            .toBytes();
    for (int prefix = 0; prefix < complete.length; prefix++) {
      FormatReader reader = FormatReader.over(complete, 0, prefix);
      assertThrows(
          FormatException.class,
          () -> decodeAll(reader),
          "prefix " + prefix + " of " + complete.length + " must fail deterministically");
    }
    FormatReader whole = FormatReader.over(complete);
    decodeAll(whole);
    assertEquals(0, whole.remaining());
  }

  private static void decodeAll(FormatReader reader) {
    reader.readU8();
    reader.readI64();
    reader.readI32();
    reader.readInt128();
    reader.readString(1024);
  }

  @Test
  void skipAndReadBytesRespectBounds() {
    FormatReader reader = FormatReader.over(bytes(1, 2, 3, 4));
    reader.skip(2);
    assertArrayEquals(new byte[] {3, 4}, reader.readBytes(2));
    assertThrows(FormatException.class, () -> reader.readBytes(1));
    assertThrows(FormatException.class, () -> reader.skip(1));
  }

  @Test
  void regionBoundsAreValidatedOnceAtConstruction() {
    byte[] region = bytes(1, 2, 3);
    assertThrows(IllegalArgumentException.class, () -> FormatReader.over(region, 2, 2));
    assertThrows(IllegalArgumentException.class, () -> FormatReader.over(region, -1, 1));
    FormatReader ok = FormatReader.over(region, 3, 0);
    assertEquals(0, ok.remaining());
  }

  @Test
  void regionBytesAreBorrowedNotCopied() {
    byte[] region = "Ladybug".getBytes(StandardCharsets.US_ASCII);
    FormatReader reader = FormatReader.over(region);
    region[0] = 'X';
    assertEquals('X', reader.readU8());
  }
}
