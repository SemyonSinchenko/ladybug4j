package io.github.semyonsinchenko.ladybug4j.catalog.internal;

import io.github.semyonsinchenko.ladybug4j.common.support.Placeholder;

/**
 * Catalog DDL mutation (create, alter, drop) and entry version chains are deferred placeholders.
 * Every method raises the stable diagnostic before any durable ID allocation, file access, or state
 * change; a decoded {@link Catalog} snapshot never mutates.
 */
public final class CatalogDdl {

  /** Rejects entry creation with the stable diagnostic before any ID allocation. */
  public static void rejectCreate(String entryName) {
    Placeholder.fail(CatalogContracts.CATALOG_DDL, "create is deferred: " + entryName);
  }

  /** Rejects entry alteration with the stable diagnostic before any state change. */
  public static void rejectAlter(String entryName) {
    Placeholder.fail(CatalogContracts.CATALOG_DDL, "alter is deferred: " + entryName);
  }

  /** Rejects entry removal with the stable diagnostic before any state change. */
  public static void rejectDrop(String entryName) {
    Placeholder.fail(CatalogContracts.CATALOG_DDL, "drop is deferred: " + entryName);
  }

  /** Rejects entry version-chain access with the stable diagnostic. */
  public static void rejectVersionChain(String entryName) {
    Placeholder.fail(
        CatalogContracts.CATALOG_DDL, "entry version chains are deferred: " + entryName);
  }

  private CatalogDdl() {}
}
