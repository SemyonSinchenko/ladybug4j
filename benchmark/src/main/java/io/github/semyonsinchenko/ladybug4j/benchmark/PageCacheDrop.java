package io.github.semyonsinchenko.ladybug4j.benchmark;

import java.io.IOException;
import java.nio.file.Path;

/**
 * The page-cache drop of {@code --drop-page-cache} (change 150-0, design D3): {@code sync}, then
 * {@code 3} written to {@code dropCaches}, directly or through {@code sudo -n tee} when {@code
 * sudo} is true. The controller probes once before any fork and drops again before every fork.
 *
 * @param dropCaches the kernel's drop file; tests pass a file of their own
 * @param sudo whether a refused direct write falls back to {@code sudo -n tee}
 */
record PageCacheDrop(Path dropCaches, boolean sudo) {

  /** The drop of the running system. */
  static final PageCacheDrop SYSTEM = new PageCacheDrop(Path.of("/proc/sys/vm/drop_caches"), true);

  /**
   * Drops the cache once, as the check before any fork.
   *
   * @throws IllegalArgumentException naming {@code --drop-page-cache} when the cache cannot be
   *     dropped
   */
  void probe() {
    try {
      drop();
    } catch (IOException refused) {
      throw new IllegalArgumentException(
          "--drop-page-cache: the page cache cannot be dropped ("
              + refused.getMessage()
              + "); it needs root or sudo without a password");
    }
  }

  /** Syncs and drops the cache before one fork. */
  void drop() throws IOException {
    ProcessWorkerLauncher.dropPageCache(dropCaches, sudo);
  }
}
