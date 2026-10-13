package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.support.Placeholder;
import java.nio.file.Path;

/**
 * WAL replay/recovery: the deferred entry point for replaying transaction records.
 *
 * <p>Native counterpart: {@code src/include/storage/wal} replay paths. Replay stays a placeholder:
 * the path raises the stable unsupported-feature diagnostic before opening or reading any WAL or
 * database file. W0 WAL inspection without replay is a separate later stage.
 */
public final class WalReplay {

  private WalReplay() {}

  /** Rejects WAL replay with the stable diagnostic before any side effect. */
  public static void replay(Path walFile) {
    Placeholder.fail(StorageContracts.WAL_REPLAY);
  }
}
