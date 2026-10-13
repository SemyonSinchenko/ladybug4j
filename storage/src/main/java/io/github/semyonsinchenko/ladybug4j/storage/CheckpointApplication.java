package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.support.Placeholder;
import java.nio.file.Path;

/**
 * Checkpoint application: the deferred entry point for folding WAL state into durable files.
 *
 * <p>Native counterpart: {@code src/include/storage/checkpointer.h}. Application stays a
 * placeholder: the path raises the stable unsupported-feature diagnostic before touching any
 * database, WAL, or shadow file.
 */
public final class CheckpointApplication {

  private CheckpointApplication() {}

  /** Rejects checkpoint application with the stable diagnostic before any side effect. */
  public static void apply(Path databaseDirectory) {
    Placeholder.fail(StorageContracts.CHECKPOINT_APPLICATION);
  }
}
