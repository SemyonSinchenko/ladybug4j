package io.github.semyonsinchenko.ladybug4j.storage;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * The pending-artifact guard of normal database open ({@code src/storage/storage_utils.h} path
 * helpers and the native replay entry): derives the exact Ladybug {@code v0.22.1} sibling paths of
 * a database file - the active WAL {@code <db>.wal}, the frozen checkpoint WAL {@code
 * <db>.wal.checkpoint}, and the shadow file {@code <db>.shadow} - and refuses before any decoded
 * content is exposed when any of them exists. The check only tests existence; it never opens,
 * reads, or modifies an artifact. The storage-layer inspection facade calls it beside the native
 * open boundary; {@code wal inspect} bypasses exactly this guard by opening one explicitly selected
 * artifact.
 *
 * <p>Ladybug4j does not replay a WAL and reads only checkpointed databases, so a clean open must
 * not proceed with pending artifacts. The refusal message is written for people: it names the path
 * of every detected artifact at once, in {@link #detect} order, and gives the checkpoint
 * remediation (one read-write open and close with Ladybug, or {@code CHECKPOINT}). It never
 * suggests deleting an artifact: native {@code v0.22.1} keeps committed changes in them. Normal
 * open and every read-snapshot acquisition share this one builder, so their texts are identical.
 *
 * <p>Lifetime: stateless gate ({@code IMMUTABLE_PLAN}).
 */
public final class PendingWalArtifacts {

  private PendingWalArtifacts() {}

  /** One detected pending artifact: its class and sibling path. */
  public record PendingArtifact(String artifactClass, Path path) {}

  /**
   * The three sibling paths of one database file, derived once, so a read-snapshot acquisition
   * builds no path string (change 131.1).
   */
  public record Siblings(Path databaseFile, Path activeWal, Path frozenWal, Path shadow) {}

  /** The sibling paths of {@code databaseFile}. */
  public static Siblings siblings(Path databaseFile) {
    return new Siblings(
        databaseFile,
        Path.of(databaseFile + ".wal"),
        Path.of(databaseFile + ".wal.checkpoint"),
        Path.of(databaseFile + ".shadow"));
  }

  /** Returns every pending artifact present beside {@code databaseFile}, in class order. */
  public static List<PendingArtifact> detect(Path databaseFile) {
    return detect(siblings(databaseFile));
  }

  private static List<PendingArtifact> detect(Siblings siblings) {
    List<PendingArtifact> detected = new ArrayList<>(3);
    addIfPresent(detected, "active-wal", siblings.activeWal());
    addIfPresent(detected, "frozen-wal", siblings.frozenWal());
    addIfPresent(detected, "shadow", siblings.shadow());
    return List.copyOf(detected);
  }

  /**
   * Requires a clean database path for normal open and read-snapshot acquisition. Throws {@link
   * PendingArtifactException} naming every detected artifact path when any sibling artifact exists;
   * otherwise returns normally so open can proceed to the next boundary.
   */
  public static void requireClean(Path databaseFile) {
    requireClean(siblings(databaseFile));
  }

  /** {@link #requireClean(Path)} over sibling paths derived once. */
  public static void requireClean(Siblings siblings) {
    if (!Files.exists(siblings.activeWal())
        && !Files.exists(siblings.frozenWal())
        && !Files.exists(siblings.shadow())) {
      return;
    }
    Path databaseFile = siblings.databaseFile();
    List<PendingArtifact> detected = detect(siblings);
    if (detected.isEmpty()) {
      return;
    }
    StringBuilder paths = new StringBuilder();
    for (int i = 0; i < detected.size(); i++) {
      if (i > 0) {
        paths.append(", ");
      }
      paths.append(detected.get(i).path());
    }
    throw new PendingArtifactException(
        "Cannot open "
            + databaseFile
            + ": it has changes that are not checkpointed yet ("
            + paths
            + "). Ladybug4j reads only checkpointed databases. Open the database once with"
            + " Ladybug in read-write mode and close it, or run CHECKPOINT in Ladybug, then try"
            + " again.");
  }

  private static void addIfPresent(
      List<PendingArtifact> detected, String artifactClass, Path path) {
    if (Files.exists(path)) {
      detected.add(new PendingArtifact(artifactClass, path));
    }
  }

  /** The deterministic pending-artifact refusal raised by {@link #requireClean}. */
  public static final class PendingArtifactException extends RuntimeException {
    public PendingArtifactException(String message) {
      super(message);
    }
  }
}
