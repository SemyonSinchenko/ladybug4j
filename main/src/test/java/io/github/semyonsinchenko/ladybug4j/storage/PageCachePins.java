package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.storage.model.ScanMetrics;

/** Test access to raw page-cache pins from {@code main} tests, which sit in another package. */
public final class PageCachePins {

  private PageCachePins() {}

  /** Pins page {@code pageIdx} of {@code cache}, reading it on a miss. */
  public static void pin(BufferManager cache, int pageIdx) {
    cache.pin(pageIdx, new ScanMetrics());
  }

  /** Releases one pin of page {@code pageIdx}. */
  public static void unpin(BufferManager cache, int pageIdx) {
    cache.unpin(pageIdx);
  }
}
