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
 * are gone, and then its class loader is collectable. A lookup never throws for a failed
 * compilation: it returns a failed outcome, so the region falls back to scalar.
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
   * The outcome cached for {@code key}, compiling it with {@code compile} on a miss. A runtime
   * exception from {@code compile} becomes a cached {@link FallbackReason#COMPILE_FAILED} outcome.
   * A caller that finds a compilation in progress waits at most {@code timeout} and then reports
   * {@link Status#TIMEOUT} with no outcome; if that compilation ends with an error, the caller gets
   * a failed outcome instead. Only an {@link Error} of the owner's own compilation propagates.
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
      } catch (RuntimeException failure) {
        outcome =
            StageCompiler.Outcome.failed(
                FallbackReason.COMPILE_FAILED, String.valueOf(failure), 0, 0, 0);
      } catch (Error failure) {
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
      return new Lookup(
          StageCompiler.Outcome.failed(
              FallbackReason.COMPILE_FAILED,
              "the concurrent compilation failed: " + failed.getCause(),
              0,
              0,
              0),
          Status.HIT);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return new Lookup(null, Status.TIMEOUT);
    }
  }

  /**
   * The completed successful outcome cached for {@code key}, or {@code null}. Never compiles and
   * never inserts, so a prepare-time peek of a cold cache leaves the cache untouched; a hit is
   * moved to the most-recently-used position like any lookup.
   */
  synchronized StageCompiler.Outcome peek(StageCacheKey key) {
    CompletableFuture<StageCompiler.Outcome> entry = entries.get(key);
    if (entry == null || !entry.isDone() || entry.isCompletedExceptionally()) {
      return null;
    }
    StageCompiler.Outcome outcome = entry.getNow(null);
    return outcome != null && outcome.factory() != null ? outcome : null;
  }

  /** The entry cached or in flight for {@code key}, or {@code null}; never inserts. */
  synchronized CompletableFuture<StageCompiler.Outcome> entry(StageCacheKey key) {
    return entries.get(key);
  }

  /**
   * Inserts a new incomplete entry for {@code key} and returns it, or returns {@code null} when an
   * entry already exists. The least recently used entry is evicted when the bound is exceeded.
   */
  synchronized CompletableFuture<StageCompiler.Outcome> insert(StageCacheKey key) {
    if (entries.containsKey(key)) {
      return null;
    }
    CompletableFuture<StageCompiler.Outcome> entry = new CompletableFuture<>();
    entries.put(key, entry);
    while (entries.size() > capacity) {
      Map.Entry<StageCacheKey, CompletableFuture<StageCompiler.Outcome>> eldest =
          entries.entrySet().iterator().next();
      entries.remove(eldest.getKey());
    }
    return entry;
  }

  /** Removes {@code key}'s entry when it is still {@code entry}. */
  synchronized void remove(StageCacheKey key, CompletableFuture<StageCompiler.Outcome> entry) {
    entries.remove(key, entry);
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
