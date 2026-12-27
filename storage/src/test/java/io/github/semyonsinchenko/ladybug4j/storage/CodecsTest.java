package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.CompressionType;
import io.github.semyonsinchenko.ladybug4j.storage.model.PageRange;
import java.util.List;
import org.junit.jupiter.api.Test;

/** {@link Codecs} names every native compression code but opens only the supported set. */
class CodecsTest {

  @Test
  void namesEveryNativeCodeAndRendersUnknownCodesGenerically() {
    assertEquals("UNCOMPRESSED", Codecs.name(CompressionType.UNCOMPRESSED.nativeCode()));
    assertEquals(
        "INTEGER_BITPACKING", Codecs.name(CompressionType.INTEGER_BITPACKING.nativeCode()));
    assertEquals(
        "BOOLEAN_BITPACKING", Codecs.name(CompressionType.BOOLEAN_BITPACKING.nativeCode()));
    assertEquals("CONSTANT", Codecs.name(CompressionType.CONSTANT.nativeCode()));
    assertEquals("ALP", Codecs.name(4));
    assertEquals("COMPRESSION<5>", Codecs.name(5));
  }

  @Test
  void alpOpensOnlyForFloatingColumns() {
    FormatException failure =
        assertThrows(
            FormatException.class,
            () ->
                Codecs.open(
                    CompressionType.ALP.nativeCode(),
                    8,
                    true,
                    alp(18, 16, 1, 1, CompressionType.INTEGER_BITPACKING.nativeCode(), 2),
                    "loc"));
    assertEquals("loc: ALP segment in a column that is not FLOAT or DOUBLE", failure.getMessage());
    assertTrue(
        Codecs.openFloating(
                CompressionType.ALP.nativeCode(),
                8,
                alp(18, 16, 1, 1, CompressionType.INTEGER_BITPACKING.nativeCode(), 2),
                "loc")
            instanceof Codecs.Alp);
  }

  @Test
  void corruptAlpMetadataFailsNamingTheField() {
    int bitpacking = CompressionType.INTEGER_BITPACKING.nativeCode();
    assertAlpRejected(alp(19, 0, 0, 0, bitpacking, 1), 8, "ALP exponent 19 exceeds the maximum 18");
    assertAlpRejected(alp(11, 0, 0, 0, bitpacking, 1), 4, "ALP exponent 11 exceeds the maximum 10");
    assertAlpRejected(alp(4, 5, 0, 0, bitpacking, 1), 8, "ALP factor 5 exceeds the exponent 4");
    assertAlpRejected(
        alp(4, 2, 3, 2, bitpacking, 2),
        8,
        "ALP exception count 3 exceeds the exception capacity 2");
    assertAlpRejected(
        alp(4, 2, 0, 400, bitpacking, 1), 8, "ALP exception pages 2 exceed the segment's 1 pages");
    assertAlpRejected(
        alp(4, 2, 0, 0, CompressionType.ALP.nativeCode(), 1),
        8,
        "ALP child codec ALP is neither CONSTANT nor INTEGER_BITPACKING");
    assertAlpRejected(
        alp(4, 2, 0, 0, CompressionType.UNCOMPRESSED.nativeCode(), 1),
        4,
        "ALP child codec UNCOMPRESSED is neither CONSTANT nor INTEGER_BITPACKING");
  }

  @Test
  void floatingColumnsRejectBitPackedBodies() {
    for (CompressionType type :
        new CompressionType[] {
          CompressionType.INTEGER_BITPACKING, CompressionType.BOOLEAN_BITPACKING
        }) {
      FormatException failure =
          assertThrows(
              FormatException.class,
              () ->
                  Codecs.openFloating(
                      type.nativeCode(), 8, alp(0, 0, 0, 0, type.nativeCode(), 1), "loc"));
      assertEquals(
          "loc: "
              + type.name()
              + " is not a floating codec; native writes UNCOMPRESSED, CONSTANT or ALP",
          failure.getMessage());
    }
  }

  /** Native stores a floating minimum as a double; a FLOAT constant narrows it. */
  @Test
  void floatingConstantsTakeTheDoubleMinimum() {
    long onePointTwoFive = Double.doubleToRawLongBits(1.25);
    assertEquals(onePointTwoFive, Codecs.floatingConstant(new Int128(onePointTwoFive, 0), 8));
    assertEquals(
        Float.floatToRawIntBits(1.25f), Codecs.floatingConstant(new Int128(onePointTwoFive, 0), 4));
    long negativeZero = Double.doubleToRawLongBits(-0.0);
    assertEquals(0x80000000L, Codecs.floatingConstant(new Int128(negativeZero, 0), 4));
  }

  private static void assertAlpRejected(
      StorageMetadata.ColumnChunkMetadata metadata, int width, String reason) {
    FormatException failure =
        assertThrows(
            FormatException.class,
            () -> Codecs.openFloating(CompressionType.ALP.nativeCode(), width, metadata, "loc"));
    assertEquals("loc: " + reason, failure.getMessage());
  }

  /** ALP metadata over a child with statistics 0..1000 and a page range of {@code pages}. */
  private static StorageMetadata.ColumnChunkMetadata alp(
      int exponent, int factor, int count, int capacity, int childCode, int pages) {
    StorageMetadata.CompressionMetadata child =
        new StorageMetadata.CompressionMetadata(
            new Int128(0, 0), new Int128(1000, 0), childCode, null, List.of(), "child");
    return new StorageMetadata.ColumnChunkMetadata(
        new PageRange(0, pages),
        100,
        new StorageMetadata.CompressionMetadata(
            new Int128(0, 0),
            new Int128(0, 0),
            CompressionType.ALP.nativeCode(),
            new StorageMetadata.AlpMetadata(exponent, factor, count, capacity),
            List.of(child),
            "test"),
        "test");
  }

  /**
   * The diagnostics of every {@code uint8} code equal the hand-written pre-table rendering: the
   * native name for codes 0 to 4, {@code COMPRESSION<n>} otherwise, and one rejection text for
   * every code outside the decoded set 0 to 4, whose list names ALP.
   */
  @Test
  void everyByteCodeKeepsItsDiagnostics() {
    String[] names = {
      "UNCOMPRESSED", "INTEGER_BITPACKING", "BOOLEAN_BITPACKING", "CONSTANT", "ALP"
    };
    String supported =
        "UNCOMPRESSED(0), INTEGER_BITPACKING(1), BOOLEAN_BITPACKING(2), CONSTANT(3), ALP(4)";
    assertEquals(supported, Codecs.supportedCodes());
    StorageMetadata.ColumnChunkMetadata metadata =
        new StorageMetadata.ColumnChunkMetadata(
            PageRange.absent(),
            1,
            new StorageMetadata.CompressionMetadata(
                new Int128(0, 0), new Int128(0, 0), 0, null, List.of(), "test"),
            "test");
    for (int code = 0; code <= 255; code++) {
      String expectedName = code < names.length ? names[code] : "COMPRESSION<" + code + ">";
      assertEquals(expectedName, Codecs.name(code));
      assertEquals(code < names.length, Codecs.compressionType(code) != null, "code " + code);
      boolean decoded = code <= 4;
      assertEquals(decoded, Codecs.isSupported(code), "code " + code);
      if (decoded) {
        Codecs.requireKnown(code, "loc");
        continue;
      }
      String rejection =
          "loc: compression code " + code + " is outside the supported set of " + supported;
      int unsupported = code;
      assertEquals(
          rejection,
          assertThrows(FormatException.class, () -> Codecs.requireKnown(unsupported, "loc"))
              .getMessage());
      assertEquals(
          rejection,
          assertThrows(
                  FormatException.class, () -> Codecs.open(unsupported, 8, true, metadata, "loc"))
              .getMessage());
    }
    assertEquals("COMPRESSION<-1>", Codecs.name(-1));
  }
}
