package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import java.util.List;

/**
 * Native {@code CountExtendChain} ({@code src/processor/operator/scan/count_extend_chain.cpp}): the
 * keyless {@code COUNT(*)} over a linear chain of extensions, counted per node offset instead of
 * enumerated. The count is {@link CountChainRuntime#pathCount} over the hops, which reads every
 * edge once, parallel by from-table offsets, where native runs one thread forward. The result is
 * one non-null row, {@code 0} for an empty chain. A tree of hops (Ladybug4j only) is counted by
 * {@link CountChainRuntime#treeCount}.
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
  private final List<VectorLayout> layouts;
  private final List<String> names;
  private final String description;
  private final int hash;

  CountExtendChain(
      int id,
      List<CountChainRuntime.Hop> hops,
      int[] fromNodes,
      boolean[] optional,
      VectorLayout countLayout,
      String countName,
      String description) {
    this.id = id;
    this.hops = List.copyOf(hops);
    this.fromNodes = fromNodes == null ? null : fromNodes.clone();
    this.optional = optional == null ? null : optional.clone();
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
