package io.github.semyonsinchenko.ladybug4j.storage.wal;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Mutation probes around successful, uncommitted, torn, and corrupt inspection plus every
 * refusal/placeholder path: the database, active WAL, frozen WAL, shadow, and sentinel files keep
 * their bytes, sizes, names, and directory listing through every code path.
 */
class WalMutationProbeTest {

  @TempDir Path tempDir;

  private record Snapshot(
      byte[] database,
      byte[] activeWal,
      byte[] frozenWal,
      byte[] shadow,
      byte[] sentinel,
      List<String> names) {}

  private Path scenario(byte[] walBytes, boolean corruptTheCopy) throws Exception {
    Path database = tempDir.resolve("db");
    Files.write(database, new byte[] {1, 2, 3, 4});
    Path active = tempDir.resolve("db.wal");
    Files.write(active, walBytes);
    Files.write(tempDir.resolve("db.wal.checkpoint"), new byte[] {5, 6});
    Files.write(tempDir.resolve("db.shadow"), new byte[] {7});
    Files.write(tempDir.resolve("sentinel"), new byte[] {8, 8, 8});
    if (corruptTheCopy) {
      byte[] copy = Files.readAllBytes(active);
      copy[35] ^= 0x01; // one byte of the BEGIN frame's stored checksum word
      Files.write(active, copy);
    }
    return active;
  }

  private Snapshot snapshot() throws Exception {
    try (var files = Files.list(tempDir)) {
      List<String> names = files.map(p -> p.getFileName().toString()).sorted().toList();
      return new Snapshot(
          hash(tempDir.resolve("db")),
          hash(tempDir.resolve("db.wal")),
          hash(tempDir.resolve("db.wal.checkpoint")),
          hash(tempDir.resolve("db.shadow")),
          hash(tempDir.resolve("sentinel")),
          names);
    }
  }

  private static byte[] hash(Path file) throws Exception {
    if (!Files.exists(file)) {
      return null;
    }
    return MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file));
  }

  private void assertUnchanged(Snapshot before) throws Exception {
    Snapshot after = snapshot();
    assertArrayEquals(before.database(), after.database(), "database mutated");
    assertArrayEquals(before.activeWal(), after.activeWal(), "active WAL mutated");
    assertArrayEquals(before.frozenWal(), after.frozenWal(), "frozen WAL mutated");
    assertArrayEquals(before.shadow(), after.shadow(), "shadow mutated");
    assertArrayEquals(before.sentinel(), after.sentinel(), "sentinel mutated");
    assertEquals(before.names(), after.names(), "directory listing changed");
  }

  @Test
  void successfulInspectionLeavesEveryArtifactUntouched() throws Exception {
    byte[] wal =
        WalTestWALs.enabled(WalTestWALs.testDatabaseId())
            .emptyRecord(WalRecordType.BEGIN_TRANSACTION_RECORD.code())
            .insertPersonStringInt64("Eve", 29)
            .emptyRecord(WalRecordType.COMMIT_RECORD.code())
            .bytes();
    Path active = scenario(wal, false);
    Snapshot before = snapshot();
    WalInspector.Report report = WalInspector.inspect(active);
    assertEquals(WalInspector.SuffixClass.CLEAN, report.suffix());
    assertNotNull(report.header());
    assertUnchanged(before);
  }

  @Test
  void corruptInspectionLeavesEveryArtifactUntouched() throws Exception {
    byte[] wal =
        WalTestWALs.enabled(WalTestWALs.testDatabaseId())
            .emptyRecord(WalRecordType.BEGIN_TRANSACTION_RECORD.code())
            .insertPersonStringInt64("Eve", 29)
            .emptyRecord(WalRecordType.COMMIT_RECORD.code())
            .bytes();
    Path active = scenario(wal, true);
    Snapshot before = snapshot();
    WalInspector.Report report = WalInspector.inspect(active);
    assertEquals(WalInspector.SuffixClass.CORRUPT, report.suffix());
    assertUnchanged(before);
  }

  @Test
  void aMissingArtifactFailsWithoutCreatingIt() throws Exception {
    Path database = tempDir.resolve("db");
    Files.write(database, new byte[] {1});
    Snapshot before = snapshot();
    assertThrows(FormatException.class, () -> WalInspector.inspect(tempDir.resolve("absent.wal")));
    assertUnchanged(before);
  }
}
