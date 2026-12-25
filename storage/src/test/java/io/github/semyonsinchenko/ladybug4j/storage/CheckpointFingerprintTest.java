package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.storage.CheckpointFingerprint.DatabaseChangedException;
import io.github.semyonsinchenko.ladybug4j.storage.CheckpointFingerprint.DatabaseChangedException.Component;
import io.github.semyonsinchenko.ladybug4j.storage.spi.SourceVersion;
import java.util.EnumSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Component diffing, the racy window, and the diagnostic text of a changed database file. */
class CheckpointFingerprintTest {

  private static final SourceVersion BASE =
      new SourceVersion("dev1:ino7", 81920, 1_700_000_000_123_456_789L);

  @Test
  void anEqualFingerprintHasNoDifferences() {
    SourceVersion same = new SourceVersion("dev1:ino7", 81920, 1_700_000_000_123_456_789L);
    assertEquals(BASE, same);
    assertTrue(CheckpointFingerprint.differences(BASE, same).isEmpty());
  }

  @Test
  void eachSingleComponentChangeIsNamedAlone() {
    assertEquals(
        EnumSet.of(Component.IDENTITY),
        CheckpointFingerprint.differences(
            BASE, new SourceVersion("dev1:ino8", 81920, BASE.modifiedNanos())));
    assertEquals(
        EnumSet.of(Component.SIZE),
        CheckpointFingerprint.differences(
            BASE, new SourceVersion("dev1:ino7", 86016, BASE.modifiedNanos())));
    assertEquals(
        EnumSet.of(Component.MODIFIED_TIME),
        CheckpointFingerprint.differences(
            BASE, new SourceVersion("dev1:ino7", 81920, BASE.modifiedNanos() + 1)));
  }

  @Test
  void severalChangedComponentsAreNamedTogether() {
    assertEquals(
        EnumSet.of(Component.IDENTITY, Component.SIZE, Component.MODIFIED_TIME),
        CheckpointFingerprint.differences(BASE, new SourceVersion(null, 0, 0)));
  }

  @Test
  void theMessageNamesTheDiagnosticThePathAndEveryComponentInOrder() {
    DatabaseChangedException changed =
        new DatabaseChangedException(
            "/data/db", EnumSet.of(Component.HEADER, Component.MODIFIED_TIME));
    assertEquals(
        "LBJ-storage-database-changed: database file /data/db changed since it was opened "
            + "(changed: modified time, header); results would mix checkpoints, so reopen the "
            + "database",
        changed.getMessage());
    assertEquals(DatabaseChangedException.DIAGNOSTIC, changed.diagnosticId());
    assertEquals(Set.of(Component.HEADER, Component.MODIFIED_TIME), changed.components());
    assertTrue(changed.firstDetection());
    DatabaseChangedException again = changed.repeated();
    assertFalse(again.firstDetection());
    assertEquals(changed.components(), again.components());
    assertTrue(again.getMessage().contains("changed earlier and is stale"), again.getMessage());
    assertTrue(again.getMessage().contains("(changed: modified time, header)"));
  }

  @Test
  void theRacyWindowWidensForWholeSecondModificationTimes() {
    assertEquals(100_000_000L, CheckpointFingerprint.racyWindowNanos(1_700_000_000_000_000_001L));
    assertEquals(2_000_000_000L, CheckpointFingerprint.racyWindowNanos(1_700_000_000_000_000_000L));
  }
}
