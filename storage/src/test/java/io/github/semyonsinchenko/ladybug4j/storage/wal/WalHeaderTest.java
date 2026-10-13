package io.github.semyonsinchenko.ladybug4j.storage.wal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatReader;
import org.junit.jupiter.api.Test;

/** Golden and negative tests for the WAL header object codec. */
class WalHeaderTest {

  @Test
  void decodesTheGoldenHeader() {
    byte[] content = {
      0x01,
      0x0a,
      0x4c,
      0x5d,
      0x36,
      (byte) 0x94,
      (byte) 0xc6,
      (byte) 0x8d,
      (byte) 0xab,
      0x44,
      0x18,
      0x4e,
      (byte) 0xef,
      0x1b,
      0x79,
      (byte) 0xce,
      0x01
    };
    WalHeader header = WalHeader.decode(FormatReader.over(content));
    assertTrue(header.checksumsEnabled());
    // The stored int128 renders through the pinned sign-bit-flipped form; the raw bytes are
    // 010a4c5d3694c68dab44184eef1b79ce.
    assertEquals("4e791bef-4e18-44ab-8dc6-94365d4c0a01", header.databaseIdString());
  }

  @Test
  void decodesChecksumsDisabled() {
    byte[] content = new byte[17];
    System.arraycopy(WalTestWALs.testDatabaseId(), 0, content, 0, 16);
    content[16] = 0;
    WalHeader header = WalHeader.decode(FormatReader.over(content));
    assertFalse(header.checksumsEnabled());
  }

  @Test
  void anInvalidFlagByteIsRejected() {
    byte[] content = new byte[17];
    content[16] = 2;
    assertThrows(FormatException.class, () -> WalHeader.decode(FormatReader.over(content)));
    content[16] = (byte) 0xFF;
    assertThrows(FormatException.class, () -> WalHeader.decode(FormatReader.over(content)));
  }

  @Test
  void everyTruncatedHeaderByteFails() {
    byte[] content = new byte[17];
    System.arraycopy(WalTestWALs.testDatabaseId(), 0, content, 0, 16);
    content[16] = 1;
    for (int size = 0; size < content.length; size++) {
      byte[] truncated = new byte[size];
      System.arraycopy(content, 0, truncated, 0, size);
      final byte[] region = truncated;
      assertThrows(
          FormatException.class,
          () -> WalHeader.decode(FormatReader.over(region)),
          "size " + size + " decoded");
    }
  }

  @Test
  void widthsArePinned() {
    assertEquals(17, WalHeader.NATIVE_CONTENT_BYTES);
    assertEquals(8, WalHeader.CHECKSUM_WORD_BYTES);
    assertEquals(25, WalHeader.width(true));
    assertEquals(17, WalHeader.width(false));
  }
}
