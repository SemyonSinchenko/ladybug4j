package io.github.semyonsinchenko.ladybug4j.catalog;

/**
 * Catalog entry identifier (native {@code oid_t}).
 *
 * <p>Values are carried in the signed two's-complement {@code long} form established for unsigned
 * native integers; {@link #ofUnsigned} accepts the full unsigned OID space with checked bounds, and
 * diagnostics format identifiers through {@link #toUnsignedString()}. The internal catalog sets
 * start at {@link CatalogSet#INTERNAL_SET_START_OID}, so a valid identifier sits either strictly
 * below that boundary (public sets) or at and above it (internal sets).
 *
 * <p>Lifetime: the identifier is immutable metadata ({@code IMMUTABLE_PLAN}) whose assigned value
 * participates in persisted catalog identity ({@code DURABLE}).
 */
public record CatalogEntryId(long value) implements Comparable<CatalogEntryId> {

  /** Native {@code UINT64_MAX} sentinel, represented as the signed {@code long} {@code -1}. */
  public static final long INVALID = -1L;

  /** The invalid catalog entry identifier. */
  public static CatalogEntryId invalid() {
    return new CatalogEntryId(INVALID);
  }

  /**
   * Wraps an unsigned {@code oid_t} bit pattern into the signed two's-complement carrying form.
   * {@code INVALID_TABLE_ID} and other native sentinels keep their all-bits representation.
   */
  public static CatalogEntryId ofUnsigned(long unsignedValue) {
    return new CatalogEntryId(unsignedValue);
  }

  /** Whether this identifier is the native invalid sentinel. */
  public boolean isInvalid() {
    return value == INVALID;
  }

  /** Unsigned comparison, matching native {@code oid_t} ordering. */
  @Override
  public int compareTo(CatalogEntryId other) {
    return Long.compareUnsigned(value, other.value);
  }

  /** The identifier rendered in the native unsigned form. */
  public String toUnsignedString() {
    return Long.toUnsignedString(value);
  }
}
