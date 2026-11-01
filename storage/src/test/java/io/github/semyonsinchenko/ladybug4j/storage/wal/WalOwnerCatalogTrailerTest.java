package io.github.semyonsinchenko.ladybug4j.storage.wal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The {@code v0.22.1} owner-catalog trailer ({@code WALRecord::deserialize}, design Decision 6):
 * read after every decoded body with native's overflow, NUL-byte, and trailing-byte checks,
 * accepted as the main catalog when absent, and decided by the last eight bytes for opaque-bodied
 * records.
 */
class WalOwnerCatalogTrailerTest {

  @TempDir Path tempDir;

  private WalInspector.Report inspect(byte[] wal) throws IOException {
    Path file = tempDir.resolve("wal-" + System.nanoTime() + ".wal");
    Files.write(file, wal);
    return WalInspector.inspect(file);
  }

  /** A committed transaction followed by one more BEGIN and the record under test. */
  private static WalTestWALs committedPrefix() {
    return WalTestWALs.enabled(WalTestWALs.testDatabaseId())
        .emptyRecord(WalRecordType.BEGIN_TRANSACTION_RECORD.code())
        .emptyRecord(WalRecordType.COMMIT_RECORD.code())
        .emptyRecord(WalRecordType.BEGIN_TRANSACTION_RECORD.code());
  }

  private static final long PREFIX_COMMIT_END = 25 + 25 + 25;
  private static final long RECORD_UNDER_TEST = PREFIX_COMMIT_END + 25;

  @Test
  void theMainCatalogTrailerIsReportedInsideTheFrame() throws IOException {
    byte[] wal =
        WalTestWALs.enabled(WalTestWALs.testDatabaseId())
            .emptyRecord(WalRecordType.BEGIN_TRANSACTION_RECORD.code())
            .insertPersonStringInt64("Eve", 29)
            .emptyRecord(WalRecordType.COMMIT_RECORD.code())
            .bytes();
    WalInspector.Report report = inspect(wal);
    assertEquals(WalInspector.SuffixClass.CLEAN, report.suffix());
    for (WalInspector.Entry entry : report.records()) {
      WalInspector.OwnerCatalogTrailer trailer = entry.trailer();
      assertTrue(trailer.present());
      assertTrue(trailer.isMainCatalog());
      assertEquals("", trailer.ownerCatalogName());
      assertEquals(entry.frame().payloadEnd() - 8, trailer.bodyEnd());
      assertTrue(trailer.bodyEnd() > entry.frame().payloadStart());
    }
  }

  @Test
  void aValidNamedTrailerIsReportedForADecodedRecord() throws IOException {
    byte[] wal =
        committedPrefix()
            .recordOwnedBy(
                WalRecordType.TABLE_INSERTION_RECORD.code(),
                WalTestWALs.insertionBody("Eve", 29),
                "g1")
            .emptyRecord(WalRecordType.COMMIT_RECORD.code())
            .bytes();
    WalInspector.Report report = inspect(wal);
    assertEquals(WalInspector.SuffixClass.CLEAN, report.suffix());
    WalInspector.Entry insertion = report.records().get(3);
    assertEquals(WalInspector.PayloadSupport.DECODED, insertion.support());
    assertTrue(insertion.trailer().present());
    assertEquals("g1", insertion.trailer().ownerCatalogName());
    assertFalse(insertion.trailer().isMainCatalog());
    // u64 length + two name bytes end exactly at the payload end.
    assertEquals(insertion.frame().payloadEnd() - 10, insertion.trailer().bodyEnd());
    assertEquals(
        29L,
        ((WalRecord.TableInsertion) insertion.record()).vectors().get(1).values().get(0).value());
  }

  @Test
  void anAbsentTrailerOnADecodedRecordIsTheMainCatalog() throws IOException {
    byte[] wal =
        committedPrefix()
            .rawRecord(
                WalRecordType.TABLE_INSERTION_RECORD.code(), WalTestWALs.insertionBody("Eve", 29))
            .rawRecord(WalRecordType.COMMIT_RECORD.code(), new byte[0])
            .bytes();
    WalInspector.Report report = inspect(wal);
    assertEquals(WalInspector.SuffixClass.CLEAN, report.suffix());
    assertTrue(report.diagnostics().isEmpty());
    for (int i = 3; i < 5; i++) {
      WalInspector.Entry entry = report.records().get(i);
      assertFalse(entry.trailer().present(), "record " + i);
      assertTrue(entry.trailer().isMainCatalog(), "record " + i);
      assertEquals(entry.frame().payloadEnd(), entry.trailer().bodyEnd(), "record " + i);
    }
    assertEquals(wal.length, report.lastCommitEndOffset());
  }

  @Test
  void anOverlongTrailerLengthIsRejectedAtTheRecordOffset() throws IOException {
    for (long declared : new long[] {3, 1L << 40, -1L}) {
      byte[] trailer = new byte[8 + 2];
      WalTestWALs.putLong(trailer, 0, declared);
      trailer[8] = 'g';
      trailer[9] = '1';
      byte[] wal =
          committedPrefix()
              .rawRecord(
                  WalRecordType.TABLE_INSERTION_RECORD.code(),
                  WalTestWALs.concat(WalTestWALs.insertionBody("Eve", 29), trailer))
              .bytes();
      assertRejected(inspect(wal), "OWNER_TRAILER_OVERFLOW", WalInspector.SuffixClass.CORRUPT);
    }
    // Fewer than eight bytes after the body cannot hold the length at all.
    byte[] wal =
        committedPrefix()
            .rawRecord(WalRecordType.COPY_TABLE_RECORD.code(), new byte[8 + 7])
            .bytes();
    assertRejected(inspect(wal), "OWNER_TRAILER_OVERFLOW", WalInspector.SuffixClass.CORRUPT);
  }

  @Test
  void aNulByteInTheOwnerNameIsRejected() throws IOException {
    byte[] wal =
        committedPrefix()
            .recordOwnedBy(
                WalRecordType.TABLE_INSERTION_RECORD.code(),
                WalTestWALs.insertionBody("Eve", 29),
                "g\0")
            .bytes();
    assertRejected(inspect(wal), "OWNER_TRAILER_NUL_BYTE", WalInspector.SuffixClass.CORRUPT);
  }

  @Test
  void bytesAfterTheOwnerNameAreRejected() throws IOException {
    for (String name : new String[] {"", "g1"}) {
      byte[] trailer = WalTestWALs.concat(WalTestWALs.ownerTrailer(name), new byte[] {0x00});
      byte[] wal =
          committedPrefix()
              .rawRecord(
                  WalRecordType.TABLE_INSERTION_RECORD.code(),
                  WalTestWALs.concat(WalTestWALs.insertionBody("Eve", 29), trailer))
              .bytes();
      assertRejected(
          inspect(wal), "OWNER_TRAILER_TRAILING_BYTES", WalInspector.SuffixClass.CORRUPT);
    }
  }

  @Test
  void aMalformedUtf8OwnerNameIsMalformed() throws IOException {
    byte[] trailer = new byte[8 + 1];
    WalTestWALs.putLong(trailer, 0, 1);
    trailer[8] = (byte) 0xC3;
    byte[] wal = committedPrefix().rawRecord(WalRecordType.COMMIT_RECORD.code(), trailer).bytes();
    assertRejected(inspect(wal), "MALFORMED_PAYLOAD", WalInspector.SuffixClass.CORRUPT);
  }

  @Test
  void anOpaqueRecordEndingInEightZeroBytesBelongsToTheMainCatalog() throws IOException {
    for (WalRecordType type : opaqueTypes()) {
      byte[] wal =
          committedPrefix()
              .record(type.code(), new byte[] {1, 2, 3})
              .emptyRecord(WalRecordType.COMMIT_RECORD.code())
              .bytes();
      WalInspector.Report report = inspect(wal);
      assertEquals(WalInspector.SuffixClass.CLEAN, report.suffix(), type.name());
      WalInspector.Entry entry = report.records().get(3);
      assertEquals(WalInspector.PayloadSupport.OPAQUE, entry.support(), type.name());
      assertTrue(entry.trailer().present(), type.name());
      assertTrue(entry.trailer().isMainCatalog(), type.name());
      long bodyStart = entry.frame().payloadStart() + 1;
      long bodyEnd = entry.frame().payloadEnd() - 8;
      assertEquals(bodyEnd, entry.trailer().bodyEnd(), type.name());
      assertEquals(bodyEnd - bodyStart, opaqueLength(entry.record()), type.name());
      assertEquals(3, opaqueLength(entry.record()), type.name());
    }
  }

  @Test
  void anOpaqueRecordWithANonEmptyTrailerIsAnUnsupportedAttachedCatalogRecord() throws IOException {
    for (WalRecordType type : opaqueTypes()) {
      byte[] wal =
          committedPrefix()
              .recordOwnedBy(type.code(), new byte[] {1, 2, 3}, "g1")
              .emptyRecord(WalRecordType.COMMIT_RECORD.code())
              .bytes();
      WalInspector.Report report = inspect(wal);
      assertRejected(report, "UNSUPPORTED_ATTACHED_CATALOG", WalInspector.SuffixClass.UNSUPPORTED);
      WalInspector.Entry entry = report.records().get(3);
      assertEquals(WalInspector.PayloadSupport.UNSUPPORTED, entry.support(), type.name());
      assertNull(entry.record(), type.name());
      assertNull(entry.trailer(), type.name());
      assertEquals(3, WalReplayPlan.of(report).validatedRecordCount(), type.name());
    }
  }

  @Test
  void anOpaquePayloadTooShortForItsTrailerIsMalformed() throws IOException {
    byte[] wal =
        committedPrefix().rawRecord(WalRecordType.CREATE_INDEX_RECORD.code(), new byte[7]).bytes();
    assertRejected(inspect(wal), "MALFORMED_PAYLOAD", WalInspector.SuffixClass.CORRUPT);
  }

  private static void assertRejected(
      WalInspector.Report report, String code, WalInspector.SuffixClass suffix) {
    assertEquals(suffix, report.suffix(), String.valueOf(report.diagnostics()));
    assertEquals(RECORD_UNDER_TEST, report.firstAffectedOffset());
    assertEquals(report.fileSizeBytes() - RECORD_UNDER_TEST, report.availableExtent());
    assertEquals(PREFIX_COMMIT_END, report.lastCommitEndOffset());
    assertEquals(PREFIX_COMMIT_END, report.replayBoundaryOffset());
    assertEquals(1, report.diagnostics().size());
    assertTrue(
        report.diagnostics().get(0).startsWith(code + ": "),
        "expected " + code + " in " + report.diagnostics());
    assertEquals(4, report.records().size(), "no record past the rejected one is reported");
  }

  private static WalRecordType[] opaqueTypes() {
    return new WalRecordType[] {
      WalRecordType.CREATE_CATALOG_ENTRY_RECORD,
      WalRecordType.CREATE_INDEX_RECORD,
      WalRecordType.ALTER_TABLE_ENTRY_RECORD
    };
  }

  private static long opaqueLength(WalRecord record) {
    if (record instanceof WalRecord.CreateCatalogEntry entry) {
      return entry.opaqueLength();
    }
    if (record instanceof WalRecord.CreateIndex index) {
      return index.opaqueLength();
    }
    if (record instanceof WalRecord.AlterTableEntry alter) {
      return alter.opaqueLength();
    }
    throw new AssertionError("not an opaque-bodied record: " + record);
  }
}
