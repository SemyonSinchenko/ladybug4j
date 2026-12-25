package io.github.semyonsinchenko.ladybug4j.processor.aggregate;

/**
 * The located physical contract of an aggregate ({@link ProcessorContracts#AGGREGATE}): native
 * {@code HashAggregate} and {@code SimpleAggregate} with their finalize and scan operators ({@code
 * src/processor/operator/aggregate}). The mapper builds the package-private {@link HashAggregate}
 * and {@link HashAggregateScan} for a grouped aggregate and {@link SimpleAggregate} and {@link
 * SimpleAggregateScan} for an ungrouped one.
 *
 * <p>Lifetime: no instances.
 */
public final class Aggregate {

  private Aggregate() {}
}
