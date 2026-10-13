package io.github.semyonsinchenko.ladybug4j.storage.wal;

import static io.github.semyonsinchenko.ladybug4j.storage.StorageContracts.WAL_REPLAY;

import io.github.semyonsinchenko.ladybug4j.common.support.Placeholder;
import java.nio.file.Path;

/**
 * The native-shaped WAL replay contract ({@code src/include/storage/wal/wal_replayer.h}): replay,
 * shadow parsing and application, checkpoint cleanup, and every durable mutation stay
 * side-effect-free placeholders. Each callable path raises the stable unsupported-feature
 * diagnostic before opening a path, consuming a plan, allocating a durable ID, or changing any
 * artifact. W0 inspection ({@link WalInspector}) is the supported surface and never calls this
 * class.
 *
 * <p>Lifetime: stateless placeholder ({@code IMMUTABLE_PLAN}).
 */
public final class WalReplayer {

  private WalReplayer() {}

  /** Rejects WAL replay with the stable diagnostic before any side effect. */
  public static void replay(Path walFile) {
    Placeholder.fail(WAL_REPLAY);
  }

  /** Rejects plan-driven replay with the stable diagnostic before the plan is consumed. */
  public static void replay(WalReplayPlan plan, Path walFile) {
    Placeholder.fail(WAL_REPLAY);
  }

  /** Rejects shadow-file parsing with the stable diagnostic before the path is opened. */
  public static void parseShadow(Path shadowFile) {
    Placeholder.fail(WAL_REPLAY);
  }

  /** Rejects shadow-page application with the stable diagnostic before the path is opened. */
  public static void applyShadow(Path shadowFile) {
    Placeholder.fail(WAL_REPLAY);
  }

  /** Rejects checkpoint cleanup with the stable diagnostic before any artifact changes. */
  public static void cleanupCheckpoint(Path databaseFile) {
    Placeholder.fail(WAL_REPLAY);
  }
}
