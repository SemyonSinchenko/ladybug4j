package io.github.semyonsinchenko.ladybug4j.catalog;

/**
 * Catalog schema contract.
 *
 * <p>Native counterpart: {@code src/include/catalog}. Name-level contract only; schema objects and
 * lookup arrive with later stages.
 *
 * <p>Lifetime: a schema is immutable within a catalog snapshot ({@code IMMUTABLE_PLAN}); its
 * persisted definition outlives the process ({@code DURABLE}).
 */
public interface CatalogSchema {}
