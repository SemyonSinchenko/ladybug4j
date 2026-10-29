package io.github.semyonsinchenko.ladybug4j.storage;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * The residency word of one rebuilt index: a pin count while the index is resident, or {@code -1}
 * once its memory was released. Readers pin through their {@link IndexReadContext}, once per index
 * per read window, so a lookup on an already pinned index takes no atomic step. Eviction and store
 * close release only an unpinned index, by one compare-and-set from 0 to {@code -1}; the index
 * never reads its segments after that.
 *
 * <p>A close that finds the index pinned records the request, and the last unpin releases it, so
 * the bytes stay on the store's holder until then.
 *
 * <p>Threading: every method may be called from any thread; {@link #tryRelease()} and the last
 * {@link #unpin()} release without locks.
 */
final class RebuiltIndexResidency {

  private static final int RELEASED = -1;

  private final RebuildMemory memory;
  private final long bytes;
  private final AtomicInteger state = new AtomicInteger();
  private volatile boolean releaseRequested;
  private volatile long lastPinnedNanos;

  /** Takes ownership of the published index's complete {@code memory}. */
  RebuiltIndexResidency(RebuildMemory memory) {
    this.memory = memory;
    this.bytes = memory.bytes();
  }

  /** Pins a resident index; fails once it was released or its release was requested. */
  boolean tryPin() {
    while (true) {
      int pins = state.get();
      if (pins == RELEASED || releaseRequested) {
        return false;
      }
      if (state.compareAndSet(pins, pins + 1)) {
        return true;
      }
    }
  }

  /** Drops one pin; the last unpin after a requested release releases the memory. */
  void unpin() {
    int pins = state.decrementAndGet();
    if (pins < 0) {
      state.incrementAndGet();
      throw new IllegalStateException("rebuilt index unpinned more often than pinned");
    }
    if (pins == 0 && releaseRequested) {
      tryRelease();
    }
  }

  /**
   * Releases the memory if no reader pins the index; never waits.
   *
   * @return whether this call released it
   */
  boolean tryRelease() {
    if (!state.compareAndSet(0, RELEASED)) {
      return false;
    }
    memory.close();
    return true;
  }

  /** Releases now if unpinned, and otherwise on the last unpin; idempotent. */
  void releaseWhenUnpinned() {
    releaseRequested = true;
    tryRelease();
  }

  /** Records the start of a read window that pinned this index; the eviction order reads it. */
  void touch(long nanos) {
    lastPinnedNanos = nanos;
  }

  long lastPinnedNanos() {
    return lastPinnedNanos;
  }

  /** The bytes the index holds while resident; fixed once published. */
  long bytes() {
    return bytes;
  }

  /** The current pin count; 0 once released. */
  int pins() {
    return Math.max(0, state.get());
  }

  boolean released() {
    return state.get() == RELEASED;
  }

  /** The index's off-heap storage, whose scope holds its owners. */
  RebuildMemory memory() {
    return memory;
  }
}
