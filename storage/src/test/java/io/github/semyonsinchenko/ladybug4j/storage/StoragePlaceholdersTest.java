package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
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
  void walReplayFailsBeforeOpeningAnyFile(@TempDir Path tempDir) {
    Path walFile = tempDir.resolve("db.wal");
    UnsupportedFeatureException failure =
        assertThrows(UnsupportedFeatureException.class, () -> WalReplay.replay(walFile));
    assertEquals("LBJ-storage-wal-replay", failure.diagnosticId());
    assertFalse(Files.exists(walFile));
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
