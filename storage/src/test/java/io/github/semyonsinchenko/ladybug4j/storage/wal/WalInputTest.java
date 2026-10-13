package io.github.semyonsinchenko.ladybug4j.storage.wal;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Focused tests for the read-only long-offset WAL input and its checked range arithmetic. */
class WalInputTest {

  @TempDir Path tempDir;

  @Test
  void readsBoundedRangesAtLongOffsets() throws Exception {
    byte[] data = new byte[100];
    for (int i = 0; i < data.length; i++) {
      data[i] = (byte) i;
    }
    Path file = tempDir.resolve("a.wal");
    Files.write(file, data);
    try (WalInput input = WalInput.open(file)) {
      assertEquals(100, input.sizeBytes());
      byte[] head = input.read(0, 8);
      for (int i = 0; i < 8; i++) {
        assertEquals(i, head[i]);
      }
      byte[] tail = input.read(92, 8);
      for (int i = 0; i < 8; i++) {
        assertEquals((byte) (92 + i), tail[i]);
      }
      byte[] window = new byte[4];
      input.read(50, window, 0, 4);
      assertArrayEquals(new byte[] {50, 51, 52, 53}, window);
    }
  }

  @Test
  void emptyFilesOpenWithZeroSize() throws Exception {
    Path file = tempDir.resolve("empty.wal");
    Files.write(file, new byte[0]);
    try (WalInput input = WalInput.open(file)) {
      assertEquals(0, input.sizeBytes());
    }
  }

  @Test
  void readsBeyondTheSnapshotFail() throws Exception {
    Path file = tempDir.resolve("b.wal");
    Files.write(file, new byte[16]);
    try (WalInput input = WalInput.open(file)) {
      assertThrows(FormatException.class, () -> input.read(0, 17));
      assertThrows(FormatException.class, () -> input.read(16, 1));
      assertThrows(FormatException.class, () -> input.read(-1, 1));
      // The file range is rejected before attempting the fresh-array allocation.
      assertThrows(FormatException.class, () -> input.read(1, Integer.MAX_VALUE));
      assertThrows(IllegalArgumentException.class, () -> input.read(0, -1));
      // Reads exactly at the snapshot boundary stay legal.
      input.read(16, 0);
    }
  }

  @Test
  void destinationBoundsAreCheckedBeforeAnyAccess() throws Exception {
    Path file = tempDir.resolve("c.wal");
    Files.write(file, new byte[32]);
    try (WalInput input = WalInput.open(file)) {
      byte[] small = new byte[4];
      assertThrows(IllegalArgumentException.class, () -> input.read(0, small, 1, 4));
      assertThrows(IllegalArgumentException.class, () -> input.read(0, small, 0, 5));
      assertThrows(IllegalArgumentException.class, () -> input.read(0, small, -1, 2));
    }
  }

  @Test
  void unalignedFieldReadsWork() throws Exception {
    byte[] data = new byte[17];
    data[16] = 0x42;
    Path file = tempDir.resolve("d.wal");
    Files.write(file, data);
    try (WalInput input = WalInput.open(file)) {
      assertEquals(0x42, input.read(16, 1)[0] & 0xFF);
    }
  }

  @Test
  void readsAfterCloseFail() throws Exception {
    Path file = tempDir.resolve("e.wal");
    Files.write(file, new byte[8]);
    WalInput input = WalInput.open(file);
    input.close();
    input.close(); // idempotent
    assertThrows(FormatException.class, () -> input.read(0, 1));
    assertTrue(true);
  }

  @Test
  void missingFilesFailWithTheStableDiagnostic() {
    assertThrows(FormatException.class, () -> WalInput.open(tempDir.resolve("no-such-thing.wal")));
  }
}
