package io.github.semyonsinchenko.ladybug4j.common.compat.ser;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Compares every version-49 primitive codec against the golden fixture bytes under {@code
 * fixtures/native-v49/primitives}: the decoded value must equal the recorded expectation and the
 * re-encoded bytes must be byte-identical to the fixture.
 */
class FormatPrimitiveFixturesTest {

  private static final String DIR = "primitives/";

  private static byte[] fixture(String kind, String name) {
    return Fixtures.bytes(DIR + kind + "/" + name + ".bin");
  }

  private interface Decode {
    void read(FormatReader reader);
  }

  private static void roundTrip(
      String kind, String name, FormatWriter expectedBytes, Decode decode) {
    byte[] golden = fixture(kind, name);
    assertArrayEquals(expectedBytes.toBytes(), golden, kind + "/" + name + " encoding");
    FormatReader reader = FormatReader.over(golden);
    decode.read(reader);
    assertEquals(0, reader.remaining(), kind + "/" + name + " consumes the whole fixture");
  }

  @Test
  void integersRoundTripEveryBoundaryCase() {
    roundTrip("u8", "zero", new FormatWriter().writeU8(0), r -> assertEquals(0, r.readU8()));
    roundTrip("u8", "one", new FormatWriter().writeU8(1), r -> assertEquals(1, r.readU8()));
    roundTrip("u8", "high7", new FormatWriter().writeU8(0x7F), r -> assertEquals(0x7F, r.readU8()));
    roundTrip("u8", "high8", new FormatWriter().writeU8(0x80), r -> assertEquals(0x80, r.readU8()));
    roundTrip("u8", "max", new FormatWriter().writeU8(0xFF), r -> assertEquals(0xFF, r.readU8()));

    roundTrip("i8", "min", new FormatWriter().writeU8(0x80), r -> assertEquals(-128, r.readI8()));
    roundTrip("i8", "minus1", new FormatWriter().writeU8(0xFF), r -> assertEquals(-1, r.readI8()));
    roundTrip("i8", "zero", new FormatWriter().writeU8(0), r -> assertEquals(0, r.readI8()));
    roundTrip("i8", "one", new FormatWriter().writeU8(1), r -> assertEquals(1, r.readI8()));
    roundTrip("i8", "max", new FormatWriter().writeU8(0x7F), r -> assertEquals(127, r.readI8()));

    roundTrip("i16", "min", w16(Short.MIN_VALUE), r -> assertEquals(Short.MIN_VALUE, r.readI16()));
    roundTrip("i16", "minus1", w16(-1), r -> assertEquals(-1, r.readI16()));
    roundTrip("i16", "zero", w16(0), r -> assertEquals(0, r.readI16()));
    roundTrip("i16", "one", w16(1), r -> assertEquals(1, r.readI16()));
    roundTrip("i16", "max", w16(Short.MAX_VALUE), r -> assertEquals(Short.MAX_VALUE, r.readI16()));

    roundTrip("u16", "zero", w16(0), r -> assertEquals(0, r.readU16()));
    roundTrip("u16", "one", w16(1), r -> assertEquals(1, r.readU16()));
    roundTrip("u16", "max15", w16(0x7FFF), r -> assertEquals(0x7FFF, r.readU16()));
    roundTrip("u16", "high16", w16(0x8000), r -> assertEquals(0x8000, r.readU16()));
    roundTrip("u16", "max", w16(0xFFFF), r -> assertEquals(0xFFFF, r.readU16()));

    roundTrip(
        "i32", "min", w32(Integer.MIN_VALUE), r -> assertEquals(Integer.MIN_VALUE, r.readI32()));
    roundTrip("i32", "minus1", w32(-1), r -> assertEquals(-1, r.readI32()));
    roundTrip("i32", "zero", w32(0), r -> assertEquals(0, r.readI32()));
    roundTrip("i32", "one", w32(1), r -> assertEquals(1, r.readI32()));
    roundTrip(
        "i32", "max", w32(Integer.MAX_VALUE), r -> assertEquals(Integer.MAX_VALUE, r.readI32()));

    roundTrip("u32", "zero", w32(0), r -> assertEquals(0L, r.readU32()));
    roundTrip("u32", "one", w32(1), r -> assertEquals(1L, r.readU32()));
    roundTrip("u32", "max31", w32(0x7FFFFFFF), r -> assertEquals(0x7FFFFFFFL, r.readU32()));
    roundTrip("u32", "high32", w32(0x80000000), r -> assertEquals(0x80000000L, r.readU32()));
    roundTrip(
        "u32", "invalid-page-idx", w32(0xFFFFFFFF), r -> assertEquals(0xFFFFFFFFL, r.readU32()));

    roundTrip("i64", "min", w64(Long.MIN_VALUE), r -> assertEquals(Long.MIN_VALUE, r.readI64()));
    roundTrip("i64", "minus1", w64(-1), r -> assertEquals(-1, r.readI64()));
    roundTrip("i64", "zero", w64(0), r -> assertEquals(0, r.readI64()));
    roundTrip("i64", "one", w64(1), r -> assertEquals(1, r.readI64()));
    roundTrip("i64", "max", w64(Long.MAX_VALUE), r -> assertEquals(Long.MAX_VALUE, r.readI64()));

    roundTrip("u64", "zero", w64(0), r -> assertEquals(0, r.readU64()));
    roundTrip("u64", "one", w64(1), r -> assertEquals(1, r.readU64()));
    roundTrip("u64", "max63", w64(Long.MAX_VALUE), r -> assertEquals(Long.MAX_VALUE, r.readU64()));
    roundTrip("u64", "high64", w64(Long.MIN_VALUE), r -> assertEquals(Long.MIN_VALUE, r.readU64()));
    roundTrip("u64", "invalid-oid", w64(-1), r -> assertEquals(-1, r.readU64()));
  }

  private static FormatWriter w16(int value) {
    return new FormatWriter().writeI16(value);
  }

  private static FormatWriter w32(int value) {
    return new FormatWriter().writeI32(value);
  }

  private static FormatWriter w64(long value) {
    return new FormatWriter().writeI64(value);
  }

  @Test
  void boolsRoundTrip() {
    roundTrip(
        "bool",
        "false",
        new FormatWriter().writeBool(false),
        r -> assertEquals(false, r.readBool()));
    roundTrip(
        "bool", "true", new FormatWriter().writeBool(true), r -> assertEquals(true, r.readBool()));
  }

  @Test
  void floatBitsRoundTripWithoutConversion() {
    roundTrip(
        "f32",
        "plus-zero",
        new FormatWriter().writeF32Bits(0.0f),
        r -> assertEquals(0x0, Float.floatToRawIntBits(r.readF32Bits())));
    roundTrip(
        "f32",
        "minus-zero",
        new FormatWriter().writeF32Bits(-0.0f),
        r -> assertEquals(0x80000000, Float.floatToRawIntBits(r.readF32Bits())));
    roundTrip(
        "f32",
        "one-and-half",
        new FormatWriter().writeF32Bits(1.5f),
        r -> assertEquals(1.5f, r.readF32Bits()));
    roundTrip(
        "f32",
        "minus-two-seventyfive",
        new FormatWriter().writeF32Bits(-2.75f),
        r -> assertEquals(-2.75f, r.readF32Bits()));
    roundTrip(
        "f32",
        "min-normal",
        new FormatWriter().writeF32Bits(Float.MIN_NORMAL),
        r -> assertEquals(Float.MIN_NORMAL, r.readF32Bits()));
    roundTrip(
        "f32",
        "max",
        new FormatWriter().writeF32Bits(Float.MAX_VALUE),
        r -> assertEquals(Float.MAX_VALUE, r.readF32Bits()));
    roundTrip(
        "f32",
        "nan",
        new FormatWriter().writeF32Bits(Float.NaN),
        r -> assertEquals(0x7FC00000, Float.floatToRawIntBits(r.readF32Bits())));
    roundTrip(
        "f32",
        "plus-inf",
        new FormatWriter().writeF32Bits(Float.POSITIVE_INFINITY),
        r -> assertEquals(Float.POSITIVE_INFINITY, r.readF32Bits()));

    roundTrip(
        "f64",
        "plus-zero",
        new FormatWriter().writeF64Bits(0.0d),
        r -> assertEquals(0x0L, Double.doubleToRawLongBits(r.readF64Bits())));
    roundTrip(
        "f64",
        "minus-zero",
        new FormatWriter().writeF64Bits(-0.0d),
        r -> assertEquals(0x8000000000000000L, Double.doubleToRawLongBits(r.readF64Bits())));
    roundTrip(
        "f64",
        "one-and-half",
        new FormatWriter().writeF64Bits(1.5d),
        r -> assertEquals(1.5d, r.readF64Bits()));
    roundTrip(
        "f64",
        "minus-two-seventyfive",
        new FormatWriter().writeF64Bits(-2.75d),
        r -> assertEquals(-2.75d, r.readF64Bits()));
    roundTrip(
        "f64",
        "min-normal",
        new FormatWriter().writeF64Bits(Double.MIN_NORMAL),
        r -> assertEquals(Double.MIN_NORMAL, r.readF64Bits()));
    roundTrip(
        "f64",
        "max",
        new FormatWriter().writeF64Bits(Double.MAX_VALUE),
        r -> assertEquals(Double.MAX_VALUE, r.readF64Bits()));
    roundTrip(
        "f64",
        "nan",
        new FormatWriter().writeF64Bits(Double.NaN),
        r -> assertEquals(0x7FF8000000000000L, Double.doubleToRawLongBits(r.readF64Bits())));
    roundTrip(
        "f64",
        "plus-inf",
        new FormatWriter().writeF64Bits(Double.POSITIVE_INFINITY),
        r -> assertEquals(Double.POSITIVE_INFINITY, r.readF64Bits()));
  }

  @Test
  void int128AndUuidFixturesRoundTrip() {
    roundTrip(
        "int128",
        "zero",
        new FormatWriter().writeInt128(new Int128(0, 0)),
        r -> assertEquals(new Int128(0, 0), r.readInt128()));
    roundTrip(
        "int128",
        "one",
        new FormatWriter().writeInt128(new Int128(1, 0)),
        r -> assertEquals(new Int128(1, 0), r.readInt128()));
    roundTrip(
        "int128",
        "low-max",
        new FormatWriter().writeInt128(new Int128(-1, 0)),
        r -> assertEquals(new Int128(-1, 0), r.readInt128()));
    roundTrip(
        "int128",
        "high-minus1",
        new FormatWriter().writeInt128(new Int128(0, -1)),
        r -> assertEquals(new Int128(0, -1), r.readInt128()));
    roundTrip(
        "int128",
        "low-high-bit",
        new FormatWriter().writeInt128(new Int128(Long.MIN_VALUE, Long.MIN_VALUE)),
        r -> assertEquals(new Int128(Long.MIN_VALUE, Long.MIN_VALUE), r.readInt128()));
    Int128 dbId = new Int128(0x9ef951a03e15939fL, 0x1161d910b29b4756L);
    roundTrip(
        "int128",
        "database-id",
        new FormatWriter().writeInt128(dbId),
        r -> assertEquals(dbId, r.readInt128()));

    roundTrip(
        "uuid",
        "database-id",
        new FormatWriter().writeInt128(dbId),
        r -> assertEquals("9161d910-b29b-4756-9ef9-51a03e15939f", r.readUuid().toStandardString()));
    roundTrip(
        "uuid",
        "zero",
        new FormatWriter().writeInt128(new Int128(0, 0)),
        r -> assertEquals("80000000-0000-0000-0000-000000000000", r.readUuid().toStandardString()));
  }

  @Test
  void stringFixturesRoundTrip() {
    roundTrip(
        "string",
        "empty",
        new FormatWriter().writeString(""),
        r -> assertEquals("", r.readString(1024)));
    roundTrip(
        "string",
        "ascii",
        new FormatWriter().writeString("Ladybug"),
        r -> assertEquals("Ladybug", r.readString(1024)));
    roundTrip(
        "string",
        "utf8-two-byte",
        new FormatWriter().writeString("héllo wörld"),
        r -> assertEquals("héllo wörld", r.readString(1024)));
    roundTrip(
        "string",
        "utf8-three-byte",
        new FormatWriter().writeString("日本語"),
        r -> assertEquals("日本語", r.readString(1024)));
    roundTrip(
        "string",
        "utf8-four-byte",
        new FormatWriter().writeString("\uD83D\uDC0D db"),
        r -> assertEquals("\uD83D\uDC0D db", r.readString(1024)));
    String longAscii = "abc123".repeat(50);
    roundTrip(
        "string",
        "long-ascii",
        new FormatWriter().writeString(longAscii),
        r -> assertEquals(longAscii, r.readString(4096)));
  }

  @Test
  void vectorFixturesRoundTrip() {
    roundTrip(
        "vector",
        "u32-empty",
        new FormatWriter().writeVectorCount(0),
        r -> {
          assertEquals(0, r.readVectorCount(1024, Integer.BYTES));
        });
    roundTrip(
        "vector",
        "u32-three",
        new FormatWriter().writeVectorCount(3).writeI32(1).writeI32(0xFFFFFFFF).writeI32(17),
        r -> {
          long count = r.readVectorCount(1024, Integer.BYTES);
          List<Long> values = new ArrayList<>();
          for (long i = 0; i < count; i++) {
            values.add(r.readU32());
          }
          assertArrayEquals(new Long[] {1L, 0xFFFFFFFFL, 17L}, values.toArray());
        });
    roundTrip(
        "vector",
        "i64-two",
        new FormatWriter().writeVectorCount(2).writeI64(-(1L << 62)).writeI64(1L << 62),
        r -> {
          assertEquals(2, r.readVectorCount(1024, Long.BYTES));
          assertEquals(-(1L << 62), r.readI64());
          assertEquals(1L << 62, r.readI64());
        });
    roundTrip(
        "vector",
        "string-two",
        new FormatWriter().writeVectorCount(2).writeString("alpha").writeString(""),
        r -> {
          assertEquals(2, r.readVectorCount(1024, Long.BYTES));
          assertEquals("alpha", r.readString(1024));
          assertEquals("", r.readString(1024));
        });
  }

  @Test
  void optionalFixturesRoundTrip() {
    roundTrip(
        "optional",
        "absent",
        new FormatWriter().writeOptionalPresent(false),
        r -> assertEquals(false, r.readOptionalPresent()));
    roundTrip(
        "optional",
        "present-i64",
        new FormatWriter().writeOptionalPresent(true).writeI64(-42),
        r -> {
          assertEquals(true, r.readOptionalPresent());
          assertEquals(-42, r.readI64());
        });
    roundTrip(
        "optional",
        "present-string",
        new FormatWriter().writeOptionalPresent(true).writeString("present"),
        r -> {
          assertEquals(true, r.readOptionalPresent());
          assertEquals("present", r.readString(1024));
        });
  }

  @Test
  void enumTagFixturesRoundTrip() {
    roundTrip(
        "enum",
        "logical-typeid-int64",
        new FormatWriter().writeU8(23),
        r -> assertEquals(23, r.readEnumU8("LogicalTypeID", 23, 50)));
    roundTrip(
        "enum",
        "logical-typeid-string",
        new FormatWriter().writeU8(50),
        r -> assertEquals(50, r.readEnumU8("LogicalTypeID", 23, 50)));
    roundTrip(
        "enum",
        "physical-typeid-string",
        new FormatWriter().writeU8(20),
        r -> assertEquals(20, r.readEnumU8("PhysicalTypeID", 20, 2)));
  }

  @Test
  void polymorphicTagFixturesRoundTrip() {
    // LogicalType{STRING}: typeID 50, physicalType 20, category INTERNAL, no extra type info.
    roundTrip(
        "polymorphic-tag",
        "logical-type-string",
        new FormatWriter().writeU8(50).writeU8(20).writeU8(0),
        r -> {
          assertEquals(50, r.readEnumU8("LogicalTypeID", 23, 50));
          assertEquals(20, r.readEnumU8("PhysicalTypeID", 20, 2));
          assertEquals(0, r.readEnumU8("TypeCategory", 0, 1));
        });
    roundTrip(
        "polymorphic-tag",
        "logical-type-int64",
        new FormatWriter().writeU8(23).writeU8(2).writeU8(0),
        r -> {
          assertEquals(23, r.readEnumU8("LogicalTypeID", 23, 50));
          assertEquals(2, r.readEnumU8("PhysicalTypeID", 20, 2));
          assertEquals(0, r.readEnumU8("TypeCategory", 0, 1));
        });
  }

  @Test
  void negativeFixturesFailDeterministically() {
    assertThrows(
        FormatException.class,
        () -> FormatReader.over(fixture("negative", "string-length-huge")).readString(1 << 20));
    assertThrows(
        FormatException.class,
        () ->
            FormatReader.over(fixture("negative", "string-length-truncated")).readString(1 << 20));
    assertThrows(
        FormatException.class,
        () -> FormatReader.over(fixture("negative", "string-bad-utf8")).readString(1 << 20));
    assertThrows(
        FormatException.class,
        () -> FormatReader.over(fixture("negative", "bool-invalid")).readBool());
    assertThrows(
        FormatException.class,
        () ->
            FormatReader.over(fixture("negative", "vector-count-huge"))
                .readVectorCount(1024, Long.BYTES));
    assertThrows(
        FormatException.class,
        () ->
            FormatReader.over(fixture("negative", "vector-count-truncated"))
                .readVectorCount(1024, Long.BYTES));
    assertThrows(
        FormatException.class,
        () ->
            FormatReader.over(fixture("negative", "enum-unknown-tag"))
                .readEnumU8("LogicalTypeID", 23, 50));
    assertThrows(
        FormatException.class,
        () -> {
          FormatReader reader =
              FormatReader.over(fixture("negative", "polymorphic-unknown-physical-tag"));
          reader.readEnumU8("LogicalTypeID", 23, 50);
          reader.readEnumU8("PhysicalTypeID", 20, 2);
        });
    assertThrows(
        FormatException.class,
        () ->
            FormatReader.over(fixture("negative", "optional-invalid-flag")).readOptionalPresent());
  }
}
