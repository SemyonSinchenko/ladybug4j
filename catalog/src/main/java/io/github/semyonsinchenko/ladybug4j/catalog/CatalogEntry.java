package io.github.semyonsinchenko.ladybug4j.catalog;

/**
 * Catalog entry root.
 *
 * <p>Native counterpart: {@code src/include/catalog/catalog_entry/catalog_entry.h}. Name-level
 * contract only; concrete entry kinds and catalog storage arrive with later stages.
 *
 * <p>Lifetime: an entry is immutable within a catalog snapshot ({@code IMMUTABLE_PLAN}); its
 * persisted metadata outlives the process ({@code DURABLE}).
 */
public interface CatalogEntry {}
