package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatReader;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.UnsupportedFormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.storage.model.PageRange;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Compares the version-49 header codec with every golden header fixture and pins the exact field
 * values recorded in {@code format-ledger.json}.
 */
class DatabaseHeaderFormatTest {

  private static DatabaseHeader decode(byte[] pageZero) {
    return DatabaseHeader.decode(FormatReader.over(pageZero));
  }

  @Test
  void validFixtureDecodesToTheLedgerRecordedValues() {
    DatabaseHeader header = decode(Fixtures.bytes("header/valid-page-zero.bin"));
    assertEquals(49, header.storageVersion());
    assertEquals(2, header.headerFormatVersion());
    assertEquals(new PageRange(17, 1), header.catalogPageRange());
    assertEquals(new PageRange(18, 2), header.metadataPageRange());
    assertEquals(20, header.dataFileNumPages());
    assertEquals("9161d910-b29b-4756-9ef9-51a03e15939f", header.databaseIdString());
    assertEquals(DatabaseHeader.NATIVE_BYTE_WIDTH, 49);
  }

  @Test
  void multiTableFixtureDecodesItsOwnRecordedValues() {
    byte[] pageZero = Fixtures.bytes("databases/fixture-db-multi");
    DatabaseHeader header = decode(java.util.Arrays.copyOf(pageZero, NativeFormat.PAGE_SIZE));
    assertEquals(new PageRange(41, 1), header.catalogPageRange());
    assertEquals(new PageRange(42, 2), header.metadataPageRange());
    assertEquals(44, header.dataFileNumPages());
  }

  @Test
  void corruptMagicFailsBeforeAnyFieldDecode() {
    FormatException failure =
        assertThrows(
            FormatException.class, () -> decode(Fixtures.bytes("header/corrupt-magic.bin")));
    assertTrue(failure.getMessage().contains("LBUG"));
  }

  @ParameterizedTest
  @ValueSource(ints = {47, 48, 50})
  void otherStorageVersionsAreUnsupportedNotMalformed(int version) {
    UnsupportedFormatException failure =
        assertThrows(
            UnsupportedFormatException.class,
            () -> decode(Fixtures.bytes("header/storage-version-" + version + ".bin")));
    assertEquals(
        "storage version " + version + "; this reader supports version 49 only",
        failure.getMessage());
  }

  @Test
  void otherHeaderFormatVersionsAreUnsupported() {
    UnsupportedFormatException failure =
        assertThrows(
            UnsupportedFormatException.class,
            () -> decode(Fixtures.bytes("header/header-format-version-1.bin")));
    assertTrue(failure.getMessage().contains("header format version 1"));
  }

  @Test
  void everyTruncationPrefixFailsDeterministically() {
    byte[] valid = Fixtures.bytes("header/valid-page-zero.bin");
    for (int prefix = 0; prefix < DatabaseHeader.NATIVE_BYTE_WIDTH; prefix++) {
      byte[] truncated = java.util.Arrays.copyOf(valid, prefix);
      assertThrows(
          FormatException.class,
          () -> decode(truncated),
          "truncation to " + prefix + " bytes must fail");
    }
    // The confirmed 49 bytes decode; no trailing page bytes are required.
    decode(java.util.Arrays.copyOf(valid, DatabaseHeader.NATIVE_BYTE_WIDTH));
  }

  @Test
  void committedTruncationFixturesFail() {
    for (String name :
        new String[] {
          "truncated-to-0",
          "truncated-to-3",
          "truncated-to-4",
          "truncated-to-11",
          "truncated-to-12",
          "truncated-to-27",
          "truncated-to-28",
          "truncated-to-43",
          "truncated-to-44",
          "truncated-to-45",
          "truncated-to-48"
        }) {
      assertThrows(
          FormatException.class,
          () -> decode(Fixtures.bytes("header/" + name + ".bin")),
          name + " must fail deterministically");
    }
  }

  @Test
  void impossibleRangesFailDuringDecode() {
    // A catalog range that overflows the page index width fails in PageRange construction.
    byte[] valid = Fixtures.bytes("header/valid-page-zero.bin");
    byte[] broken = java.util.Arrays.copyOf(valid, valid.length);
    broken[12] = (byte) 0xF0;
    broken[13] = broken[14] = broken[15] = (byte) 0xFF;
    FormatException failure = assertThrows(FormatException.class, () -> decode(broken));
    assertTrue(failure.getMessage().contains("page"));
  }
}
