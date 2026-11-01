package io.github.semyonsinchenko.ladybug4j.storage.wal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Checkpoint markers under {@code v0.22.1} ({@code WALReplayer::dryReplay}): a marker carries the
 * checkpoint bundle format version, may sit mid-file and repeat, every marker offset is reported,
 * and a bundle version above the pinned one is rejected as unsupported.
 */
class WalCheckpointTest {

  /** BEGIN, COMMIT: 25 bytes each with checksums and the empty-name trailer. */
  private static final int TX_CONTROL_FRAME = 25;

  /** CHECKPOINT: type byte, u64 version, empty-name trailer, checksum word. */
  private static final int CHECKPOINT_FRAME = 33;

  @TempDir Path tempDir;

  private WalInspector.Report inspect(byte[] wal) throws IOException {
    Path file = tempDir.resolve("wal-" + System.nanoTime() + ".wal");
    Files.write(file, wal);
    return WalInspector.inspect(file);
  }

  private static WalTestWALs transaction(WalTestWALs builder, String name) {
    return builder
        .emptyRecord(WalRecordType.BEGIN_TRANSACTION_RECORD.code())
        .insertPersonStringInt64(name, 1)
        .emptyRecord(WalRecordType.COMMIT_RECORD.code());
  }

  @Test
  void aMidFileCheckpointIsFollowedByCommittedTransactions() throws IOException {
    WalTestWALs builder = transaction(WalTestWALs.enabled(WalTestWALs.testDatabaseId()), "A");
    long checkpointStart = builder.bytes().length;
    builder.checkpoint(2);
    transaction(builder, "B");
    byte[] wal = builder.bytes();

    WalInspector.Report report = inspect(wal);
    assertEquals(WalInspector.SuffixClass.CLEAN, report.suffix());
    assertEquals(WalInspector.CheckpointStatus.MID_FILE, report.checkpoint());
    assertEquals(List.of(checkpointStart), report.checkpointOffsets());
    assertEquals(checkpointStart + CHECKPOINT_FRAME, report.lastCheckpointEndOffset());
    assertEquals(wal.length, report.lastCommitEndOffset());
    assertEquals(wal.length, report.replayBoundaryOffset());
    assertEquals(-1, report.firstAffectedOffset());
    assertTrue(report.diagnostics().isEmpty());
    assertEquals(7, report.records().size());
    WalReplayPlan plan = WalReplayPlan.of(report);
    assertFalse(plan.endsInCheckpoint());
    assertEquals(7, plan.validatedRecordCount());
  }

  @Test
  void severalMarkersAreListedAndTheSuffixAfterTheLastIsClassified() throws IOException {
    WalTestWALs builder = transaction(WalTestWALs.enabled(WalTestWALs.testDatabaseId()), "A");
    long first = builder.bytes().length;
    builder.checkpoint(2);
    long second = builder.bytes().length;
    builder.checkpoint(2);
    long afterLast = builder.bytes().length;
    // A complete but uncommitted transaction follows the last marker.
    builder
        .emptyRecord(WalRecordType.BEGIN_TRANSACTION_RECORD.code())
        .insertPersonStringInt64("B", 2);
    byte[] wal = builder.bytes();

    WalInspector.Report report = inspect(wal);
    assertEquals(List.of(first, second), report.checkpointOffsets());
    assertEquals(second + CHECKPOINT_FRAME, afterLast);
    assertEquals(afterLast, report.lastCheckpointEndOffset());
    assertEquals(afterLast, report.replayBoundaryOffset());
    assertEquals(first, report.lastCommitEndOffset());
    assertEquals(WalInspector.CheckpointStatus.MID_FILE, report.checkpoint());
    assertEquals(WalInspector.SuffixClass.UNCOMMITTED, report.suffix());
    assertEquals(afterLast, report.firstAffectedOffset());
    assertEquals(wal.length - afterLast, report.availableExtent());
  }

  @Test
  void consecutiveFinalMarkersAreFinal() throws IOException {
    WalTestWALs builder = transaction(WalTestWALs.enabled(WalTestWALs.testDatabaseId()), "A");
    long first = builder.bytes().length;
    builder.checkpoint(2).checkpoint(2);
    byte[] wal = builder.bytes();
    WalInspector.Report report = inspect(wal);
    assertEquals(WalInspector.CheckpointStatus.FINAL, report.checkpoint());
    assertEquals(List.of(first, first + CHECKPOINT_FRAME), report.checkpointOffsets());
    assertEquals(wal.length, report.replayBoundaryOffset());
    assertEquals(WalInspector.SuffixClass.CLEAN, report.suffix());
    assertTrue(WalReplayPlan.of(report).endsInCheckpoint());
  }

  @Test
  void aMarkerBeforeAnyCommitStillBoundsTheReplay() throws IOException {
    byte[] wal =
        WalTestWALs.enabled(WalTestWALs.testDatabaseId())
            .emptyRecord(WalRecordType.BEGIN_TRANSACTION_RECORD.code())
            .checkpoint(2)
            .emptyRecord(WalRecordType.COMMIT_RECORD.code())
            .bytes();
    WalInspector.Report report = inspect(wal);
    long checkpointStart = 25 + TX_CONTROL_FRAME;
    assertEquals(List.of(checkpointStart), report.checkpointOffsets());
    assertEquals(WalInspector.CheckpointStatus.MID_FILE, report.checkpoint());
    assertEquals(WalInspector.SuffixClass.CLEAN, report.suffix());
    assertEquals(wal.length, report.replayBoundaryOffset());
  }

  @Test
  void aLaterBundleFormatVersionIsRejectedAsUnsupported() throws IOException {
    for (long version : new long[] {3, Long.MAX_VALUE, -1L}) {
      WalTestWALs builder = transaction(WalTestWALs.enabled(WalTestWALs.testDatabaseId()), "A");
      long commitEnd = builder.bytes().length;
      builder.checkpoint(version);
      byte[] wal = builder.bytes();

      WalInspector.Report report = inspect(wal);
      assertEquals(WalInspector.SuffixClass.UNSUPPORTED, report.suffix(), "version " + version);
      assertEquals(WalInspector.CheckpointStatus.NONE, report.checkpoint());
      assertTrue(report.checkpointOffsets().isEmpty());
      assertEquals(-1, report.lastCheckpointEndOffset());
      assertEquals(commitEnd, report.replayBoundaryOffset());
      assertEquals(commitEnd, report.firstAffectedOffset());
      assertEquals(CHECKPOINT_FRAME, report.availableExtent());
      String diagnostic = report.diagnostics().get(0);
      assertTrue(diagnostic.startsWith("UNSUPPORTED_CHECKPOINT_FORMAT: "), diagnostic);
      assertTrue(
          diagnostic.contains("version " + Long.toUnsignedString(version) + ";"), diagnostic);
      WalInspector.Entry entry = report.records().get(3);
      assertEquals(WalInspector.PayloadSupport.UNSUPPORTED, entry.support());
      assertEquals(version, ((WalRecord.Checkpoint) entry.record()).bundleFormatVersion());
      assertEquals(3, WalReplayPlan.of(report).validatedRecordCount());
    }
  }

  @Test
  void everyBundleVersionUpToThePinnedOneIsAccepted() throws IOException {
    for (long version = 0;
        version <= WalRecord.Checkpoint.PINNED_BUNDLE_FORMAT_VERSION;
        version++) {
      byte[] wal =
          transaction(WalTestWALs.enabled(WalTestWALs.testDatabaseId()), "A")
              .checkpoint(version)
              .bytes();
      WalInspector.Report report = inspect(wal);
      assertEquals(WalInspector.CheckpointStatus.FINAL, report.checkpoint(), "version " + version);
      assertEquals(WalInspector.SuffixClass.CLEAN, report.suffix(), "version " + version);
    }
  }
}
