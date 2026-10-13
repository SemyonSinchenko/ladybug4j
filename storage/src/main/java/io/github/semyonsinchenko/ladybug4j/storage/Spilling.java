package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.support.Placeholder;
import java.nio.file.Path;

/**
 * Out-of-core spilling: the deferred entry point for worker-local temporary spill files.
 *
 * <p>Native counterpart: the buffer-manager out-of-core paths of {@code src/storage}. Spilling
 * stays a placeholder: the path raises the stable unsupported-feature diagnostic before creating
 * any file.
 */
public final class Spilling {

  private Spilling() {}

  /** Rejects a spilling request with the stable diagnostic before any side effect. */
  public static void spill(Path spillDirectory) {
    Placeholder.fail(StorageContracts.SPILLING);
  }
}
