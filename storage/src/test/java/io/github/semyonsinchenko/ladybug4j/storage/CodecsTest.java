package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128;
import java.util.List;
import org.junit.jupiter.api.Test;

/** {@link Codecs} names every native compression code but opens only the supported set. */
class CodecsTest {

  @Test
  void namesEveryNativeCodeAndRendersUnknownCodesGenerically() {
    assertEquals("UNCOMPRESSED", Codecs.name(Codecs.UNCOMPRESSED));
    assertEquals("INTEGER_BITPACKING", Codecs.name(Codecs.INTEGER_BITPACKING));
    assertEquals("BOOLEAN_BITPACKING", Codecs.name(Codecs.BOOLEAN_BITPACKING));
    assertEquals("CONSTANT", Codecs.name(Codecs.CONSTANT));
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
                new Int128(0, 0), new Int128(0, 0), Codecs.ALP, null, List.of(), "test"),
            "test");
    FormatException failure =
        assertThrows(
            FormatException.class, () -> Codecs.open(Codecs.ALP, 8, true, metadata, "test"));
    assertTrue(failure.getMessage().contains(Codecs.supportedCodes()), failure.getMessage());
  }
}
