package io.github.semyonsinchenko.ladybug4j.processor.join;

import io.github.semyonsinchenko.ladybug4j.processor.OperatorLocalState;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.StreamingState;
import io.github.semyonsinchenko.ladybug4j.processor.WorkerContext;
import io.github.semyonsinchenko.ladybug4j.processor.accumulate.FactorizedTableScan;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultCollector;
import io.github.semyonsinchenko.ladybug4j.processor.result.RowBufferSource;
import java.util.List;

/**
 * The cross product: native {@code CrossProduct} ({@code
 * src/processor/operator/cross_product.cpp}). Its build side ends in an accumulate collector,
 * finalized before the probe pipeline starts; for every probe batch, each worker reads every build
 * tuple again through its own range cursor, as native scans the whole table per thread, writing the
 * build columns into their output chunks while the probe batch stays as it is. The build reader is
 * a {@link FactorizedTableScan} state: dense ranges when the build columns share one chunk, stored
 * tuples otherwise. A regular cross product over an empty build emits nothing; an optional one
 * ({@code OPTIONAL_}) emits each probe batch once with a row of nulls, as native's {@code
 * ResultCollector::finalizeInternal} appends one.
 *
 * <p>Lifetime: immutable prototype ({@code IMMUTABLE_PLAN}); the build tables belong to the
 * collector's shared state ({@code EXECUTION_GLOBAL}), the range cursor and reader to the worker.
 */
public final class CrossProduct implements PhysicalOperator {

  private final int id;
  private final PhysicalOperator probe;
  private final ResultCollector build;
  private final FactorizedTableScan reader;
  private final boolean optional;
  private final int hash;

  public CrossProduct(
      int id,
      PhysicalOperator probe,
      ResultCollector build,
      FactorizedTableScan reader,
      boolean optional) {
    this.id = id;
    this.probe = probe;
    this.build = build;
    this.reader = reader;
    this.optional = optional;
    this.hash = 31 * id + PhysicalOperatorType.CROSS_PRODUCT.stableCode();
  }

  @Override
  public int id() {
    return id;
  }

  @Override
  public PhysicalOperatorType type() {
    return PhysicalOperatorType.CROSS_PRODUCT;
  }

  /** The probe chain first, then the build collector, whose pipeline is a dependency. */
  @Override
  public List<PhysicalOperator> children() {
    return List.of(probe, build);
  }

  @Override
  public int[] sharedStateReads() {
    return new int[] {build.id()};
  }

  @Override
  public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState input) {
    RowBufferSource collected = (RowBufferSource) worker.execution().sharedState(build.id());
    FactorizedTableScan.RowRanges ranges = reader.ranges(collected, worker.execution());
    StreamingState tuples = reader.reader(worker, ranges, id, false);
    boolean nothing = ranges.empty() && !optional;
    return new StreamingState(id, worker) {
      private boolean probing;

      @Override
      public boolean next() {
        while (true) {
          if (probing && tuples.next()) {
            return true;
          }
          if (!input.getNextTuple()) {
            return false;
          }
          // A regular cross product over an empty build drains its probe and emits nothing.
          probing = !nothing;
          ranges.reset();
        }
      }

      @Override
      public void close() {
        tuples.close();
      }
    };
  }

  @Override
  public String describe() {
    return (optional ? "optional " : "") + "build=#" + build.id() + " " + reader.describe();
  }

  @Override
  public int hashCode() {
    return hash;
  }

  @Override
  public boolean equals(Object other) {
    return this == other;
  }
}
