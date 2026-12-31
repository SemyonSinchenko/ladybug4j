package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.common.spill.SpillOptions;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * The directory a database may write outside its own files, the disk quota of its spill files, and
 * whether code generation stage profiles are kept there. Without a directory nothing is written
 * outside the database's files: spilling is off and stage profiles are neither read from nor
 * written to disk. Stage profiles are opt-in: they let a later process request a known stage's
 * compilation at its first execution, which on cold short statements costs more than it saves.
 *
 * <p>Layout, created on demand: {@code spill/} holds the spill manager's owner directories, {@code
 * stage-profiles/} the code generation stage profiles. The spill quota counts files under {@code
 * spill/} only.
 *
 * @param directory the work directory, or {@code null} for none
 * @param maxSpillBytes the spill quota in bytes; {@code 0} for no quota beyond the file system's
 *     usable space; needs a directory
 * @param keepStageProfiles whether stage profiles are read from and written under {@code
 *     stage-profiles/}; off by default; needs a directory
 */
public record WorkDirectory(Path directory, long maxSpillBytes, boolean keepStageProfiles) {

  /** No work directory: spilling off, no stage profile on disk. */
  public static final WorkDirectory NONE = new WorkDirectory(null, 0);

  /** The subdirectory of spill files. */
  static final String SPILL = "spill";

  /** The subdirectory of code generation stage profiles. */
  static final String STAGE_PROFILES = "stage-profiles";

  public WorkDirectory {
    if (maxSpillBytes < 0) {
      throw new IllegalArgumentException("negative spill quota: " + maxSpillBytes);
    }
    if (directory == null && maxSpillBytes != 0) {
      throw new IllegalArgumentException("a spill quota needs a work directory");
    }
    if (directory == null && keepStageProfiles) {
      throw new IllegalArgumentException("stage profiles need a work directory");
    }
  }

  /** A work directory, or none for {@code null}, that keeps no stage profiles. */
  public WorkDirectory(Path directory, long maxSpillBytes) {
    this(directory, maxSpillBytes, false);
  }

  /** This work directory, keeping stage profiles or not. */
  public WorkDirectory withStageProfiles(boolean keep) {
    return new WorkDirectory(directory, maxSpillBytes, keep);
  }

  /** Whether a work directory is configured. */
  public boolean enabled() {
    return directory != null;
  }

  /** The spill options under this directory; spilling off without one. */
  public SpillOptions spill() {
    return directory == null
        ? SpillOptions.OFF
        : new SpillOptions(directory.resolve(SPILL), maxSpillBytes);
  }

  /**
   * The stage-profile directory under this directory, or {@code null} without one or when stage
   * profiles are not kept.
   */
  public Path stageProfileDirectory() {
    return keepStageProfiles ? directory.resolve(STAGE_PROFILES) : null;
  }

  /**
   * Checks the configured directory and creates it when missing; does nothing without one.
   *
   * @throws InvalidWorkDirectoryException if the directory names a regular file or cannot be
   *     created or written
   */
  void prepare() {
    if (directory == null) {
      return;
    }
    Path root = directory.toAbsolutePath().normalize();
    if (Files.exists(root) && !Files.isDirectory(root)) {
      throw new InvalidWorkDirectoryException("work directory " + root + " is not a directory");
    }
    try {
      Files.createDirectories(root);
    } catch (IOException failure) {
      throw new InvalidWorkDirectoryException(
          "work directory " + root + " cannot be created: " + failure);
    }
    if (!Files.isWritable(root)) {
      throw new InvalidWorkDirectoryException("work directory " + root + " is not writable");
    }
  }

  /** A configured work directory that is not a usable directory; thrown before any file opens. */
  public static final class InvalidWorkDirectoryException extends IllegalArgumentException {
    InvalidWorkDirectoryException(String message) {
      super(message);
    }
  }
}
