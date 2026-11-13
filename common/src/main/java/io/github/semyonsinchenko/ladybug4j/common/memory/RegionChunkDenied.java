package io.github.semyonsinchenko.ladybug4j.common.memory;

/**
 * Raised inside the memory layer when a new execution-region chunk does not fit the query's limit
 * or the database budget. {@link MemoryOwner} then allocates the request as an owner of its own
 * ({@link RegionFallback#LIMIT}), so a query that fits with one arena per owner never fails because
 * of chunk granularity. Never escapes the memory package.
 */
final class RegionChunkDenied extends RuntimeException {

  RegionChunkDenied(MemoryLimitExceededException cause) {
    super(cause.getMessage(), cause, false, false);
  }
}
