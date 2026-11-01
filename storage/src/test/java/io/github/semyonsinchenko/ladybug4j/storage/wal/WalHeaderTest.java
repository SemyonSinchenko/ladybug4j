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
    // Header content of enabled/insert-single-tx.wal (native-v49).
    byte[] content = {
      (byte) 0x9f,
      (byte) 0x93,
      0x15,
      0x3e,
      (byte) 0xa0,
      0x51,
      (byte) 0xf9,
      (byte) 0x9e,
      0x56,
      0x47,
      (byte) 0x9b,
      (byte) 0xb2,
      0x10,
      (byte) 0xd9,
      0x61,
      0x11,
      0x01
    };
    WalHeader header = WalHeader.decode(FormatReader.over(content));
    assertTrue(header.checksumsEnabled());
    // The stored int128 renders through the pinned sign-bit-flipped form; the raw bytes are
    // 9f93153ea051f99e56479bb210d96111.
    assertEquals("9161d910-b29b-4756-9ef9-51a03e15939f", header.databaseIdString());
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
