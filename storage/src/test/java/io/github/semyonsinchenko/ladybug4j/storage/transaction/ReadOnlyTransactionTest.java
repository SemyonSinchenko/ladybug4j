package io.github.semyonsinchenko.ladybug4j.storage.transaction;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.storage.PageFile;
import io.github.semyonsinchenko.ladybug4j.storage.PageFileSnapshot;
import io.github.semyonsinchenko.ladybug4j.storage.PendingWalArtifacts;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The read-only transaction over a native fixture database: one snapshot per open, refusal of
 * pending WAL artifacts with no file modified, idempotent close, and write-behavior placeholders.
 */
class ReadOnlyTransactionTest {

  private static Path fixtureCopy(Path tempDir) throws IOException {
    Path root = Path.of("").toAbsolutePath();
    while (root != null && !Files.isDirectory(root.resolve("fixtures/native-v49"))) {
      root = root.getParent();
    }
    if (root == null) {
      throw new IllegalStateException("repository root with fixtures/native-v49 not found");
    }
    Path copy = tempDir.resolve("scan-db");
    Files.copy(root.resolve("fixtures/native-v49/node-scan/scan-db/scan-db"), copy);
    return copy;
  }

  @Test
  void openAcquiresOneSnapshotAndCloseIsIdempotent(@TempDir Path tempDir) throws IOException {
    try (PageFile file = PageFile.open(fixtureCopy(tempDir))) {
      long before = file.snapshotChecks();
      ReadOnlyTransaction transaction = ReadOnlyTransaction.open(file.acquireQuerySnapshot());
      assertEquals(before + 1, file.snapshotChecks());
      Snapshot snapshot = transaction.snapshot();
      assertSame(file, ((PageFileSnapshot) snapshot.storage()).file());
      assertEquals(file.snapshotChecks(), snapshot.sequence());
      transaction.close();
      transaction.close();
      assertTrue(transaction.isClosed());
      assertThrows(IllegalStateException.class, transaction::snapshot);
      assertThrows(IllegalStateException.class, snapshot::storage);
    }
  }

  @Test
  void aPendingWalIsRefusedWithNoFileModified(@TempDir Path tempDir) throws IOException {
    Path database = fixtureCopy(tempDir);
    try (PageFile file = PageFile.open(database)) {
      Path wal = database.resolveSibling(database.getFileName() + ".wal");
      Files.write(wal, new byte[] {1, 2, 3});
      byte[] databaseBytes = Files.readAllBytes(database);
      FileTime databaseTime = Files.getLastModifiedTime(database);
      FileTime walTime = Files.getLastModifiedTime(wal);
      long checks = file.snapshotChecks();
      PendingWalArtifacts.PendingArtifactException failure =
          assertThrows(
              PendingWalArtifacts.PendingArtifactException.class,
              () -> ReadOnlyTransaction.open(file.acquireQuerySnapshot()));
      assertTrue(failure.getMessage().contains(wal.toString()), failure.getMessage());
      assertEquals(checks, file.snapshotChecks(), "no snapshot was handed out");
      assertArrayEquals(databaseBytes, Files.readAllBytes(database));
      assertEquals(databaseTime, Files.getLastModifiedTime(database));
      assertArrayEquals(new byte[] {1, 2, 3}, Files.readAllBytes(wal));
      assertEquals(walTime, Files.getLastModifiedTime(wal));
    }
  }

  @Test
  void commitAndRollbackKeepTheWritePlaceholder(@TempDir Path tempDir) throws IOException {
    try (PageFile file = PageFile.open(fixtureCopy(tempDir));
        ReadOnlyTransaction transaction = ReadOnlyTransaction.open(file.acquireQuerySnapshot())) {
      assertEquals(
          "LBJ-transaction-write-behavior",
          assertThrows(UnsupportedFeatureException.class, transaction::commit).diagnosticId());
      assertEquals(
          "LBJ-transaction-write-behavior",
          assertThrows(UnsupportedFeatureException.class, transaction::rollback).diagnosticId());
    }
  }
}
