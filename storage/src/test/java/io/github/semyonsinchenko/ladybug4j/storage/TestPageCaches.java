package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import java.time.Duration;

/** Page caches for storage tests: each over its own generous test {@link MemoryManager}. */
final class TestPageCaches {

  /** The leases a file holds while its page cache is open: the cache's whole-file lease. */
  static final int CACHE_LEASES = 1;

  /** The budget of a test cache's manager. */
  static final long BUDGET_BYTES = 1L << 30;

  private TestPageCaches() {}

  /**
   * Drops every frame of an unpinned cache, so the next read starts cold, as the first read after
   * open does.
   */
  static void coldStart(BufferManager cache) {
    cache.evict(MemoryPool.PAGE_CACHE, Long.MAX_VALUE);
    if (cache.status().residentFrames() != 0) {
      throw new AssertionError("a pinned page cache cannot start cold: " + cache.status());
    }
  }

  /** A cache of {@code file} registered as its manager's page-cache evictor. */
  static BufferManager open(PageFile file) {
    return open(file, new MemoryManager(BUDGET_BYTES, BUDGET_BYTES, Duration.ofSeconds(30)));
  }

  /** A cache of {@code file} under {@code memory}, registered as its page-cache evictor. */
  static BufferManager open(PageFile file, MemoryManager memory) {
    BufferManager cache = new BufferManager(file, memory);
    memory.registerEvictor(MemoryPool.PAGE_CACHE, cache);
    return cache;
  }
}
