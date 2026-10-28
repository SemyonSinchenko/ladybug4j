package io.github.semyonsinchenko.ladybug4j.common.memory;

/**
 * A consumer of an evictable pool ({@link MemoryPool#PAGE_CACHE} or {@link MemoryPool#DERIVED})
 * that can release unpinned memory when a non-evictable reservation does not fit the budget.
 *
 * <p>The manager calls {@link #evict} on the requesting thread, outside any lock. Implementations
 * must be non-blocking, must not reserve memory, and must never release pinned bytes. They release
 * through their own {@link MemoryManager.Holder}, and report the amount released.
 */
public interface MemoryEvictor {

  /**
   * Releases up to (or slightly more than) {@code bytes} of unpinned memory of {@code pool}.
   *
   * @return the bytes actually released through the evictor's holder; 0 when nothing is unpinned
   */
  long evict(MemoryPool pool, long bytes);
}
