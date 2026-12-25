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
 * The pending-artifact open guard: every artifact alone and combined refuses without mutation with
 * a people-facing diagnostic naming each path, and clean paths proceed.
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
    List<PendingWalArtifacts.PendingArtifact> before =
        PendingWalArtifacts.detect(LocalFiles.INSTANCE, db.toString());
    assertTrue(before.isEmpty());
    PendingWalArtifacts.requireClean(LocalFiles.INSTANCE, db.toString());
    assertArrayEquals(new byte[] {1, 2, 3}, Files.readAllBytes(db));
  }

  @Test
  void eachArtifactIsDetectedAloneAndItsPathNamed() throws Exception {
    Path db = database();
    List<String> suffixes = List.of(".wal", ".wal.checkpoint", ".shadow");
    List<String> classes = List.of("active-wal", "frozen-wal", "shadow");
    for (int i = 0; i < suffixes.size(); i++) {
      Path artifact = Path.of(db + suffixes.get(i));
      Files.write(artifact, new byte[0]);
      try {
        var detected = PendingWalArtifacts.detect(LocalFiles.INSTANCE, db.toString());
        assertEquals(1, detected.size());
        assertEquals(classes.get(i), detected.get(0).artifactClass());
        assertEquals(artifact.toString(), detected.get(0).location());
        String message = refusal(db);
        assertTrue(message.contains("(" + artifact + ")"), message);
        assertTrue(message.startsWith("Cannot open " + db + ": "), message);
      } finally {
        Files.delete(artifact);
      }
    }
  }

  @Test
  void combinedArtifactsAreAllNamedInDetectionOrder() throws Exception {
    Path db = database();
    Path wal = Path.of(db + ".wal");
    Path frozen = Path.of(db + ".wal.checkpoint");
    Path shadow = Path.of(db + ".shadow");
    Files.write(shadow, new byte[0]);
    Files.write(frozen, new byte[0]);
    Files.write(wal, new byte[0]);
    assertEquals(3, PendingWalArtifacts.detect(LocalFiles.INSTANCE, db.toString()).size());
    String message = refusal(db);
    assertTrue(message.contains("(" + wal + ", " + frozen + ", " + shadow + ")"), message);
  }

  @Test
  void theDiagnosticIsWrittenForPeople() throws Exception {
    Path db = database();
    Files.write(Path.of(db + ".wal"), new byte[0]);
    Files.write(Path.of(db + ".wal.checkpoint"), new byte[0]);
    Files.write(Path.of(db + ".shadow"), new byte[0]);
    String message = refusal(db);
    assertTrue(message.contains("not checkpointed"), message);
    assertTrue(message.contains("read-write"), message);
    assertTrue(message.contains("CHECKPOINT"), message);
    // Judge the wording only: the temporary paths are not under test here.
    String wording = message.replace(db.toString(), "<db>");
    for (String forbidden :
        List.of(
            "W0",
            "F0",
            "active-wal",
            "frozen-wal",
            "PendingWalArtifacts",
            "Exception",
            "change 71",
            "remove",
            "delete",
            "rename",
            "move")) {
      assertFalse(
          wording.toLowerCase().contains(forbidden.toLowerCase()), forbidden + ": " + message);
    }
  }

  @Test
  void theRefusalNeverMutatesAnyArtifact() throws Exception {
    Path db = database();
    byte[] wal = {9, 8, 7};
    Files.write(Path.of(db + ".wal"), wal);
    byte[] dbBefore = Files.readAllBytes(db);
    assertThrows(
        PendingWalArtifacts.PendingArtifactException.class,
        () -> PendingWalArtifacts.requireClean(LocalFiles.INSTANCE, db.toString()));
    assertArrayEquals(dbBefore, Files.readAllBytes(db));
    assertFalse(Files.notExists(Path.of(db + ".wal")));
    assertArrayEquals(wal, Files.readAllBytes(Path.of(db + ".wal")));
  }

  private static String refusal(Path db) {
    return assertThrows(
            PendingWalArtifacts.PendingArtifactException.class,
            () -> PendingWalArtifacts.requireClean(LocalFiles.INSTANCE, db.toString()))
        .getMessage();
  }
}
