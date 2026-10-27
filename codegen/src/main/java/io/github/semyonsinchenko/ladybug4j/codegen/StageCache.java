package io.github.semyonsinchenko.ladybug4j.codegen;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * The database's bounded LRU cache of compiled stage factories (design D8). It holds compilation
 * outcomes only, never constants, frames, or buffers. Concurrent misses on one key compile once:
 * the first caller compiles while later callers wait on the entry for at most the compile timeout.
 * An evicted entry is dropped from the map; statements holding its factory keep it alive until they
 * are gone, and then its class loader is collectable.
 *
 * <p>Lifetime: one database; thread-safe.
 */
final class StageCache {

  /** How a lookup was satisfied. */
  enum Status {
    HIT,
    MISS,
    TIMEOUT
  }

  /** A lookup's outcome and how it was satisfied. */
  record Lookup(StageCompiler.Outcome outcome, Status status) {}

  private final int capacity;
  private final LinkedHashMap<StageCacheKey, CompletableFuture<StageCompiler.Outcome>> entries;

  StageCache(int capacity) {
    this.capacity = capacity;
    this.entries = new LinkedHashMap<>(16, 0.75f, true);
  }

  /**
   * The outcome cached for {@code key}, compiling it with {@code compile} on a miss. A caller that
   * finds a compilation in progress waits at most {@code timeout} and then reports {@link
   * Status#TIMEOUT} with no outcome.
   */
  Lookup getOrCompile(
      StageCacheKey key, Supplier<StageCompiler.Outcome> compile, Duration timeout) {
    CompletableFuture<StageCompiler.Outcome> entry;
    boolean owner = false;
    synchronized (this) {
      entry = entries.get(key);
      if (entry == null) {
        entry = new CompletableFuture<>();
        entries.put(key, entry);
        owner = true;
        while (entries.size() > capacity) {
          Map.Entry<StageCacheKey, CompletableFuture<StageCompiler.Outcome>> eldest =
              entries.entrySet().iterator().next();
          entries.remove(eldest.getKey());
        }
      }
    }
    if (owner) {
      StageCompiler.Outcome outcome;
      try {
        outcome = compile.get();
      } catch (RuntimeException | Error failure) {
        entry.completeExceptionally(failure);
        synchronized (this) {
          entries.remove(key, entry);
        }
        throw failure;
      }
      entry.complete(outcome);
      return new Lookup(outcome, Status.MISS);
    }
    try {
      return new Lookup(entry.get(timeout.toNanos(), TimeUnit.NANOSECONDS), Status.HIT);
    } catch (TimeoutException waited) {
      return new Lookup(null, Status.TIMEOUT);
    } catch (ExecutionException failed) {
      throw new IllegalStateException("the concurrent compilation of " + key + " failed", failed);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return new Lookup(null, Status.TIMEOUT);
    }
  }

  /** The number of cached entries. */
  synchronized int size() {
    return entries.size();
  }

  /** Whether {@code key} is cached. */
  synchronized boolean contains(StageCacheKey key) {
    return entries.containsKey(key);
  }
}
