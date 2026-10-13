package io.github.semyonsinchenko.ladybug4j.storage.wal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatReader;
import org.junit.jupiter.api.Test;

/** Golden and negative tests for the format-layer serialized value models. */
class SerializedValueVectorTest {

  /**
   * The first vector of a native TABLE_INSERTION payload (fixture WAL over the fixture database):
   * one STRING value "Eve", byte-verified against native output.
   */
  private static final byte[] NATIVE_STRING_VECTOR = {
    0x32, 0x14, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x32, 0x14, 0x00, 0x00,
    0x00, 0x00, 0x00, 0x00, 0x03, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x45, 0x76, 0x65
  };

  /** The second vector of the same payload: one INT64 value 29. */
  private static final byte[] NATIVE_INT64_VECTOR = {
    0x17, 0x02, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x17, 0x02, 0x00, 0x00,
    0x00, 0x00, 0x00, 0x00, 0x1D, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00
  };

  @Test
  void decodesTheNativeStringVector() {
    FormatReader reader = FormatReader.over(NATIVE_STRING_VECTOR);
    SerializedValueVector vector = decode(reader, 0, NATIVE_STRING_VECTOR.length);
    assertTrue(vector.decoded());
    assertEquals(1, vector.numValues());
    assertTrue(vector.allValid());
    assertEquals("STRING(STRING)", vector.logicalType().toString());
    SerializedValueVector.SerializedValue value = vector.values().get(0);
    assertFalse(value.isNull());
    assertEquals("Eve", value.value());
    assertEquals(reader.remaining(), 0);
  }

  @Test
  void decodesTheNativeInt64Vector() {
    FormatReader reader = FormatReader.over(NATIVE_INT64_VECTOR);
    SerializedValueVector vector = decode(reader, 100, NATIVE_INT64_VECTOR.length);
    assertTrue(vector.decoded());
    assertEquals(29L, vector.values().get(0).value());
  }

  @Test
  void decodesNullFlagsAndRendersNulls() {
    byte[] vector = new byte[NATIVE_STRING_VECTOR.length + 12];
    System.arraycopy(NATIVE_STRING_VECTOR, 0, vector, 0, 11); // type + numValues=1 + first flag
    vector[10] = 0x02; // (numValues low byte) -> two values
    vector[11] = 0x01; // first value null
    vector[12] = 0x00; // second value valid
    System.arraycopy(NATIVE_STRING_VECTOR, 12, vector, 13, NATIVE_STRING_VECTOR.length - 12);
    // The embedded template still carries numValues=1 inside copy positions; rebuild explicitly.
    vector = new byte[0];
    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
    out.writeBytes(new byte[] {0x32, 0x14, 0x00});
    WalTestWALs.writeLong(out, 3);
    out.write(1); // null
    out.write(0); // valid
    out.write(0); // third value
    out.writeBytes(new byte[] {0x32, 0x14, 0x00});
    out.write(1);
    WalTestWALs.writeInt(out, 0);
    WalTestWALs.writeLong(out, 2);
    out.writeBytes(new byte[] {'o', 'k'});
    out.writeBytes(new byte[] {0x32, 0x14, 0x00});
    out.write(0);
    WalTestWALs.writeInt(out, 0);
    WalTestWALs.writeLong(out, 2);
    out.writeBytes(new byte[] {'h', 'i'});
    out.writeBytes(new byte[] {0x32, 0x14, 0x00});
    out.write(0);
    WalTestWALs.writeInt(out, 0);
    WalTestWALs.writeLong(out, 2);
    out.writeBytes(new byte[] {'n', 'o'});
    FormatReader reader = FormatReader.over(out.toByteArray());
    SerializedValueVector decoded = decode(reader, 0, out.size());
    assertFalse(decoded.allValid());
    assertEquals(3, decoded.numValues());
    assertTrue(decoded.values().get(0).isNull());
    assertEquals("NULL", decoded.values().get(0).toString());
    assertEquals("hi", decoded.values().get(1).value());
    assertEquals("no", decoded.values().get(2).value());
  }

  @Test
  void nestedValueBodiesStayTypedOpaqueDescriptors() {
    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
    // LogicalType STRUCT(STRUCT physical, INTERNAL) with an empty StructTypeInfo field vector.
    out.writeBytes(new byte[] {54, 24, 0});
    WalTestWALs.writeLong(out, 0);
    WalTestWALs.writeLong(out, 1);
    out.write(0);
    // One childless STRUCT Value, including its repeated empty StructTypeInfo.
    out.writeBytes(new byte[] {54, 24, 0});
    WalTestWALs.writeLong(out, 0);
    out.write(0);
    WalTestWALs.writeInt(out, 0);
    FormatReader reader = FormatReader.over(out.toByteArray());
    SerializedValueVector vector = decode(reader, 500, out.size());
    assertFalse(vector.decoded());
    assertEquals(1, vector.numValues());
    assertTrue(vector.allValid());
    assertEquals(0, vector.values().size());
    // The exact value region starts after the complete logical type, including StructTypeInfo.
    assertEquals(511, vector.valueRegionStart());
    assertEquals(500 + out.size(), vector.valueRegionEnd());
  }

  @Test
  void opaqueVectorsReadAllValidityFlagsBeforeWalkingValues() {
    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
    out.writeBytes(new byte[] {42, 14, 0}); // INTERNAL_ID(INTERNAL_ID), typed opaque at W0
    WalTestWALs.writeLong(out, 2);
    out.write(0);
    out.write(1);
    for (int i = 0; i < 2; i++) {
      out.writeBytes(new byte[] {42, 14, 0});
      out.write(i == 1 ? 1 : 0);
      WalTestWALs.writeInt(out, 0);
      out.writeBytes(new byte[16]);
    }
    FormatReader reader = FormatReader.over(out.toByteArray());
    SerializedValueVector vector = decode(reader, 0, out.size());
    assertFalse(vector.decoded());
    assertEquals(2, vector.numValues());
    assertTrue(vector.nullFlags()[1]);
    assertEquals(0, reader.remaining());
  }

  @Test
  void nullFlagsAccessorCannotMutateThePublishedVector() {
    FormatReader reader = FormatReader.over(NATIVE_INT64_VECTOR);
    SerializedValueVector vector = decode(reader, 0, NATIVE_INT64_VECTOR.length);
    boolean[] flags = vector.nullFlags();
    flags[0] = true;
    assertTrue(vector.allValid());
    assertFalse(vector.nullFlags()[0]);
  }

  @Test
  void decimalExtraTypeInfoIsWalkedBeforeOpaqueCardinality() {
    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
    out.writeBytes(new byte[] {41, 2, 0});
    WalTestWALs.writeInt(out, 18);
    WalTestWALs.writeInt(out, 2);
    WalTestWALs.writeLong(out, 1);
    out.write(0);
    out.writeBytes(new byte[] {41, 2, 0});
    WalTestWALs.writeInt(out, 18);
    WalTestWALs.writeInt(out, 2);
    out.write(0);
    WalTestWALs.writeInt(out, 0);
    WalTestWALs.writeLong(out, 1234);
    FormatReader reader = FormatReader.over(out.toByteArray());
    SerializedValueVector vector = decode(reader, 0, out.size());
    assertFalse(vector.decoded());
    assertEquals(1, vector.numValues());
    assertEquals(0, reader.remaining());
  }

  @Test
  void aLaterLogicalTypeCodeIsRejected() {
    byte[] vector = new byte[] {61, 2, 0};
    FormatReader reader = FormatReader.over(vector);
    assertThrows(FormatException.class, () -> decode(reader, 0, vector.length));
  }

  @Test
  void aDeclaredValueCountBeyondTheCapIsMalformed() {
    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
    out.writeBytes(new byte[] {0x17, 0x02, 0x00});
    WalTestWALs.writeLong(out, 4096); // beyond MAX_DECODED_VALUES = 2048
    FormatReader reader = FormatReader.over(out.toByteArray());
    assertThrows(FormatException.class, () -> decode(reader, 0, out.size()));
  }

  @Test
  void mismatchedValuePhysicalTypeIsMalformed() {
    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
    out.writeBytes(new byte[] {0x17, 0x02, 0x00}); // INT64 vector
    WalTestWALs.writeLong(out, 1);
    out.write(0);
    out.writeBytes(new byte[] {0x32, 0x14, 0x00}); // value claims STRING
    out.write(0);
    WalTestWALs.writeLong(out, 0);
    WalTestWALs.writeLong(out, 0);
    FormatReader reader = FormatReader.over(out.toByteArray());
    assertThrows(FormatException.class, () -> decode(reader, 0, out.size()));
  }

  private static SerializedValueVector decode(FormatReader reader, long base, int payloadLength) {
    return WalPayloadDecoder.vectorAt(reader, base, base + payloadLength);
  }
}
