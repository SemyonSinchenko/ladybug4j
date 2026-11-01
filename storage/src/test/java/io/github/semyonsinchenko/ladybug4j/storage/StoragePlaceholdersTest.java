package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.storage.wal.WalReplayPlan;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class StoragePlaceholdersTest {

  @Test
  void writePathFailsBeforeDurableIdAllocationOrFileAccess(@TempDir Path tempDir) {
    UnsupportedFeatureException failure =
        assertThrows(
            UnsupportedFeatureException.class,
            () -> WritePath.writeRow(1L, new Object[] {1L, "row"}, tempDir));
    assertEquals("LBJ-storage-write-path", failure.diagnosticId());
    assertTrue(listIsEmpty(tempDir));
  }

  @Test
  void checkpointApplicationFailsBeforeFileAccess(@TempDir Path tempDir) {
    UnsupportedFeatureException failure =
        assertThrows(UnsupportedFeatureException.class, () -> CheckpointApplication.apply(tempDir));
    assertEquals("LBJ-storage-checkpoint-application", failure.diagnosticId());
    assertTrue(listIsEmpty(tempDir));
  }

  @Test
  void everyWalReplayerPlaceholderFailsBeforeOpeningAnyPath(@TempDir Path tempDir) {
    Path walFile = tempDir.resolve("db.wal");
    Path shadowFile = tempDir.resolve("db.shadow");
    Path databaseFile = tempDir.resolve("db");
    var plan =
        WalReplayPlan.of(
            new io.github.semyonsinchenko.ladybug4j.storage.wal.WalInspector.Report(
                0,
                null,
                java.util.List.of(),
                0,
                0,
                io.github.semyonsinchenko.ladybug4j.storage.wal.WalInspector.CheckpointStatus.NONE,
                java.util.List.of(),
                -1,
                io.github.semyonsinchenko.ladybug4j.storage.wal.WalInspector.SuffixClass.CLEAN,
                -1,
                0,
                java.util.List.of()));
    assertThrows(
        UnsupportedFeatureException.class,
        () -> io.github.semyonsinchenko.ladybug4j.storage.wal.WalReplayer.replay(walFile));
    assertThrows(
        UnsupportedFeatureException.class,
        () -> io.github.semyonsinchenko.ladybug4j.storage.wal.WalReplayer.replay(plan, walFile));
    assertThrows(
        UnsupportedFeatureException.class,
        () -> io.github.semyonsinchenko.ladybug4j.storage.wal.WalReplayer.parseShadow(shadowFile));
    assertThrows(
        UnsupportedFeatureException.class,
        () -> io.github.semyonsinchenko.ladybug4j.storage.wal.WalReplayer.applyShadow(shadowFile));
    assertThrows(
        UnsupportedFeatureException.class,
        () ->
            io.github.semyonsinchenko.ladybug4j.storage.wal.WalReplayer.cleanupCheckpoint(
                databaseFile));
    assertEquals("LBJ-storage-wal-replay", lastDiagnostic(walFile));
    assertFalse(Files.exists(walFile));
    assertFalse(Files.exists(shadowFile));
    assertFalse(Files.exists(databaseFile));
    assertTrue(listIsEmpty(tempDir));
  }

  private static String lastDiagnostic(Path probe) {
    // Every placeholder raises the same stable diagnostic; assert it via one more invocation.
    UnsupportedFeatureException failure =
        assertThrows(
            UnsupportedFeatureException.class,
            () -> io.github.semyonsinchenko.ladybug4j.storage.wal.WalReplayer.replay(probe));
    return failure.diagnosticId();
  }

  @Test
  void spillingFailsBeforeCreatingAnyFile(@TempDir Path tempDir) {
    UnsupportedFeatureException failure =
        assertThrows(UnsupportedFeatureException.class, () -> Spilling.spill(tempDir));
    assertEquals("LBJ-storage-spilling", failure.diagnosticId());
    assertTrue(listIsEmpty(tempDir));
  }

  private static boolean listIsEmpty(Path dir) {
    try (var files = Files.list(dir)) {
      return files.toList().isEmpty();
    } catch (java.io.IOException e) {
      throw new IllegalStateException(e);
    }
  }
}
