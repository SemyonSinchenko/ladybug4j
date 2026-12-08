package io.github.semyonsinchenko.ladybug4j.common.spill;

import java.nio.file.Path;

/**
 * Where and how much a database may spill. Without a directory spilling is off: no consumer
 * registers, no grant is enforced, and nothing is written outside the database's own files. The
 * quota bounds the bytes of all spill files of the database at any instant; 0 means no quota beyond
 * the file system's usable space.
 *
 * @param directory the spill directory, or {@code null} for spilling off
 * @param quotaBytes the spill quota in bytes; 0 for no quota
 */
public record SpillOptions(Path directory, long quotaBytes) {

  /** Spilling off. */
  public static final SpillOptions OFF = new SpillOptions(null, 0);

  public SpillOptions {
    if (quotaBytes < 0) {
      throw new IllegalArgumentException("negative spill quota: " + quotaBytes);
    }
    if (directory == null && quotaBytes != 0) {
      throw new IllegalArgumentException("a spill quota needs a spill directory");
    }
  }

  /** Whether a spill directory is configured. */
  public boolean enabled() {
    return directory != null;
  }
}
