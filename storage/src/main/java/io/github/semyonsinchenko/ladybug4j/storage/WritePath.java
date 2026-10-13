package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.support.Placeholder;
import java.nio.file.Path;

/**
 * The storage-layer write path: the deferred entry point for durable row mutations.
 *
 * <p>Native counterpart: the local storage and WAL record surfaces of {@code src/storage}. The path
 * raises the stable unsupported-feature diagnostic before any durable identifier is allocated, any
 * file is accessed or mutated, or any partial state is published.
 */
public final class WritePath {

  private WritePath() {}

  /** Rejects a row write with the stable diagnostic before any side effect. */
  public static void writeRow(long tableId, Object[] values, Path databaseDirectory) {
    Placeholder.fail(
        StorageContracts.WRITE_PATH, "row write rejected before any side effect: table " + tableId);
  }
}
