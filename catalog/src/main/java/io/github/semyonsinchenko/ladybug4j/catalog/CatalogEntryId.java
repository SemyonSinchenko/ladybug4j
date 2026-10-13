package io.github.semyonsinchenko.ladybug4j.catalog;

/**
 * Catalog entry identifier (native {@code oid_t}).
 *
 * <p>{@link #INVALID} mirrors the native {@code UINT64_MAX} sentinel. Identifier values become
 * durable only in later stages; this record carries no storage behavior.
 *
 * <p>Lifetime: the identifier is immutable metadata ({@code IMMUTABLE_PLAN}) whose assigned value
 * participates in persisted catalog identity ({@code DURABLE}).
 */
public record CatalogEntryId(long value) {

  /** Native {@code UINT64_MAX} sentinel, represented as the signed {@code long} {@code -1}. */
  public static final long INVALID = -1L;

  /** The invalid catalog entry identifier. */
  public static CatalogEntryId invalid() {
    return new CatalogEntryId(INVALID);
  }
}
