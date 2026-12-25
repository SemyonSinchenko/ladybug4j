package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ByteSourceProvider;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * The pending-artifact guard of normal database open ({@code src/storage/storage_utils.h} path
 * helpers and the native replay entry): derives the exact Ladybug {@code v0.22.1} sibling paths of
 * a database file - the active WAL {@code <db>.wal}, the frozen checkpoint WAL {@code
 * <db>.wal.checkpoint}, and the shadow file {@code <db>.shadow} - and refuses before any decoded
 * content is exposed when any of them exists, through the database's byte source. The check only
 * tests existence; it never opens, reads, or modifies an artifact. The storage-layer inspection
 * facade calls it beside the native open boundary; {@code wal inspect} bypasses exactly this guard
 * by opening one explicitly selected artifact.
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

  /** One detected pending artifact: its class and sibling location. */
  public record PendingArtifact(String artifactClass, String location) {}

  /**
   * The three sibling locations of one database file and the byte source that tests them, derived
   * once, so a read-snapshot acquisition builds no location string.
   */
  public record Siblings(
      ByteSourceProvider bytes,
      String databaseFile,
      String activeWal,
      String frozenWal,
      String shadow) {}

  /** The sibling locations of {@code databaseFile} in {@code bytes}. */
  public static Siblings siblings(ByteSourceProvider bytes, String databaseFile) {
    return new Siblings(
        bytes,
        databaseFile,
        databaseFile + ".wal",
        databaseFile + ".wal.checkpoint",
        databaseFile + ".shadow");
  }

  /** Returns every pending artifact present beside {@code databaseFile}, in class order. */
  public static List<PendingArtifact> detect(ByteSourceProvider bytes, String databaseFile) {
    return detect(siblings(bytes, databaseFile));
  }

  private static List<PendingArtifact> detect(Siblings siblings) {
    List<PendingArtifact> detected = new ArrayList<>(3);
    addIfPresent(detected, siblings.bytes(), "active-wal", siblings.activeWal());
    addIfPresent(detected, siblings.bytes(), "frozen-wal", siblings.frozenWal());
    addIfPresent(detected, siblings.bytes(), "shadow", siblings.shadow());
    return List.copyOf(detected);
  }

  /**
   * Requires a clean database path for normal open and read-snapshot acquisition. Throws {@link
   * PendingArtifactException} naming every detected artifact path when any sibling artifact exists;
   * otherwise returns normally so open can proceed to the next boundary.
   */
  public static void requireClean(ByteSourceProvider bytes, String databaseFile) {
    requireClean(siblings(bytes, databaseFile));
  }

  /** {@link #requireClean(ByteSourceProvider, String)} over sibling locations derived once. */
  public static void requireClean(Siblings siblings) {
    ByteSourceProvider bytes = siblings.bytes();
    if (!exists(bytes, siblings.activeWal())
        && !exists(bytes, siblings.frozenWal())
        && !exists(bytes, siblings.shadow())) {
      return;
    }
    String databaseFile = siblings.databaseFile();
    List<PendingArtifact> detected = detect(siblings);
    if (detected.isEmpty()) {
      return;
    }
    StringBuilder paths = new StringBuilder();
    for (int i = 0; i < detected.size(); i++) {
      if (i > 0) {
        paths.append(", ");
      }
      paths.append(detected.get(i).location());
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
      List<PendingArtifact> detected,
      ByteSourceProvider bytes,
      String artifactClass,
      String location) {
    if (exists(bytes, location)) {
      detected.add(new PendingArtifact(artifactClass, location));
    }
  }

  private static boolean exists(ByteSourceProvider bytes, String location) {
    try {
      return bytes.exists(location);
    } catch (IOException failure) {
      throw new FormatException("cannot test whether " + location + " exists", failure);
    }
  }

  /** The deterministic pending-artifact refusal raised by {@link #requireClean}. */
  public static final class PendingArtifactException extends RuntimeException {
    public PendingArtifactException(String message) {
      super(message);
    }
  }
}
