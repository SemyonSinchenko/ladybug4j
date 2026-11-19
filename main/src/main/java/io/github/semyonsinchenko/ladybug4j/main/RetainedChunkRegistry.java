package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryEvictor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.processor.RetainedChunks;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The retained-chunk caches of one database's prepared statements (change 135.9): one cache per
 * statement that runs more than once, at most {@link #MAX_CACHES}, the least recently used released
 * beyond that, and the {@code DERIVED} evictor of their idle chunks.
 *
 * <p>Lifetime: owned by the database; {@link #close} releases every cache. Thread safety: guarded
 * by one lock; {@link #evict}, which runs on a reserving thread, only tries it.
 */
final class RetainedChunkRegistry implements MemoryEvictor {

  /** Caches kept at once, so statements prepared once and dropped cannot accumulate. */
  static final int MAX_CACHES = 64;

  private final MemoryManager memory;
  private final ReentrantLock lock = new ReentrantLock();
  // Access order: the first entry is the least recently used cache.
  private final LinkedHashMap<RetainedChunks, Boolean> caches =
      new LinkedHashMap<>(16, 0.75f, true);
  private boolean closed;

  RetainedChunkRegistry(MemoryManager memory) {
    this.memory = memory;
  }

  /** A new cache for statement {@code statementId}, or null once the registry closed. */
  RetainedChunks open(long statementId) {
    List<RetainedChunks> released = new ArrayList<>();
    RetainedChunks cache;
    lock.lock();
    try {
      if (closed) {
        return null;
      }
      MemoryGovernor governor =
          MemoryGovernor.child(
              memory,
              MemoryPool.DERIVED,
              "retained chunks " + statementId,
              memory.queryLimitBytes(),
              0,
              new MemoryMetrics());
      cache =
          new RetainedChunks(
              governor,
              MemoryScope.create("statement-" + statementId + "-retained", ScopeRole.POOL));
      caches.put(cache, Boolean.TRUE);
      Iterator<RetainedChunks> eldest = caches.keySet().iterator();
      while (caches.size() > MAX_CACHES) {
        released.add(eldest.next());
        eldest.remove();
      }
    } finally {
      lock.unlock();
    }
    for (RetainedChunks old : released) {
      old.release();
    }
    return cache;
  }

  /** Marks {@code cache} as just used. */
  void touch(RetainedChunks cache) {
    lock.lock();
    try {
      caches.get(cache);
    } finally {
      lock.unlock();
    }
  }

  /** Releases idle retained chunks, least recently used caches first; never waits. */
  @Override
  public long evict(MemoryPool pool, long bytes) {
    if (pool != MemoryPool.DERIVED || !lock.tryLock()) {
      return 0;
    }
    List<RetainedChunks> order;
    try {
      order = new ArrayList<>(caches.keySet());
    } finally {
      lock.unlock();
    }
    long released = 0;
    for (RetainedChunks cache : order) {
      if (released >= bytes) {
        break;
      }
      released += cache.evict(bytes - released);
    }
    return released;
  }

  /** The bytes every cache holds reserved; for tests and status. */
  long retainedBytes() {
    lock.lock();
    try {
      long bytes = 0;
      for (RetainedChunks cache : caches.keySet()) {
        bytes += cache.retainedBytes();
      }
      return bytes;
    } finally {
      lock.unlock();
    }
  }

  /** Releases every cache and opens no new one. Idempotent. */
  void close() {
    List<RetainedChunks> all;
    lock.lock();
    try {
      closed = true;
      all = new ArrayList<>(caches.keySet());
      caches.clear();
    } finally {
      lock.unlock();
    }
    for (RetainedChunks cache : all) {
      cache.release();
    }
  }
}
