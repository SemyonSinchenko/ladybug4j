package io.github.semyonsinchenko.ladybug4j.catalog;

import java.util.HexFormat;
import java.util.Objects;

/**
 * The durable identity of one decoded catalog: the database ID of its file header and the SHA-256
 * of the exact catalog section bytes the decoder consumed. Equal decodes of the same file have
 * equal versions; any byte change of the consumed section, or another database, changes it. Object
 * identity of a {@link Catalog} is never used, because it says nothing about the durable source.
 *
 * <p>Lifetime: immutable metadata ({@code IMMUTABLE_PLAN}).
 */
public record CatalogVersion(String databaseId, String catalogSha256) {

  public CatalogVersion {
    Objects.requireNonNull(databaseId, "databaseId");
    Objects.requireNonNull(catalogSha256, "catalogSha256");
    if (catalogSha256.length() != 64) {
      throw new IllegalArgumentException("catalogSha256 must be 64 hex digits: " + catalogSha256);
    }
    HexFormat.of().parseHex(catalogSha256);
  }
}
