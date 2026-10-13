package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.common.support.Placeholder;
import java.nio.file.Path;

/**
 * The API-surface write path: the deferred entry point for all mutations.
 *
 * <p>Native counterpart: the write surface of {@code src/include/main/connection.h} and {@code
 * src/main}. Writes stay placeholders until a later proposal implements them. The path raises the
 * stable unsupported-feature diagnostic before any durable identifier is allocated, any file is
 * accessed or mutated, or any partial state is published; it never returns fabricated results.
 */
public final class WritePath {

  private WritePath() {}

  /** Rejects a write statement with the stable diagnostic before any side effect. */
  public static void write(String statement, Path databaseDirectory) {
    Placeholder.fail(
        MainContracts.WRITE_PATH, "statement rejected before any side effect: " + statement);
  }
}
