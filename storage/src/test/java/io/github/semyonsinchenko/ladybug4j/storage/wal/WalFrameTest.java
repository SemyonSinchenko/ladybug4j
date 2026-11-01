package io.github.semyonsinchenko.ladybug4j.storage.wal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Bounded frame-cursor tests: every truncation prefix, impossible lengths, unknown types, checksum
 * mismatches, and trailing invalid bytes stop at the first untrusted boundary.
 */
class WalFrameTest {

  @TempDir Path tempDir;

  private WalFrame.Cursor cursorFor(byte[] wal, WalHeader header) throws IOException {
    Path file = tempDir.resolve("wal-" + System.nanoTime() + ".wal");
    Files.write(file, wal);
    WalInput input = WalInput.open(file);
    return WalFrame.Cursor.afterHeader(input, header);
  }

  @Test
  void scansValidFramesWithChecksums() throws IOException {
    byte[] wal =
        WalTestWALs.enabled(WalTestWALs.testDatabaseId())
            .emptyRecord(WalRecordType.BEGIN_TRANSACTION_RECORD.code())
            .insertPersonStringInt64("Eve", 29)
            .emptyRecord(WalRecordType.COMMIT_RECORD.code())
            .bytes();
    WalHeader header =
        WalHeader.decode(
            io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatReader.over(
                java.util.Arrays.copyOf(wal, WalHeader.NATIVE_CONTENT_BYTES)));
    WalFrame.Cursor cursor = cursorFor(wal, header);
    WalFrame begin = cursor.next();
    assertNotNull(begin);
    assertEquals(WalRecordType.BEGIN_TRANSACTION_RECORD.code(), begin.typeCode());
    // The v0.22.1 BEGIN frame: type byte plus the empty-name trailer, as in every native fixture.
    assertEquals(25, begin.startOffset());
    assertEquals(50, begin.endOffset());
    assertEquals(33, begin.payloadStart());
    assertEquals(42, begin.payloadEnd());
    assertTrue(begin.checksummed());
    assertTrue(begin.checksumValid());

    WalFrame insert = cursor.next();
    assertNotNull(insert);
    assertEquals(WalRecordType.TABLE_INSERTION_RECORD.code(), insert.typeCode());

    WalFrame commit = cursor.next();
    assertNotNull(commit);
    assertEquals(wal.length, commit.endOffset());

    assertNull(cursor.next());
    assertTrue(cursor.stop().isEmpty());
  }

  @Test
  void scansValidFramesWithoutChecksums() throws IOException {
    byte[] wal =
        WalTestWALs.disabled(WalTestWALs.testDatabaseId())
            .emptyRecord(WalRecordType.BEGIN_TRANSACTION_RECORD.code())
            .emptyRecord(WalRecordType.COMMIT_RECORD.code())
            .bytes();
    // Checksums disabled: header is 17 bytes and frames carry no checksum word.
    WalHeader header =
        WalHeader.decode(
            io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatReader.over(
                java.util.Arrays.copyOf(wal, WalHeader.NATIVE_CONTENT_BYTES)));
    assertFalse(header.checksumsEnabled());
    WalFrame.Cursor cursor = cursorFor(wal, header);
    WalFrame begin = cursor.next();
    assertEquals(17, begin.startOffset());
    assertEquals(34, begin.endOffset());
    WalFrame commit = cursor.next();
    assertEquals(34, commit.startOffset());
    assertEquals(51, commit.endOffset());
    assertNull(cursor.next());
  }

  @Test
  void everyTruncationInsideTheFirstFrameStops() throws IOException {
    byte[] wal =
        WalTestWALs.enabled(WalTestWALs.testDatabaseId())
            .emptyRecord(WalRecordType.COMMIT_RECORD.code())
            .bytes();
    for (int size = 26; size < wal.length; size++) {
      byte[] truncated = java.util.Arrays.copyOf(wal, size);
      WalFrame.Cursor cursor = cursorFor(truncated, headerOf(wal));
      assertNull(cursor.next(), "size " + size + " produced a frame");
      final int at = size;
      var stop = cursor.stop().orElseThrow(() -> new AssertionError("clean stop at " + at));
      assertEquals(25, stop.offset(), "size " + size);
      assertEquals(size - 25, stop.availableExtent(), "size " + size);
    }
  }

  @Test
  void truncationInsideTheChecksumWordIsClassified() throws IOException {
    byte[] wal =
        WalTestWALs.enabled(WalTestWALs.testDatabaseId())
            .emptyRecord(WalRecordType.COMMIT_RECORD.code())
            .bytes();
    // Commit frame occupies [25, 50); cut into its checksum word at 46.
    byte[] truncated = java.util.Arrays.copyOf(wal, 46);
    WalFrame.Cursor cursor = cursorFor(truncated, headerOf(wal));
    assertNull(cursor.next());
    assertEquals(WalFrame.Cursor.StopKind.TRUNCATED_CHECKSUM, cursor.stop().orElseThrow().kind());
    assertEquals(25, cursor.stop().orElseThrow().offset());
    assertEquals(21, cursor.stop().orElseThrow().availableExtent());
  }

  @Test
  void truncationInsideTheBodyIsClassifiedTorn() throws IOException {
    byte[] wal =
        WalTestWALs.enabled(WalTestWALs.testDatabaseId())
            .emptyRecord(WalRecordType.COMMIT_RECORD.code())
            .bytes();
    byte[] truncated = java.util.Arrays.copyOf(wal, 30);
    WalFrame.Cursor cursor = cursorFor(truncated, headerOf(wal));
    assertNull(cursor.next());
    assertEquals(WalFrame.Cursor.StopKind.TRUNCATED_FRAME, cursor.stop().orElseThrow().kind());
    assertEquals(25, cursor.stop().orElseThrow().offset());
  }

  @Test
  void aLengthBeyondTheWholeFileIsImpossible() throws IOException {
    byte[] wal =
        WalTestWALs.enabled(WalTestWALs.testDatabaseId())
            .emptyRecord(WalRecordType.COMMIT_RECORD.code())
            .bytes();
    byte[] corrupted = wal.clone();
    long impossible = 1L << 63;
    for (int i = 0; i < 8; i++) {
      corrupted[25 + i] = (byte) (impossible >>> (8 * i));
    }
    WalFrame.Cursor cursor = cursorFor(corrupted, headerOf(wal));
    assertNull(cursor.next());
    assertEquals(
        WalFrame.Cursor.StopKind.IMPOSSIBLE_RECORD_LENGTH, cursor.stop().orElseThrow().kind());
  }

  @Test
  void checksumWordAdditionOverflowIsAnImpossibleLength() throws IOException {
    byte[] wal =
        WalTestWALs.enabled(WalTestWALs.testDatabaseId())
            .emptyRecord(WalRecordType.COMMIT_RECORD.code())
            .bytes();
    byte[] corrupted = wal.clone();
    WalTestWALs.putLong(corrupted, 25, Long.MAX_VALUE - 40);
    WalFrame.Cursor cursor = cursorFor(corrupted, headerOf(wal));
    assertNull(cursor.next());
    assertEquals(
        WalFrame.Cursor.StopKind.IMPOSSIBLE_RECORD_LENGTH, cursor.stop().orElseThrow().kind());
  }

  @Test
  void anUnknownTypeCodeStopsBeforeThePayload() throws IOException {
    byte[] wal = WalTestWALs.enabled(WalTestWALs.testDatabaseId()).u64Record(99, 1).bytes();
    WalFrame.Cursor cursor = cursorFor(wal, headerOf(wal));
    WalFrame unknown = cursor.next();
    assertNotNull(unknown);
    assertEquals(99, unknown.typeCode());
    assertTrue(unknown.type().isEmpty());
    assertEquals(WalFrame.Cursor.StopKind.UNKNOWN_RECORD_TYPE, cursor.stop().orElseThrow().kind());
  }

  @Test
  void checksumFailurePrecedesUnknownTypeDispatch() throws IOException {
    byte[] wal = WalTestWALs.enabled(WalTestWALs.testDatabaseId()).u64Record(99, 1).bytes();
    wal[wal.length - 8] ^= 0x01;
    WalFrame.Cursor cursor = cursorFor(wal, headerOf(wal));
    WalFrame frame = cursor.next();
    assertNotNull(frame);
    assertFalse(frame.checksumValid());
    assertEquals(WalFrame.Cursor.StopKind.CHECKSUM_MISMATCH, cursor.stop().orElseThrow().kind());
  }

  @Test
  void aZeroLengthBodyIsInvalid() throws IOException {
    byte[] wal = WalTestWALs.enabled(WalTestWALs.testDatabaseId()).record(2, new byte[0]).bytes();
    // Zero the declared length so the frame has no body at all (checksum word recomputed).
    byte[] corrupted = wal.clone();
    for (int i = 0; i < 8; i++) {
      corrupted[25 + i] = 0;
    }
    byte[] covered = java.util.Arrays.copyOfRange(corrupted, 25, 33);
    WalTestWALs.putLong(corrupted, 33, WalChecksum.compute(covered));
    byte[] trimmed = java.util.Arrays.copyOf(corrupted, 41);
    WalFrame.Cursor cursor = cursorFor(trimmed, headerOf(wal));
    assertNull(cursor.next());
    assertEquals(WalFrame.Cursor.StopKind.EMPTY_BODY, cursor.stop().orElseThrow().kind());
  }

  @Test
  void aChecksumMismatchStopsWithoutTrustingLaterFrames() throws IOException {
    byte[] wal =
        WalTestWALs.enabled(WalTestWALs.testDatabaseId())
            .emptyRecord(WalRecordType.BEGIN_TRANSACTION_RECORD.code())
            .emptyRecord(WalRecordType.COMMIT_RECORD.code())
            .bytes();
    byte[] corrupted = wal.clone();
    corrupted[45] ^= 0x01; // one stored-checksum byte of the first frame
    WalFrame.Cursor cursor = cursorFor(corrupted, headerOf(wal));
    WalFrame corrupt = cursor.next();
    assertNotNull(corrupt);
    assertFalse(corrupt.checksumValid());
    assertEquals(WalFrame.Cursor.StopKind.CHECKSUM_MISMATCH, cursor.stop().orElseThrow().kind());
    // The cursor never advances past or resynchronizes: a further next() call is a hard error.
    assertThrows(FormatException.class, cursor::next);
  }

  @Test
  void trailingBytesShorterThanALengthPrefixStop() throws IOException {
    byte[] wal =
        WalTestWALs.enabled(WalTestWALs.testDatabaseId())
            .emptyRecord(WalRecordType.COMMIT_RECORD.code())
            .bytes();
    byte[] extended = java.util.Arrays.copyOf(wal, wal.length + 3);
    WalFrame.Cursor cursor = cursorFor(extended, headerOf(wal));
    WalFrame commit = cursor.next();
    assertNotNull(commit);
    assertNull(cursor.next());
    assertEquals(WalFrame.Cursor.StopKind.TRUNCATED_FRAME, cursor.stop().orElseThrow().kind());
    assertEquals(wal.length, cursor.stop().orElseThrow().offset());
  }

  private static WalHeader headerOf(byte[] wal) {
    return WalHeader.decode(
        io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatReader.over(
            java.util.Arrays.copyOf(wal, WalHeader.NATIVE_CONTENT_BYTES)));
  }
}
