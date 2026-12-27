package io.github.semyonsinchenko.ladybug4j.catalog.internal;

import io.github.semyonsinchenko.ladybug4j.common.support.Placeholder;

/**
 * Catalog transactions are deferred placeholders: every entry point raises the stable diagnostic
 * before any durable ID allocation, file access, or state change. Reading a catalog snapshot needs
 * no transaction.
 */
public final class CatalogTransactions {

  /** Rejects opening a catalog transaction with the stable diagnostic. */
  public static void rejectBegin() {
    Placeholder.fail(CatalogContracts.CATALOG_TRANSACTIONS, "catalog transactions are deferred");
  }

  /** Rejects committing a catalog transaction with the stable diagnostic. */
  public static void rejectCommit() {
    Placeholder.fail(CatalogContracts.CATALOG_TRANSACTIONS, "catalog transactions are deferred");
  }

  /** Rejects rolling back a catalog transaction with the stable diagnostic. */
  public static void rejectRollback() {
    Placeholder.fail(CatalogContracts.CATALOG_TRANSACTIONS, "catalog transactions are deferred");
  }

  private CatalogTransactions() {}
}
