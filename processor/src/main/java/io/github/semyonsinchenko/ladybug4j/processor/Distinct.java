package io.github.semyonsinchenko.ladybug4j.processor;

/**
 * The located physical contract of a distinct ({@link ProcessorContracts#DISTINCT}): native {@code
 * mapDistinct} through {@code createDistinctHashAggregate} ({@code
 * src/processor/map/map_distinct.cpp}). The mapper builds the package-private {@link HashAggregate}
 * over the distinct keys with no aggregates, capped by a pushed-down limit, and its {@link
 * HashAggregateScan}.
 *
 * <p>Lifetime: no instances.
 */
public final class Distinct {

  private Distinct() {}
}
