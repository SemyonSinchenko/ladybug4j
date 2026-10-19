package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The pending-artifact open guard: every artifact class alone and combined refuses without
 * mutation, and clean paths proceed.
 */
class PendingWalArtifactsTest {

  @TempDir Path tempDir;

  private Path database() throws Exception {
    Path db = tempDir.resolve("db");
    Files.write(db, new byte[] {1, 2, 3});
    return db;
  }

  @Test
  void aCleanPathIsAcceptedWithoutSideEffects() throws Exception {
    Path db = database();
    List<PendingWalArtifacts.PendingArtifact> before = PendingWalArtifacts.detect(db);
    assertTrue(before.isEmpty());
    PendingWalArtifacts.requireClean(db);
    assertArrayEquals(new byte[] {1, 2, 3}, Files.readAllBytes(db));
  }

  @Test
  void eachArtifactClassIsDetectedAlone() throws Exception {
    Path db = database();
    Files.write(Path.of(db + ".wal"), new byte[0]);
    var detected = PendingWalArtifacts.detect(db);
    assertEquals(1, detected.size());
    assertEquals("active-wal", detected.get(0).artifactClass());
    var failure =
        assertThrows(
            PendingWalArtifacts.PendingArtifactException.class,
            () -> PendingWalArtifacts.requireClean(db));
    assertTrue(failure.getMessage().contains("active-wal"));
    assertTrue(failure.getMessage().contains("does not replay"));
    assertTrue(failure.getMessage().contains(db.toString()));

    Files.delete(Path.of(db + ".wal"));
    Files.write(Path.of(db + ".wal.checkpoint"), new byte[0]);
    detected = PendingWalArtifacts.detect(db);
    assertEquals("frozen-wal", detected.get(0).artifactClass());

    Files.delete(Path.of(db + ".wal.checkpoint"));
    Files.write(Path.of(db + ".shadow"), new byte[0]);
    detected = PendingWalArtifacts.detect(db);
    assertEquals("shadow", detected.get(0).artifactClass());
  }

  @Test
  void combinedArtifactsAreAllNamedInOneDiagnostic() throws Exception {
    Path db = database();
    Files.write(Path.of(db + ".wal"), new byte[0]);
    Files.write(Path.of(db + ".wal.checkpoint"), new byte[0]);
    Files.write(Path.of(db + ".shadow"), new byte[0]);
    var detected = PendingWalArtifacts.detect(db);
    assertEquals(3, detected.size());
    var failure =
        assertThrows(
            PendingWalArtifacts.PendingArtifactException.class,
            () -> PendingWalArtifacts.requireClean(db));
    assertTrue(failure.getMessage().contains("active-wal"));
    assertTrue(failure.getMessage().contains("frozen-wal"));
    assertTrue(failure.getMessage().contains("shadow"));
  }

  @Test
  void theRefusalNeverMutatesAnyArtifact() throws Exception {
    Path db = database();
    byte[] wal = {9, 8, 7};
    Files.write(Path.of(db + ".wal"), wal);
    byte[] dbBefore = Files.readAllBytes(db);
    assertThrows(
        PendingWalArtifacts.PendingArtifactException.class,
        () -> PendingWalArtifacts.requireClean(db));
    assertArrayEquals(dbBefore, Files.readAllBytes(db));
    assertFalse(Files.notExists(Path.of(db + ".wal")));
    assertArrayEquals(wal, Files.readAllBytes(Path.of(db + ".wal")));
  }
}
