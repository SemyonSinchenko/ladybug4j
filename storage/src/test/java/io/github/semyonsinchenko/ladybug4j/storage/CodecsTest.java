package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.CompressionType;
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
  void alpIsNamedButStillRejectedBeforeAnyPageIsRead() {
    StorageMetadata.ColumnChunkMetadata metadata =
        new StorageMetadata.ColumnChunkMetadata(
            PageRange.absent(),
            1,
            new StorageMetadata.CompressionMetadata(
                new Int128(0, 0),
                new Int128(0, 0),
                CompressionType.ALP.nativeCode(),
                null,
                List.of(),
                "test"),
            "test");
    FormatException failure =
        assertThrows(
            FormatException.class,
            () -> Codecs.open(CompressionType.ALP.nativeCode(), 8, true, metadata, "test"));
    assertTrue(failure.getMessage().contains(Codecs.supportedCodes()), failure.getMessage());
  }

  /**
   * The diagnostics of every {@code uint8} code equal the hand-written pre-table rendering: the
   * native name for codes 0 to 4, {@code COMPRESSION<n>} otherwise, and one rejection text for
   * every code outside the decoded set 0 to 3.
   */
  @Test
  void everyByteCodeKeepsItsDiagnostics() {
    String[] names = {
      "UNCOMPRESSED", "INTEGER_BITPACKING", "BOOLEAN_BITPACKING", "CONSTANT", "ALP"
    };
    String supported = "UNCOMPRESSED(0), INTEGER_BITPACKING(1), BOOLEAN_BITPACKING(2), CONSTANT(3)";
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
      boolean decoded = code <= 3;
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
