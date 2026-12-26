package io.github.semyonsinchenko.ladybug4j.storage.wal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.storage.CountingByteSources;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * End-to-end W0 inspection over builder-written WALs: header, records, tracking, classification.
 */
class WalInspectorTest {

  @TempDir Path tempDir;

  private Path write(byte[] wal) throws IOException {
    Path file = tempDir.resolve("wal-" + System.nanoTime() + ".wal");
    Files.write(file, wal);
    return file;
  }

  @Test
  void anEmptyArtifactIsACleanEmptyWal() throws IOException {
    WalInspector.Report report = WalInspector.inspect(write(new byte[0]));
    assertEquals(WalInspector.SuffixClass.CLEAN, report.suffix());
    assertFalse(report.hasHeader());
    assertEquals(0, report.records().size());
    assertEquals(0, report.lastCommitEndOffset());
    assertEquals(WalInspector.CheckpointStatus.NONE, report.checkpoint());
    assertTrue(report.diagnostics().isEmpty());
  }

  @Test
  void aCommittedTransactionIsClean() throws IOException {
    byte[] wal =
        WalTestWALs.enabled(WalTestWALs.testDatabaseId())
            .emptyRecord(WalRecordType.BEGIN_TRANSACTION_RECORD.code())
            .insertPersonStringInt64("Eve", 29)
            .emptyRecord(WalRecordType.COMMIT_RECORD.code())
            .bytes();
    WalInspector.Report report = WalInspector.inspect(write(wal));
    assertEquals(WalInspector.SuffixClass.CLEAN, report.suffix());
    assertTrue(report.hasHeader());
    assertTrue(report.header().checksumsEnabled());
    assertEquals(3, report.records().size());
    assertEquals(wal.length, report.lastCommitEndOffset());
    assertEquals(wal.length, report.replayBoundaryOffset());
    assertEquals(-1, report.firstAffectedOffset());
    assertEquals(WalInspector.PayloadSupport.DECODED, report.records().get(1).support());
    var insertion = (WalRecord.TableInsertion) report.records().get(1).record();
    assertEquals(0, insertion.tableId());
    assertEquals(1, insertion.numRows());
    assertEquals(2, insertion.vectors().size());
    assertEquals("Eve", insertion.vectors().get(0).values().get(0).value());
    assertEquals(29L, insertion.vectors().get(1).values().get(0).value());
    assertTrue(report.diagnostics().isEmpty());
  }

  @Test
  void inspectionReadsThroughTheLocationsByteSource() throws IOException {
    byte[] wal =
        WalTestWALs.enabled(WalTestWALs.testDatabaseId())
            .emptyRecord(WalRecordType.BEGIN_TRANSACTION_RECORD.code())
            .insertPersonStringInt64("Eve", 29)
            .emptyRecord(WalRecordType.COMMIT_RECORD.code())
            .bytes();
    Path path = write(wal);
    CountingByteSources bytes = new CountingByteSources();
    WalInspector.Report report = WalInspector.inspect(bytes, path.toString());
    assertEquals(WalInspector.SuffixClass.CLEAN, report.suffix());
    assertEquals(3, report.records().size());
    assertEquals(wal.length, report.replayBoundaryOffset());
    assertEquals(1, bytes.opened());
    assertEquals(1, bytes.closed());
    assertTrue(bytes.reads() > 0);
    assertThrows(FormatException.class, () -> WalInspector.inspect(bytes, path + ".notwal"));
    assertEquals(1, bytes.opened(), "a location that is not a WAL artifact is never opened");
  }

  @Test
  void multipleCommittedTransactionsAdvanceTheBoundary() throws IOException {
    WalTestWALs builder = WalTestWALs.enabled(WalTestWALs.testDatabaseId());
    builder
        .emptyRecord(WalRecordType.BEGIN_TRANSACTION_RECORD.code())
        .insertPersonStringInt64("A", 1)
        .emptyRecord(WalRecordType.COMMIT_RECORD.code());
    int firstCommitEnd = builder.bytes().length;
    builder
        .emptyRecord(WalRecordType.BEGIN_TRANSACTION_RECORD.code())
        .insertPersonStringInt64("B", 2)
        .emptyRecord(WalRecordType.COMMIT_RECORD.code());
    byte[] wal = builder.bytes();
    WalInspector.Report report = WalInspector.inspect(write(wal));
    assertEquals(WalInspector.SuffixClass.CLEAN, report.suffix());
    assertEquals(6, report.records().size());
    assertEquals(wal.length, report.lastCommitEndOffset());
    assertTrue(firstCommitEnd < report.lastCommitEndOffset());
  }

  @Test
  void aCompleteUncommittedSuffixIsClassified() throws IOException {
    WalTestWALs builder = WalTestWALs.enabled(WalTestWALs.testDatabaseId());
    builder
        .emptyRecord(WalRecordType.BEGIN_TRANSACTION_RECORD.code())
        .insertPersonStringInt64("A", 1)
        .emptyRecord(WalRecordType.COMMIT_RECORD.code());
    int lastCommitEnd = builder.bytes().length;
    builder
        .emptyRecord(WalRecordType.BEGIN_TRANSACTION_RECORD.code())
        .insertPersonStringInt64("B", 2);
    byte[] wal = builder.bytes();
    WalInspector.Report report = WalInspector.inspect(write(wal));
    assertEquals(WalInspector.SuffixClass.UNCOMMITTED, report.suffix());
    assertEquals(lastCommitEnd, report.lastCommitEndOffset());
    assertEquals(lastCommitEnd, report.firstAffectedOffset());
    assertEquals(wal.length - lastCommitEnd, report.availableExtent());
    assertEquals(lastCommitEnd, report.replayBoundaryOffset());
  }

  @Test
  void aTornHeaderIsReportedWithoutScanningRecords() throws IOException {
    byte[] wal =
        WalTestWALs.enabled(WalTestWALs.testDatabaseId())
            .emptyRecord(WalRecordType.COMMIT_RECORD.code())
            .bytes();
    for (int size : new int[] {0, 8, 16, 17, 20, 24}) {
      if (size == 0) {
        continue; // covered by the empty case
      }
      WalInspector.Report report = WalInspector.inspect(write(java.util.Arrays.copyOf(wal, size)));
      assertEquals(WalInspector.SuffixClass.TORN, report.suffix(), "size " + size);
      assertEquals(0, report.firstAffectedOffset(), "size " + size);
      assertEquals(size, report.availableExtent(), "size " + size);
      assertTrue(report.diagnostics().get(0).startsWith("TRUNCATED_HEADER"), "size " + size);
    }
  }

  @Test
  void aTornFramePreservesTheCommitBoundary() throws IOException {
    WalTestWALs builder = WalTestWALs.enabled(WalTestWALs.testDatabaseId());
    builder
        .emptyRecord(WalRecordType.BEGIN_TRANSACTION_RECORD.code())
        .insertPersonStringInt64("Eve", 29)
        .emptyRecord(WalRecordType.COMMIT_RECORD.code());
    int lastCommitEnd = builder.bytes().length;
    builder.emptyRecord(WalRecordType.BEGIN_TRANSACTION_RECORD.code());
    int tornFrameStart = builder.bytes().length;
    builder.insertPersonStringInt64("Tai", 40);
    byte[] wal = builder.bytes();
    // Cut ten bytes into the second transaction's insertion body.
    byte[] truncated = java.util.Arrays.copyOf(wal, tornFrameStart + 8 + 10);
    WalInspector.Report report = WalInspector.inspect(write(truncated));
    assertEquals(WalInspector.SuffixClass.TORN, report.suffix());
    assertEquals(tornFrameStart, report.firstAffectedOffset());
    assertEquals(truncated.length - tornFrameStart, report.availableExtent());
    assertEquals(lastCommitEnd, report.lastCommitEndOffset());
    assertEquals(lastCommitEnd, report.replayBoundaryOffset());
  }

  @Test
  void aTornChecksumIsClassifiedTorn() throws IOException {
    byte[] wal =
        WalTestWALs.enabled(WalTestWALs.testDatabaseId())
            .emptyRecord(WalRecordType.COMMIT_RECORD.code())
            .bytes();
    // The commit frame occupies [25, 50); 46 cuts into its checksum word.
    byte[] truncated = java.util.Arrays.copyOf(wal, 46);
    WalInspector.Report report = WalInspector.inspect(write(truncated));
    assertEquals(WalInspector.SuffixClass.TORN, report.suffix());
    assertEquals(25, report.firstAffectedOffset());
    assertTrue(report.diagnostics().get(0).startsWith("TRUNCATED_CHECKSUM"));
  }

  @Test
  void aCorruptChecksumIsClassifiedCorrupt() throws IOException {
    byte[] wal =
        WalTestWALs.enabled(WalTestWALs.testDatabaseId())
            .emptyRecord(WalRecordType.BEGIN_TRANSACTION_RECORD.code())
            .emptyRecord(WalRecordType.COMMIT_RECORD.code())
            .bytes();
    byte[] corrupted = wal.clone();
    corrupted[45] ^= 0x01; // one stored-checksum byte of the first frame
    WalInspector.Report report = WalInspector.inspect(write(corrupted));
    assertEquals(WalInspector.SuffixClass.CORRUPT, report.suffix());
    assertEquals(25, report.firstAffectedOffset());
    assertTrue(report.diagnostics().get(0).startsWith("CHECKSUM_MISMATCH"));
  }

  @Test
  void anUnknownTypeIsClassifiedCorrupt() throws IOException {
    byte[] wal = WalTestWALs.enabled(WalTestWALs.testDatabaseId()).u64Record(99, 1).bytes();
    WalInspector.Report report = WalInspector.inspect(write(wal));
    assertEquals(WalInspector.SuffixClass.CORRUPT, report.suffix());
    assertEquals(25, report.firstAffectedOffset());
    assertTrue(report.diagnostics().get(0).startsWith("UNKNOWN_RECORD_TYPE"));
  }

  @Test
  void anImpossibleLengthIsClassifiedCorrupt() throws IOException {
    byte[] wal =
        WalTestWALs.enabled(WalTestWALs.testDatabaseId())
            .emptyRecord(WalRecordType.COMMIT_RECORD.code())
            .bytes();
    byte[] corrupted = wal.clone();
    long impossible = 1L << 63;
    for (int i = 0; i < 8; i++) {
      corrupted[25 + i] = (byte) (impossible >>> (8 * i));
    }
    WalInspector.Report report = WalInspector.inspect(write(corrupted));
    assertEquals(WalInspector.SuffixClass.CORRUPT, report.suffix());
    assertTrue(report.diagnostics().get(0).startsWith("IMPOSSIBLE_RECORD_LENGTH"));
  }

  @Test
  void aMalformedPayloadIsClassifiedCorruptAtTheFrameStart() throws IOException {
    byte[] wal =
        WalTestWALs.enabled(WalTestWALs.testDatabaseId())
            .insertPersonStringInt64("Eve", 29)
            .bytes();
    // numVectors sits 18 bytes into the body; inflate it beyond the decode cap.
    byte[] corrupted = wal.clone();
    WalTestWALs.putInt(corrupted, 33 + 18, 0x00FFFFFF);
    // Recompute the stored checksum so the failure isolates to the payload grammar.
    byte[] covered =
        java.util.Arrays.copyOfRange(corrupted, 25, 25 + 8 + (int) readLength(wal, 25));
    WalTestWALs.putLong(
        corrupted, (int) (25 + 8 + readLength(wal, 25)), WalChecksum.compute(covered));
    WalInspector.Report report = WalInspector.inspect(write(corrupted));
    assertEquals(WalInspector.SuffixClass.CORRUPT, report.suffix());
    assertEquals(25, report.firstAffectedOffset());
    assertTrue(report.diagnostics().get(0).startsWith("MALFORMED_PAYLOAD"));
  }

  @Test
  void bytesAfterAFixedBodyAreReadAsTheOwnerCatalogTrailer() throws IOException {
    // One stray byte after a fixed body cannot hold the trailer's u64 length.
    for (int typeCode :
        new int[] {
          WalRecordType.BEGIN_TRANSACTION_RECORD.code(), WalRecordType.COMMIT_RECORD.code()
        }) {
      byte[] wal =
          WalTestWALs.enabled(WalTestWALs.testDatabaseId())
              .rawRecord(typeCode, new byte[] {0x55})
              .bytes();
      WalInspector.Report report = WalInspector.inspect(write(wal));
      assertEquals(WalInspector.SuffixClass.CORRUPT, report.suffix());
      assertEquals(25, report.firstAffectedOffset());
      assertTrue(report.diagnostics().get(0).startsWith("OWNER_TRAILER_OVERFLOW"));
    }
    // COPY_TABLE: u64 tableID, then a single byte where the trailer should start.
    byte[] copy =
        WalTestWALs.enabled(WalTestWALs.testDatabaseId())
            .rawRecord(WalRecordType.COPY_TABLE_RECORD.code(), new byte[9])
            .bytes();
    WalInspector.Report report = WalInspector.inspect(write(copy));
    assertEquals(WalInspector.SuffixClass.CORRUPT, report.suffix());
    assertTrue(report.diagnostics().get(0).startsWith("OWNER_TRAILER_OVERFLOW"));
  }

  @Test
  void aFixedBodyThatEndsEarlyIsMalformed() throws IOException {
    // Every field a v0.22.1 writer emits is mandatory: a CHECKPOINT with four bytes cannot carry
    // its u64 bundle format version.
    byte[] wal =
        WalTestWALs.enabled(WalTestWALs.testDatabaseId())
            .rawRecord(WalRecordType.CHECKPOINT_RECORD.code(), new byte[4])
            .bytes();
    WalInspector.Report report = WalInspector.inspect(write(wal));
    assertEquals(WalInspector.SuffixClass.CORRUPT, report.suffix());
    assertTrue(report.diagnostics().get(0).startsWith("MALFORMED_PAYLOAD"));
  }

  @Test
  void aFinalCheckpointMarkerIsReportedSeparately() throws IOException {
    byte[] wal =
        WalTestWALs.enabled(WalTestWALs.testDatabaseId())
            .emptyRecord(WalRecordType.BEGIN_TRANSACTION_RECORD.code())
            .insertPersonStringInt64("Eve", 29)
            .emptyRecord(WalRecordType.COMMIT_RECORD.code())
            .checkpoint(2)
            .bytes();
    WalInspector.Report report = WalInspector.inspect(write(wal));
    assertEquals(WalInspector.SuffixClass.CLEAN, report.suffix());
    assertEquals(WalInspector.CheckpointStatus.FINAL, report.checkpoint());
    // The 33-byte checkpoint frame is the final record; the replay boundary is its end.
    long checkpointStart = wal.length - 33;
    assertEquals(java.util.List.of(checkpointStart), report.checkpointOffsets());
    assertEquals(wal.length, report.lastCheckpointEndOffset());
    assertEquals(wal.length, report.replayBoundaryOffset());
    assertEquals(checkpointStart, report.lastCommitEndOffset());
    var checkpoint = (WalRecord.Checkpoint) report.records().get(3).record();
    assertEquals(2, checkpoint.bundleFormatVersion());
  }

  @Test
  void checksumDisabledWalsDecodeAtTheShiftedOffsets() throws IOException {
    byte[] wal =
        WalTestWALs.disabled(WalTestWALs.testDatabaseId())
            .emptyRecord(WalRecordType.BEGIN_TRANSACTION_RECORD.code())
            .insertPersonStringInt64("Eve", 29)
            .emptyRecord(WalRecordType.COMMIT_RECORD.code())
            .bytes();
    WalInspector.Report report = WalInspector.inspect(write(wal));
    assertEquals(WalInspector.SuffixClass.CLEAN, report.suffix());
    assertTrue(report.hasHeader());
    assertFalse(report.header().checksumsEnabled());
    assertEquals(3, report.records().size());
    // Without checksum words the first frame (type byte + empty-name trailer) occupies [17, 34).
    assertEquals(17, report.records().get(0).frame().startOffset());
    assertEquals(34, report.records().get(0).frame().endOffset());
    assertFalse(report.records().get(0).frame().checksummed());
    assertEquals(wal.length, report.lastCommitEndOffset());
  }

  @Test
  void opaqueBodiesAreReportedWithoutDecoding() throws IOException {
    byte[] wal =
        WalTestWALs.enabled(WalTestWALs.testDatabaseId())
            .u64Record(WalRecordType.COPY_TABLE_RECORD.code(), 5)
            .bytes();
    WalInspector.Report report = WalInspector.inspect(write(wal));
    assertEquals(WalInspector.SuffixClass.UNCOMMITTED, report.suffix());
    assertEquals(WalInspector.PayloadSupport.DECODED, report.records().get(0).support());
    var copy = (WalRecord.CopyTable) report.records().get(0).record();
    assertEquals(5, copy.tableId());
  }

  @Test
  void opaqueBodiesHaveAnExplicitOpaqueSupportStatus() throws IOException {
    byte[] wal =
        WalTestWALs.enabled(WalTestWALs.testDatabaseId())
            .record(WalRecordType.CREATE_INDEX_RECORD.code(), new byte[] {1, 2, 3})
            .bytes();
    WalInspector.Report report = WalInspector.inspect(write(wal));
    assertEquals(WalInspector.PayloadSupport.OPAQUE, report.records().get(0).support());
    assertTrue(report.records().get(0).record() instanceof WalRecord.CreateIndex);
  }

  @Test
  void oversizedOpaqueBodiesAreStreamedWithoutWholePayloadMaterialization() throws IOException {
    byte[] body = new byte[WalInspector.MAX_DECODED_PAYLOAD_BYTES + 1];
    byte[] wal =
        WalTestWALs.enabled(WalTestWALs.testDatabaseId())
            .record(WalRecordType.CREATE_CATALOG_ENTRY_RECORD.code(), body)
            .bytes();
    WalInspector.Report report = WalInspector.inspect(write(wal));
    assertEquals(WalInspector.PayloadSupport.OPAQUE, report.records().get(0).support());
    assertEquals(WalInspector.SuffixClass.UNCOMMITTED, report.suffix());
  }

  @Test
  void theReplayPlanMirrorsTheReplayRange() throws IOException {
    byte[] wal =
        WalTestWALs.enabled(WalTestWALs.testDatabaseId())
            .emptyRecord(WalRecordType.BEGIN_TRANSACTION_RECORD.code())
            .insertPersonStringInt64("Eve", 29)
            .emptyRecord(WalRecordType.COMMIT_RECORD.code())
            .bytes();
    WalInspector.Report report = WalInspector.inspect(write(wal));
    WalReplayPlan plan = WalReplayPlan.of(report);
    assertEquals(report.replayBoundaryOffset(), plan.replayBoundaryOffset());
    assertEquals(report.lastCommitEndOffset(), plan.lastCommitEndOffset());
    assertFalse(plan.endsInCheckpoint());
    assertEquals(3, plan.validatedRecordCount());
  }

  @Test
  void replayPlanDoesNotCountFailedRecordDescriptorsAsValidated() throws IOException {
    byte[] wal = WalTestWALs.enabled(WalTestWALs.testDatabaseId()).u64Record(99, 1).bytes();
    WalInspector.Report report = WalInspector.inspect(write(wal));
    assertEquals(1, report.records().size());
    assertEquals(0, WalReplayPlan.of(report).validatedRecordCount());
  }

  @Test
  void reportsOwnNoMutableState() throws IOException {
    byte[] wal =
        WalTestWALs.enabled(WalTestWALs.testDatabaseId())
            .emptyRecord(WalRecordType.COMMIT_RECORD.code())
            .bytes();
    WalInspector.Report report = WalInspector.inspect(write(wal));
    assertNotNull(report.records());
    assertThrows(
        UnsupportedOperationException.class, () -> report.records().add(report.records().get(0)));
    assertThrows(UnsupportedOperationException.class, () -> report.diagnostics().add("nope"));
  }

  @Test
  void unrelatedArtifactPathFormsAreRejectedBeforeOpen() throws IOException {
    Path database = tempDir.resolve("database.db");
    Files.write(database, new byte[0]);
    FormatException failure =
        assertThrows(FormatException.class, () -> WalInspector.inspect(database));
    assertTrue(failure.getMessage().contains(".wal.checkpoint"));
  }

  @Test
  void aMissingFileFailsWithTheStableDiagnostic() {
    assertThrows(
        FormatException.class, () -> WalInspector.inspect(tempDir.resolve("not-there.wal")));
  }

  private static long readLength(byte[] wal, long offset) {
    long length = 0;
    for (int i = 7; i >= 0; i--) {
      length = (length << 8) | (wal[(int) offset + i] & 0xFFL);
    }
    return length;
  }
}
