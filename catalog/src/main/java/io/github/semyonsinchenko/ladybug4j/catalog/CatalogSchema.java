package io.github.semyonsinchenko.ladybug4j.catalog;

/**
 * Catalog schema contract, implemented by the immutable decoded {@link Catalog} snapshot for the
 * read-only scope: the ten version-49 catalog sets, case-insensitive lookup, and typed entry
 * payloads. DDL mutation, entry version chains, and catalog transactions remain placeholders
 * ({@link CatalogDdl}, {@link CatalogTransactions}).
 *
 * <p>Native counterpart: {@code src/include/catalog}. Lifetime: a schema snapshot is immutable
 * decoded metadata ({@code IMMUTABLE_PLAN}); its persisted definition outlives the process ({@code
 * DURABLE}).
 */
public interface CatalogSchema {}
