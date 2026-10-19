package io.github.semyonsinchenko.ladybug4j.catalog;

import io.github.semyonsinchenko.ladybug4j.common.compat.StableCode;

/**
 * Entry-kind vocabulary mirroring the NAMES of native {@code
 * src/include/catalog/catalog_entry/catalog_entry_type.h}. Stable codes are explicit Java-side
 * identities, never ordinals and never unverified native numeric values; the on-disk tag bytes are
 * the fixture-established constants of {@link CatalogEntryTags}, mapped to these kinds by {@link
 * CatalogEntryTags#kindFor(int)}.
 */
public enum CatalogEntryKind implements StableCode {
  TABLE(10),
  FUNCTION(20),
  INDEX(30),
  TYPE(40),
  SEQUENCE(50),
  MACRO(60),
  GRAPH(70);

  private final int stableCode;

  CatalogEntryKind(int stableCode) {
    this.stableCode = stableCode;
  }

  @Override
  public int stableCode() {
    return stableCode;
  }

  @Override
  public String stableName() {
    return name();
  }
}
