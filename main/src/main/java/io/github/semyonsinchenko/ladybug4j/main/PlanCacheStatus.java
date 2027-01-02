package io.github.semyonsinchenko.ladybug4j.main;

/**
 * A snapshot of a database's plan cache since it opened: the cached texts, the preparations served
 * from the cache, and the preparations that bound and planned, by the reason they missed. Each
 * counter is consistent with the others; {@link #plannings()} is the sum of the misses.
 *
 * @param texts the cached query texts
 * @param hits preparations served from the cache
 * @param newTextMisses plannings of a text with no cache entry: never prepared, evicted, or the
 *     cache is off
 * @param newSignatureMisses plannings of a cached text with no form for the parameter types and
 *     session time zone
 * @param statisticsMisses plannings of a cached form whose re-collected planner statistics differ
 *     from those it was optimized with
 * @param valueDependentMisses plannings of a text whose plans read parameter values (a {@code SKIP}
 *     or {@code LIMIT} parameter), which are never cached
 */
public record PlanCacheStatus(
    int texts,
    long hits,
    long newTextMisses,
    long newSignatureMisses,
    long statisticsMisses,
    long valueDependentMisses) {

  /** The preparations that bound and planned: every miss. */
  public long plannings() {
    return newTextMisses + newSignatureMisses + statisticsMisses + valueDependentMisses;
  }
}
