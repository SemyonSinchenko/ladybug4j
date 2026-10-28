package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.CapabilityLevel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * The pending-artifact guard of normal database open ({@code src/storage/storage_utils.h} path
 * helpers and the native replay entry): derives the exact Ladybug {@code v0.21.1} sibling paths of
 * a database file - the active WAL {@code <db>.wal}, the frozen checkpoint WAL {@code
 * <db>.wal.checkpoint}, and the shadow file {@code <db>.shadow} - and refuses before any decoded
 * content is exposed when any of them exists. The check only tests existence; it never opens,
 * reads, or modifies an artifact. The storage-layer inspection facade calls it beside the native
 * open boundary; {@code wal inspect} bypasses exactly this guard by opening one explicitly selected
 * artifact.
 *
 * <p>The refusal is deliberately a non-recovery diagnostic: W0 read-only inspection does not
 * replay, so a clean open must not proceed with pending artifacts, and the diagnostic names every
 * detected class at once. Read-only WAL inspection via {@code wal inspect} bypasses exactly this
 * guard by opening one explicitly selected artifact.
 *
 * <p>Lifetime: stateless gate ({@code IMMUTABLE_PLAN}).
 */
public final class PendingWalArtifacts {

  private PendingWalArtifacts() {}

  /** One detected pending artifact: its class and sibling path. */
  public record PendingArtifact(String artifactClass, Path path) {}

  /** Returns every pending artifact present beside {@code databaseFile}, in class order. */
  public static List<PendingArtifact> detect(Path databaseFile) {
    List<PendingArtifact> detected = new ArrayList<>(3);
    addIfPresent(detected, "active-wal", Path.of(databaseFile + ".wal"));
    addIfPresent(detected, "frozen-wal", Path.of(databaseFile + ".wal.checkpoint"));
    addIfPresent(detected, "shadow", Path.of(databaseFile + ".shadow"));
    return List.copyOf(detected);
  }

  /**
   * Requires a clean database path for normal open. Throws {@link PendingArtifactException} naming
   * every detected artifact class when any sibling artifact exists; otherwise returns normally so
   * open can proceed to the next boundary.
   */
  public static void requireClean(Path databaseFile) {
    List<PendingArtifact> detected = detect(databaseFile);
    if (detected.isEmpty()) {
      return;
    }
    StringBuilder names = new StringBuilder();
    for (int i = 0; i < detected.size(); i++) {
      if (i > 0) {
        names.append(", ");
      }
      names.append(detected.get(i).artifactClass()).append(" at ").append(detected.get(i).path());
    }
    throw new PendingArtifactException(
        "database "
            + databaseFile
            + " has pending write-ahead artifacts ("
            + names
            + "); normal open refuses because "
            + CapabilityLevel.W0.publishedName()
            + " read-only inspection does not replay or recover. "
            + "Inspect the artifacts read-only instead, or remove them after confirming native "
            + "recovery is not needed.");
  }

  private static void addIfPresent(
      List<PendingArtifact> detected, String artifactClass, Path path) {
    if (Files.exists(path)) {
      detected.add(new PendingArtifact(artifactClass, path));
    }
  }

  /** The deterministic non-recovery refusal raised by {@link #requireClean}. */
  public static final class PendingArtifactException extends RuntimeException {
    public PendingArtifactException(String message) {
      super(message);
    }
  }
}
