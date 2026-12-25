package io.github.semyonsinchenko.ladybug4j.processor.recursive;

import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.IterativeSink;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorSharedState;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.WorkerContext;
import io.github.semyonsinchenko.ladybug4j.processor.result.RowBufferSource;
import java.util.List;

/**
 * Native {@code CountExtendChain} ({@code src/processor/operator/scan/count_extend_chain.cpp}): the
 * keyless {@code COUNT(*)} over a linear chain of extensions, counted per node offset instead of
 * enumerated. The count is {@link CountChainRuntime#pathCount} over the hops, which reads every
 * edge once, parallel by from-table offsets, where native runs one thread forward. The result is
 * one non-null row, {@code 0} for an empty chain. A tree of hops (Ladybug4j only) is counted by
 * {@link CountChainRuntime#treeCount}. A chain of two or three hops that absorbed the inequality of
 * its end nodes (Ladybug4j only) subtracts {@link CountChainRuntime#equalEndsCount}, the paths
 * whose ends are the same row.
 *
 * <p>It is an {@link IterativeSink}: the coordinator drives one level per hop, then writes the
 * count into a {@link CountRow} that a {@link FactorizedTableScan} feeds to the next pipeline.
 *
 * <p>Lifetime: immutable plan prototype ({@code IMMUTABLE_PLAN}); the count row is per execution.
 */
public final class CountExtendChain implements IterativeSink, RowBufferSource {

  private final int id;
  private final List<CountChainRuntime.Hop> hops;
  // Hop k's from-node for a tree of hops; null for a linear chain.
  private final int[] fromNodes;
  private final boolean[] optional;
  // The node the absorbed inequality compares with node 0 (two or three), or 0 without one.
  private final int unequalEndsSpan;
  private final List<VectorLayout> layouts;
  private final List<String> names;
  private final String description;
  private final int hash;

  public CountExtendChain(
      int id,
      List<CountChainRuntime.Hop> hops,
      int[] fromNodes,
      boolean[] optional,
      int unequalEndsSpan,
      VectorLayout countLayout,
      String countName,
      String description) {
    this.id = id;
    this.hops = List.copyOf(hops);
    this.fromNodes = fromNodes == null ? null : fromNodes.clone();
    this.optional = optional == null ? null : optional.clone();
    if (unequalEndsSpan != 0
        && (fromNodes != null
            || unequalEndsSpan < 2
            || unequalEndsSpan > Math.min(3, hops.size()))) {
      throw new IllegalArgumentException("unequal ends close two or three hops of a linear chain");
    }
    this.unequalEndsSpan = unequalEndsSpan;
    this.layouts = List.of(countLayout);
    this.names = List.of(countName);
    this.description = description;
    this.hash = 31 * id + PhysicalOperatorType.COUNT_EXTEND_CHAIN.stableCode();
  }

  @Override
  public int id() {
    return id;
  }

  @Override
  public PhysicalOperatorType type() {
    return PhysicalOperatorType.COUNT_EXTEND_CHAIN;
  }

  @Override
  public String describe() {
    return description;
  }

  @Override
  public OperatorSharedState createSharedState(ExecutionContext context) {
    return new CountRow(this, layouts, names, context);
  }

  @Override
  public void iterate(LevelRunner runner) {
    CountRow row = (CountRow) runner.execution().sharedState(id);
    CountChainRuntime runtime = new CountChainRuntime(runner);
    long count =
        fromNodes == null ? runtime.pathCount(hops) : runtime.treeCount(hops, fromNodes, optional);
    if (unequalEndsSpan != 0) {
      long equal = runtime.equalEndsCount(hops, unequalEndsSpan);
      if (equal > count) {
        throw new IllegalStateException(
            "COUNT_EXTEND_CHAIN counted " + equal + " equal-end paths of " + count);
      }
      count -= equal;
    }
    WorkerContext coordinator = runner.worker(0);
    row.write(count, coordinator.governor(), coordinator.scope());
    runner.execution().profile().add(QueryProfile.Metric.OUTPUT_ROWS, id, 1);
  }

  @Override
  public PhysicalOperator producer() {
    return this;
  }

  @Override
  public List<VectorLayout> layouts() {
    return layouts;
  }

  @Override
  public List<String> names() {
    return names;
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
