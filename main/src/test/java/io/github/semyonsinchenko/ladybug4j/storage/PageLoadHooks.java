package io.github.semyonsinchenko.ladybug4j.storage;

import java.util.function.IntConsumer;

/**
 * Test access to the page-cache load hook from {@code main} tests, which sit in another package.
 */
public final class PageLoadHooks {

  private PageLoadHooks() {}

  /** Runs {@code hook} on the loading thread before every page miss of {@code cache} reads. */
  public static void install(BufferManager cache, IntConsumer hook) {
    cache.loadHook = hook;
  }

  /** Removes the hook. */
  public static void clear(BufferManager cache) {
    cache.loadHook = null;
  }
}
