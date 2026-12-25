package io.github.semyonsinchenko.ladybug4j.processor.aggregate;

/**
 * The located physical contract of a distinct ({@link ProcessorContracts#DISTINCT}): native {@code
 * mapDistinct} through {@code createDistinctHashAggregate} ({@code
 * src/processor/map/map_distinct.cpp}). The mapper builds the package-private {@link HashAggregate}
 * over the distinct keys with no aggregates, capped by a pushed-down limit, and its {@link
 * HashAggregateScan}. A worker that reaches the cap completes the pipeline early, so every worker
 * stops pulling its input, not only the one at the cap.
 *
 * <p>Lifetime: no instances.
 */
public final class Distinct {

  private Distinct() {}
}
