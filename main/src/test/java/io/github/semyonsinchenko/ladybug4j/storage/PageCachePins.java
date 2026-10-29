package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;

/** Test access to raw page-cache pins from {@code main} tests, which sit in another package. */
public final class PageCachePins {

  private PageCachePins() {}

  /** Pins page {@code pageIdx} of {@code cache}, reading it on a miss. */
  public static void pin(BufferManager cache, int pageIdx) {
    MemorySegment segment = Arena.ofAuto().allocate(NativeFormat.PAGE_SIZE);
    cache.pin(
        pageIdx, new BufferManager.Staging(segment.asByteBuffer(), segment), new ScanMetrics());
  }

  /** Releases one pin of page {@code pageIdx}. */
  public static void unpin(BufferManager cache, int pageIdx) {
    cache.unpin(pageIdx);
  }
}
