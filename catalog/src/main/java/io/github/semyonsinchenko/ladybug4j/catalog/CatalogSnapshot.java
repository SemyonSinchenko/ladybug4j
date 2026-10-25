package io.github.semyonsinchenko.ladybug4j.catalog;

import java.util.Objects;

/**
 * One immutable decoded {@link Catalog} together with its durable {@link CatalogVersion}: the unit
 * a statement binds against and later checks its dependencies with. Mutable catalogs and rebinding
 * remain behind the {@link CatalogDdl} placeholder.
 *
 * <p>Lifetime: immutable metadata shared by every statement bound against it ({@code
 * IMMUTABLE_PLAN}).
 */
public record CatalogSnapshot(Catalog catalog, CatalogVersion version) {

  public CatalogSnapshot {
    Objects.requireNonNull(catalog, "catalog");
    Objects.requireNonNull(version, "version");
  }
}
